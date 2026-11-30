/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.travel.mainplan.a2a.response;

import com.openjiuwen.service.app.controller.a2a.client.DefaultRemoteProjection;
import com.openjiuwen.service.app.controller.a2a.client.RemoteProjectionHook;
import com.openjiuwen.service.app.controller.a2a.client.RemoteTaskResultHook;

import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Presentation and tool-result policies for remote travel assistants.
 *
 * @since 0.1.4
 */
@Configuration(proxyBeanMethods = false)
public class RemoteResponseConfiguration {
    private static final String PREFIX = "openjiuwen.demo.remote-response.";

    @Bean
    @ConditionalOnProperty(prefix = "openjiuwen.demo.remote-response",
            name = "projection-enabled", havingValue = "true")
    RemoteProjectionHook remoteProjectionHook(Environment environment) {
        boolean showArtifacts = environment.getProperty(PREFIX + "show-artifacts", Boolean.class, true);
        boolean showStatus = environment.getProperty(PREFIX + "show-status", Boolean.class, true);
        boolean showDelegation = environment.getProperty(PREFIX + "show-delegation", Boolean.class, true);
        String textPrefix = environment.getProperty(PREFIX + "text-prefix", "");
        DefaultRemoteProjection defaults = new DefaultRemoteProjection();
        return (event, context) -> {
            boolean visible = event instanceof TaskStatusUpdateEvent ? showStatus
                    : isDelegation(event) ? showDelegation : showArtifacts;
            if (!visible) {
                return null;
            }
            Artifact projected = defaults.project(event, context);
            if (projected == null || textPrefix.isEmpty()) {
                return projected;
            }
            // Build independent presentation parts; the aggregated remote Task remains untouched.
            List<Part<?>> parts = new ArrayList<>();
            parts.add(new TextPart(textPrefix));
            if (projected.parts() != null) {
                parts.addAll(projected.parts());
            }
            return Artifact.builder(projected).parts(parts).build();
        };
    }

    @Bean
    @ConditionalOnProperty(prefix = "openjiuwen.demo.remote-response", name = "result-enabled", havingValue = "true")
    RemoteTaskResultHook remoteTaskResultHook(Environment environment) {
        String source = environment.getProperty(PREFIX + "result-source", "artifacts");
        String artifactId = environment.getProperty(PREFIX + "result-artifact-id", "");
        if (!List.of("artifacts", "status", "history").contains(source)) {
            throw new IllegalArgumentException(PREFIX + "result-source must be artifacts, status or history");
        }
        // Runtime decides when a call succeeds, including callbacks with a nonterminal Task.
        return task -> switch (source) {
            case "status" -> task.status() == null ? "" : messageText(task.status().message());
            case "history" -> historyText(task);
            default -> artifactText(task, artifactId);
        };
    }

    private static boolean isDelegation(StreamingEventKind event) {
        if (event instanceof TaskArtifactUpdateEvent update && update.artifact().metadata() != null) {
            Object marker = update.artifact().metadata().get("agentEvent");
            return marker instanceof Map<?, ?> map && "delegation".equals(map.get("type"));
        }
        return false;
    }

    private static String artifactText(Task task, String selectedId) {
        StringBuilder text = new StringBuilder();
        if (task.artifacts() != null) {
            for (Artifact artifact : task.artifacts()) {
                if (selectedId.isEmpty() || selectedId.equals(artifact.artifactId())) {
                    text.append(partsText(artifact.parts()));
                }
            }
        }
        return text.toString();
    }

    private static String historyText(Task task) {
        StringBuilder text = new StringBuilder();
        if (task.history() != null) {
            for (Message message : task.history()) {
                text.append(messageText(message));
            }
        }
        return text.toString();
    }

    private static String messageText(Message message) {
        return message == null ? "" : partsText(message.parts());
    }

    private static String partsText(List<Part<?>> parts) {
        StringBuilder text = new StringBuilder();
        if (parts != null) {
            for (Part<?> part : parts) {
                if (part instanceof TextPart value) {
                    text.append(value.text());
                }
                if (part instanceof DataPart value && value.data() != null) {
                    try {
                        text.append(JsonUtil.toJson(value.data()));
                    } catch (JsonProcessingException error) {
                        throw new IllegalStateException("Cannot serialize remote structured result", error);
                    }
                }
                // File parts and data parts without a payload do not contribute text.
            }
        }
        return text.toString();
    }
}
