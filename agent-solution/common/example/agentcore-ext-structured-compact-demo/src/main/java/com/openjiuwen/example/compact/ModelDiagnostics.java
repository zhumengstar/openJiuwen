/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.compact;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.context.token.SimpleTokenCounter;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.callback.AsyncCallbackFramework;
import com.openjiuwen.core.runner.callback.LLMCallEvents;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Example-only observation through core callbacks, independent of agent/model assembly.
 * Each purpose has at most one pending record because this example serializes invocations.
 * Core emits output callbacks only on success; failures are reported by the processor's fixed reason codes.
 *
 * @since 2026-10-20
 */
final class ModelDiagnostics implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ModelDiagnostics.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final AsyncCallbackFramework callbacks;
    private final String clientId;
    private final String modelName;
    private final Path directory;
    private final Map<String, Integer> sequences = new HashMap<>();
    private final Map<String, Observation> pending = new HashMap<>();
    private final Function<Map<String, Object>, Object> input = this::onInput;
    private final Function<Map<String, Object>, Object> output = this::onOutput;

    private ModelDiagnostics(ModelClientConfig client, String modelName, Path workspace, boolean capture) {
        callbacks = Runner.getCallbackFramework();
        clientId = client.getClientId();
        this.modelName = modelName;
        directory = capture ? workspace.resolveSibling("diagnostics-" + UUID.randomUUID()) : null;
        callbacks.registerSync(LLMCallEvents.LLM_INVOKE_INPUT, input, 0, false, "shopping-demo", Set.of(), List.of(),
                null, null, 0, 0, null, "");
        callbacks.registerSync(LLMCallEvents.LLM_INVOKE_OUTPUT, output, 0, false, "shopping-demo", Set.of(), List.of(),
                null, null, 0, 0, null, "");
        // Use the existing Runner framework so other registered observers remain active.
        Model.setCallbackFramework(callbacks);
    }

    static ModelDiagnostics install(ModelClientConfig client, String modelName, Path workspace, boolean capture) {
        return new ModelDiagnostics(client, modelName, workspace, capture);
    }

    private boolean accepts(Map<String, Object> event) {
        return event.get("model_client_config") instanceof ModelClientConfig client
                && clientId.equals(client.getClientId());
    }

    private static String purpose(Map<String, Object> event) {
        // In this shopping example only task requests carry the product tools.
        return event.get("tools") instanceof List<?> tools && !tools.isEmpty() ? "task" : "summary";
    }

    private synchronized Object onInput(Map<String, Object> event) {
        if (!accepts(event) || !(event.get("messages") instanceof List<?> raw)
                || !raw.stream().allMatch(BaseMessage.class::isInstance)) {
            return Boolean.TRUE;
        }
        List<BaseMessage> messages = raw.stream().map(BaseMessage.class::cast).toList();
        String purpose = purpose(event);
        int call = sequences.merge(purpose, 1, Integer::sum);
        pending.put(purpose, new Observation(call, raw, System.nanoTime()));
        boolean historical = messages.stream()
                .anyMatch(message -> message.getContentAsString().contains("[Historical reference:"));
        LOG.info("Model phase=request purpose={} call={} message_tokens={} messages={} historical_summary={}", purpose,
                call, new SimpleTokenCounter().countMessages(messages, modelName), messages.size(), historical);
        capture(purpose + "-" + call + "-request.json",
                Map.of("messages", messages.stream().map(BaseMessage::modelDump).toList(), "tools",
                        event.get("tools") == null ? List.of() : event.get("tools")));
        return Boolean.TRUE;
    }

    private synchronized Object onOutput(Map<String, Object> event) {
        if (!accepts(event)) {
            return Boolean.TRUE;
        }
        String purpose = purpose(event);
        Observation observation = pending.get(purpose);
        if (observation != null && observation.messages() == event.get("messages")
                && event.get("result") instanceof AssistantMessage response) {
            pending.remove(purpose);
            LOG.info("Model phase=complete purpose={} call={} outcome=SUCCESS duration_ms={}", purpose,
                    observation.call(), (System.nanoTime() - observation.started()) / 1000000);
            capture(purpose + "-" + observation.call() + "-response.json", response.modelDump());
        }
        return Boolean.TRUE;
    }

    private void capture(String name, Object value) {
        if (directory == null) {
            return;
        }
        try {
            Files.createDirectories(directory);
            JSON.writerWithDefaultPrettyPrinter().writeValue(directory.resolve(name).toFile(), value);
        } catch (IOException failure) {
            LOG.warn("Diagnostic capture skipped reason=WRITE_FAILED");
        }
    }

    @Override
    public synchronized void close() {
        callbacks.unregisterSync(LLMCallEvents.LLM_INVOKE_INPUT, input);
        callbacks.unregisterSync(LLMCallEvents.LLM_INVOKE_OUTPUT, output);
        pending.clear();
    }

    private record Observation(int call, Object messages, long started) {
    }
}
