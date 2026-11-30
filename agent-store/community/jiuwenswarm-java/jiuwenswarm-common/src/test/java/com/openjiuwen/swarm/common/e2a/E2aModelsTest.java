/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.e2a;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link E2AEnvelope} round-trip serialization and
 * {@link E2AModels} helpers, mirroring the Python {@code models.py} behavior.
 *
 * @since 0.2.0
 */
class E2AModelsTest {

    @Test
    void utcNowIso_parsesAsInstant() {
        String iso = E2AModels.utcNowIso();
        Instant parsed = Instant.parse(iso);
        assertTrue(parsed.isBefore(Instant.now().plusSeconds(2)));
    }

    @Test
    void protocolVersionConstant() {
        assertEquals("1.0", E2AEnvelope.E2A_PROTOCOL_VERSION);
        assertEquals("1.0", E2AModels.E2A_PROTOCOL_VERSION);
    }

    @Test
    void envelopeRoundTrip_preservesCoreFields() {
        E2AEnvelope env = new E2AEnvelope();
        env.setRequestId("req-123");
        env.setMethod("session/prompt");
        env.setChannel("web");
        env.setSessionId("sess-1");
        env.setChatId("chat-1");
        env.setStream(true);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("prompt", "hello");
        env.setParams(params);
        env.ensureTimestamp();

        Map<String, Object> dict = env.toDict();
        assertEquals("req-123", dict.get("request_id"));
        assertEquals("session/prompt", dict.get("method"));
        assertEquals("web", dict.get("channel"));
        assertEquals("sess-1", dict.get("session_id"));
        assertEquals("chat-1", dict.get("chat_id"));
        assertEquals(Boolean.TRUE, dict.get("is_stream"));
        assertNotNull(dict.get("timestamp"));
        assertNotNull(dict.get("protocol_version"));
        assertEquals("1.0", dict.get("protocol_version"));

        E2AEnvelope rebuilt = E2AEnvelope.fromDict(dict);
        assertEquals("req-123", rebuilt.getRequestId());
        assertEquals("session/prompt", rebuilt.getMethod());
        assertEquals("web", rebuilt.getChannel());
        assertEquals("sess-1", rebuilt.getSessionId());
        assertEquals("chat-1", rebuilt.getChatId());
        assertTrue(rebuilt.isStream());
    }

    @Test
    void mergeParamsToAcpPrompt_promptsFromContentBlocks() {
        E2AEnvelope env = new E2AEnvelope();
        env.setMethod("session/prompt");
        Map<String, Object> params = new LinkedHashMap<>();
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "text");
        block.put("text", "hi");
        params.put("content_blocks", List.of(block));
        env.setParams(params);

        Map<String, Object> merged = E2AModels.mergeParamsToAcpPrompt(env);
        assertNotNull(merged.get("prompt"));
        assertTrue(merged.get("prompt") instanceof List<?>);
        assertFalse(((List<?>) merged.get("prompt")).isEmpty());
    }

    @Test
    void mergeParamsToAcpPrompt_promptsFromTextFallback() {
        E2AEnvelope env = new E2AEnvelope();
        env.setMethod("session/prompt");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("text", "fallback text");
        env.setParams(params);

        Map<String, Object> merged = E2AModels.mergeParamsToAcpPrompt(env);
        Object prompt = merged.get("prompt");
        assertTrue(prompt instanceof List<?>);
        Object first = ((List<?>) prompt).get(0);
        assertTrue(first instanceof Map<?, ?>);
        assertEquals("text", ((Map<?, ?>) first).get("type"));
        assertEquals("fallback text", ((Map<?, ?>) first).get("text"));
    }

    @Test
    void mergeParamsToAcpPrompt_passesThroughNonPromptMethod() {
        E2AEnvelope env = new E2AEnvelope();
        env.setMethod("chat.send");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("text", "hi");
        env.setParams(params);

        Map<String, Object> merged = E2AModels.mergeParamsToAcpPrompt(env);
        // No prompt synthesis for non-session/prompt methods
        assertFalse(merged.containsKey("prompt"));
        assertEquals("hi", merged.get("text"));
    }

    @Test
    void mergeParamsToAcpPrompt_preservesExistingPrompt() {
        E2AEnvelope env = new E2AEnvelope();
        env.setMethod("session/prompt");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("prompt", List.of("preexisting"));
        env.setParams(params);

        Map<String, Object> merged = E2AModels.mergeParamsToAcpPrompt(env);
        assertEquals(List.of("preexisting"), merged.get("prompt"));
    }
}
