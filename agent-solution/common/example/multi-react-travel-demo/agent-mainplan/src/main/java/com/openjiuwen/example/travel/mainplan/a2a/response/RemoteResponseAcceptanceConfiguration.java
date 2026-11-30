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
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TextPart;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Explicit opt-in acceptance policy using the documented response Hook SPI.
 *
 * @since 0.1.4
 */
@Configuration(proxyBeanMethods = false)
@Profile("feat086-acceptance")
public class RemoteResponseAcceptanceConfiguration {
    @Bean
    RemoteProjectionHook acceptanceProjection(ProbeController probe) {
        DefaultRemoteProjection defaults = new DefaultRemoteProjection();
        return (event, context) -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("remoteAgentName", context.remoteAgentName());
            entry.put("parentAgentId", context.parentAgentId());
            entry.put("parentTaskId", context.parentTaskId());
            entry.put("toolCallId", context.toolCallId());
            entry.put("event", event.getClass().getSimpleName());
            probe.events.add(entry);
            String mode = probe.mode.getOrDefault("projection", "default");
            if ("throw".equals(mode)) {
                throw new IllegalStateException("F086-projection-error");
            }
            if ("hide".equals(mode)) {
                return null;
            }
            if ("null-metadata".equals(mode)) {
                return Artifact.builder()
                        .artifactId("custom-id")
                        .parts(new TextPart("F086-custom-body"))
                        .metadata(null)
                        .build();
            }
            return defaults.project(event, context);
        };
    }

    @Bean
    RemoteTaskResultHook acceptanceResult(ProbeController probe) {
        return task -> {
            try {
                probe.tasks.add(JsonUtil.toJson(task));
            } catch (JsonProcessingException error) {
                throw new IllegalStateException("Cannot serialize remote acceptance task", error);
            }
            String mode = probe.mode.getOrDefault("result", "artifacts");
            if ("null".equals(mode)) {
                return null;
            }
            if ("throw".equals(mode)) {
                throw new IllegalStateException("F086-result-error");
            }
            if ("literal".equals(mode)) {
                return probe.mode.getOrDefault("literal", "");
            }
            if ("status".equals(mode)) {
                return task.status() == null ? "" : text(task.status().message());
            }
            if ("history".equals(mode)) {
                return historyText(task);
            }
            return artifactText(task);
        };
    }

    private static String historyText(Task task) {
        StringBuilder result = new StringBuilder();
        if (task.history() != null) {
            task.history().forEach(message -> result.append(text(message)));
        }
        return result.toString();
    }

    private static String artifactText(Task task) {
        StringBuilder result = new StringBuilder();
        if (task.artifacts() != null) {
            task.artifacts().forEach(artifact -> result.append(parts(artifact.parts())));
        }
        return result.toString();
    }

    static String text(Message message) {
        return message == null ? "" : parts(message.parts());
    }

    static String parts(List<Part<?>> values) {
        StringBuilder result = new StringBuilder();
        if (values != null) {
            for (Part<?> value : values) {
                if (value instanceof TextPart textPart) {
                    result.append(textPart.text());
                }
            }
        }
        return result.toString();
    }

    /**
     * Configures acceptance modes and exposes captured Hook invocations.
     *
     * @since 0.1.4
     */
    @RestController
    @Profile("feat086-acceptance")
    public static class ProbeController {
        private volatile Map<String, String> mode = Map.of();

        private final List<Map<String, Object>> events = new CopyOnWriteArrayList<>();

        private final List<String> tasks = new CopyOnWriteArrayList<>();

        /**
         * Updates the acceptance modes and clears previously captured invocations.
         *
         * @param mode projection and result modes for subsequent calls
         * @return acknowledgement of the configuration update
         */
        @PostMapping("/feat086/probe")
        public Map<String, Object> configure(@RequestBody Map<String, String> mode) {
            this.mode = Map.copyOf(mode);
            events.clear();
            tasks.clear();
            return Map.of("configured", true);
        }

        /**
         * Returns the captured projection events and remote tasks.
         *
         * @return captured Hook invocations
         */
        @GetMapping("/feat086/probe")
        public Map<String, Object> snapshot() {
            return Map.of("events", events, "tasks", tasks);
        }
    }
}
