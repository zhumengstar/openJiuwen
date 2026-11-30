/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.wire.gateway_push;

import com.openjiuwen.swarm.common.e2a.E2AConstants;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Behavioural parity tests for {@link BuildServerPushWire}.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/gateway_push/wire.py:build_server_push_wire}.
 */
class BuildServerPushWireTest {

    @Test
    @DisplayName("buildServerPushWire: response_kind set -> encodes as E2AResponse (unary)")
    void responseKindUnary() {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("request_id", "r1");
        msg.put("channel_id", "web");
        msg.put("response_kind", "session.metadata");
        msg.put("body", Map.of("key", "value"));
        Map<String, Object> wire = BuildServerPushWire.buildServerPushWire(msg);
        // E2AResponse serializes "response_kind" and "status" at the top level
        assertThat(wire).containsEntry("response_kind", "session.metadata");
        assertThat(wire).containsEntry("status", "succeeded");
        // server_push metadata marker must be set
        Object md = wire.get("metadata");
        assertThat(md).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) md).get(E2AConstants.E2A_WIRE_SERVER_PUSH_KEY)).isEqualTo(true);
    }

    @Test
    @DisplayName("buildServerPushWire: no response_kind -> encodes as AgentResponseChunk")
    void chunkEncoding() {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("request_id", "r2");
        msg.put("channel_id", "web");
        msg.put("payload", Map.of("text", "hi"));
        Map<String, Object> wire = BuildServerPushWire.buildServerPushWire(msg);
        // AgentResponseChunk serializes to E2AResponse wire shape, so the
        // channel is exposed as "channel" (the E2AResponse.channel field).
        assertThat(wire).containsKey("channel");
        assertThat(wire).containsEntry("channel", "web");
        assertThat(wire).containsKey("request_id");
        Object md = wire.get("metadata");
        assertThat(md).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) md).get(E2AConstants.E2A_WIRE_SERVER_PUSH_KEY)).isEqualTo(true);
    }

    @Test
    @DisplayName("buildServerPushWire: null input -> empty map (no NPE)")
    void nullInput() {
        assertThat(BuildServerPushWire.buildServerPushWire(null)).isEmpty();
    }

    @Test
    @DisplayName("buildServerPushWire: response_kind with whitespace is treated as empty")
    void blankResponseKind() {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("request_id", "r3");
        msg.put("channel_id", "web");
        msg.put("response_kind", "   ");
        Map<String, Object> wire = BuildServerPushWire.buildServerPushWire(msg);
        // Falls back to chunk encoding -> has "channel" key (E2AResponse field)
        assertThat(wire).containsEntry("channel", "web");
    }

    @Test
    @DisplayName("buildServerPushWire: user metadata (non-internal) merged in chunk path")
    void chunkMetadataMerge() {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("request_id", "r4");
        msg.put("channel_id", "web");
        msg.put("payload", Map.of("x", 1));
        Map<String, Object> customMd = new LinkedHashMap<>();
        customMd.put("custom_key", "custom_value");
        customMd.put(E2AConstants.E2A_WIRE_SERVER_PUSH_KEY, false);
        msg.put("metadata", customMd);
        Map<String, Object> wire = BuildServerPushWire.buildServerPushWire(msg);
        Object md = wire.get("metadata");
        assertThat(md).isInstanceOf(Map.class);
        Map<?, ?> mdMap = (Map<?, ?>) md;
        // server-push flag must be overwritten to true
        assertThat(mdMap.get(E2AConstants.E2A_WIRE_SERVER_PUSH_KEY)).isEqualTo(true);
        // user metadata preserved
        assertThat(mdMap.get("custom_key")).isEqualTo("custom_value");
    }

    @Test
    @DisplayName("buildServerPushWire: session_id propagated when non-empty")
    void sessionIdPropagated() {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("request_id", "r5");
        msg.put("channel_id", "web");
        msg.put("session_id", "sess-7");
        msg.put("payload", Map.of());
        Map<String, Object> wire = BuildServerPushWire.buildServerPushWire(msg);
        assertThat(wire).containsEntry("session_id", "sess-7");
    }
}
