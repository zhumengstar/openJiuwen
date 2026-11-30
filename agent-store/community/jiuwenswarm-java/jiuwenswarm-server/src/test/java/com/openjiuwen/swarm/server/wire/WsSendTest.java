/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.wire;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Behavioural parity tests for {@link WsSend}.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/ws_send.py} test surface — bounded
 * wire send + oversized fallback encoding.
 */
class WsSendTest {

    /** Capturing test sink. */
    private static final class CapturingSink implements WsSend.Sink {
        final List<String> sent = new ArrayList<>();

        @Override
        public void sendText(String text) {
            sent.add(text);
        }
    }

    @Test
    @DisplayName("sendWirePayload: small payload returns true and is sent verbatim")
    void smallPayload() {
        CapturingSink sink = new CapturingSink();
        Map<String, Object> wire = Map.of(
                "type", "event", "event", "test",
                "request_id", "r1", "session_id", "s1");
        assertThat(WsSend.sendWirePayload(sink, wire)).isTrue();
        assertThat(sink.sent).hasSize(1);
    }

    @Test
    @DisplayName("sendWirePayload: oversized payload returns false and is replaced with error fallback")
    void oversizedPayload() {
        CapturingSink sink = new CapturingSink();
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("type", "event");
        wire.put("event", "test");
        wire.put("request_id", "r1");
        wire.put("session_id", "s1");
        // Stuff a huge string to force overflow
        wire.put("huge", "x".repeat(8 * 1024 * 1024));
        boolean ok = WsSend.sendWirePayload(sink, wire);
        assertThat(ok).isFalse();
        assertThat(sink.sent).hasSize(1);
        assertThat(sink.sent.get(0)).contains("response_too_large");
    }

    @Test
    @DisplayName("sendWirePayload: stream wire with is_stream=true uses chunk encoding")
    void streamEncoding() {
        CapturingSink sink = new CapturingSink();
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("is_stream", true);
        wire.put("request_id", "r2");
        wire.put("channel", "web");
        wire.put("payload", Map.of("text", "hi"));
        // The fallback path replaces the payload with an error
        wire.put("huge", "x".repeat(8 * 1024 * 1024));
        WsSend.sendWirePayload(sink, wire);
        // Stream fallback path encodes AgentResponseChunk -> "channel_id" key
        assertThat(sink.sent.get(0)).containsAnyOf("channel_id", "channel");
    }

    @Test
    @DisplayName("sendWirePayload: routing keys preserved in fallback")
    void routingKeysPreserved() {
        CapturingSink sink = new CapturingSink();
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("type", "event");
        wire.put("request_id", "r3");
        wire.put("session_id", "session-7");
        wire.put("task_id", "task-9");
        wire.put("context_id", "ctx-1");
        wire.put("correlation_id", "corr-1");
        wire.put("huge", "x".repeat(8 * 1024 * 1024));
        WsSend.sendWirePayload(sink, wire);
        String sent = sink.sent.get(0);
        assertThat(sent).contains("session-7");
        assertThat(sent).contains("task-9");
        assertThat(sent).contains("ctx-1");
        assertThat(sent).contains("corr-1");
    }

    @Test
    @DisplayName("oversizedPayload: contains the budget + actual size + code")
    void oversizedPayloadShape() {
        Map<String, Object> p = WsSend.oversizedPayload(123456);
        assertThat(p).containsEntry("code", "response_too_large");
        assertThat(p).containsEntry("actual_bytes", 123456);
        assertThat(p.get("max_bytes")).isNotNull();
    }

    @Test
    @DisplayName("buildOversizedFallback: includes the original request_id (stream chunk path)")
    void fallbackRequestId() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("request_id", "req-abc");
        wire.put("is_stream", true);
        wire.put("channel", "web");
        wire.put("huge", "x".repeat(8 * 1024 * 1024));
        Map<String, Object> fallback = WsSend.buildOversizedFallback(wire, 8_000_000);
        // The stream chunk path encodes via AgentResponseChunk -> E2AResponse
        // which carries request_id at the top level of the wire frame.
        assertThat(fallback).containsEntry("request_id", "req-abc");
    }
}
