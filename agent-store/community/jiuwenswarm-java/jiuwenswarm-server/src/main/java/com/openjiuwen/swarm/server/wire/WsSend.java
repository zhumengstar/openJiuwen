/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.wire;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.WsLimits;
import com.openjiuwen.swarm.common.e2a.E2AConstants;
import com.openjiuwen.swarm.common.e2a.WireCodec;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;

import java.util.LinkedHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bounded WebSocket wire sending for AgentServer responses.
 *
 * <p>Mirrors Python's {@code jiuwenswarm/server/ws_send.py} (131
 * LoC). Provides {@link #sendWirePayload} which checks the JSON
 * wire size against
 * {@link com.openjiuwen.swarm.common.WsLimits#AGENT_WS_SEND_BUDGET_BYTES}
 * and substitutes an error frame when the response would overflow
 * the budget.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@code send_wire_payload} -> {@link #sendWirePayload}. Returns
 *       {@code true} on success and {@code false} when the response
 *       was replaced by an error fallback.</li>
 *   <li>{@code _build_oversized_fallback} -> {@link #buildOversizedFallback}.
 *       Preserves routing keys ({@code session_id}, {@code task_id},
 *       {@code context_id}, {@code correlation_id}) and the
 *       {@code E2A_WIRE_SERVER_PUSH_KEY} metadata flag.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class WsSend {

    private static final Logger LOG = LoggerFactory.getLogger(WsSend.class);

    /** Routing keys preserved by the oversized fallback. */
    private static final List<String> ROUTING_KEYS = List.of(
            "session_id", "task_id", "context_id", "correlation_id");

    /** Preview length for the error log. */
    private static final int ERROR_LOG_PREVIEW_CHARS = 1000;

    private WsSend() {
    }

    /**
     * Build the {@code response_too_large} error frame payload.
     * Mirrors Python {@code _oversized_payload}.
     */
    public static Map<String, Object> oversizedPayload(int actualBytes) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("error", "AgentServer response exceeds WebSocket send budget");
        payload.put("code", "response_too_large");
        payload.put("actual_bytes", actualBytes);
        payload.put("max_bytes", WsLimits.AGENT_WS_SEND_BUDGET_BYTES);
        return payload;
    }

    /**
     * Build the fallback wire frame for an oversized response.
     * Mirrors Python {@code _build_oversized_fallback}.
     */
    public static Map<String, Object> buildOversizedFallback(Map<String, Object> wire, int actualBytes) {
        String requestId = String.valueOf(wire.getOrDefault("request_id", ""));
        String responseId = String.valueOf(wire.getOrDefault("response_id", requestId));
        String channelId = String.valueOf(wire.getOrDefault("channel", ""));
        int sequence = intValue(wire.get("sequence"));
        Object agentRef = wire.get("agent_ref");
        Map<String, Object> payload = oversizedPayload(actualBytes);

        Map<String, Object> fallback;
        Object isStream = wire.get("is_stream");
        if (Boolean.TRUE.equals(isStream)) {
            payload.put("event_type", "chat.error");
            AgentResponseChunk chunk = new AgentResponseChunk();
            chunk.setRequestId(requestId);
            chunk.setChannelId(channelId);
            chunk.setPayload(payload);
            chunk.setComplete(true);
            chunk.setAgentRef(agentRef);
            fallback = WireCodec.encodeAgentChunkForWire(chunk, responseId, sequence, true);
        } else if ("event".equals(wire.get("type"))) {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("type", "event");
            event.put("event", "response.error");
            event.put("payload", payload);
            fallback = event;
        } else {
            AgentResponse resp = new AgentResponse();
            resp.setRequestId(requestId);
            resp.setChannelId(channelId);
            resp.setOk(false);
            resp.setPayload(payload);
            resp.setAgentRef(agentRef);
            fallback = WireCodec.encodeAgentResponseForWire(resp, responseId, sequence);
        }
        for (String key : ROUTING_KEYS) {
            Object v = wire.get(key);
            if (v != null) {
                fallback.put(key, v);
            }
        }
        Object sourceMetadata = wire.get("metadata");
        if (sourceMetadata instanceof Map<?, ?> sm
                && Boolean.TRUE.equals(sm.get(E2AConstants.E2A_WIRE_SERVER_PUSH_KEY))) {
            Map<String, Object> md = fallback.get("metadata") instanceof Map<?, ?>
                    ? new LinkedHashMap<>((Map<String, Object>) fallback.get("metadata"))
                    : new LinkedHashMap<>();
            md.put(E2AConstants.E2A_WIRE_SERVER_PUSH_KEY, true);
            fallback.put("metadata", md);
        }
        return fallback;
    }

    /**
     * Send one bounded wire payload, replacing oversized data with an
     * error frame. Returns {@code true} on success and {@code false}
     * when the fallback was sent.
     *
     * @param sink the WebSocket-like sink to send to. Must implement
     *             {@link Sink#sendText(String)}.
     * @param wire the wire frame to send.
     */
    public static boolean sendWirePayload(Sink sink, Map<String, Object> wire) {
        String serialized = Json.stringify(wire);
        int actualBytes = serialized.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (actualBytes <= WsLimits.AGENT_WS_SEND_BUDGET_BYTES) {
            sink.sendText(serialized);
            return true;
        }
        String preview = serialized.length() > ERROR_LOG_PREVIEW_CHARS
                ? serialized.substring(0, ERROR_LOG_PREVIEW_CHARS) + "...(truncated)"
                : serialized;
        LOG.error("AgentServer WebSocket response too large: request_id={} session_id={} "
                        + "channel={} type={} is_stream={} response_kind={} actual_bytes={} max_bytes={} preview={}",
                wire.get("request_id"),
                wire.get("session_id"),
                wire.get("channel") != null ? wire.get("channel") : wire.get("channel_id"),
                wire.get("type"),
                wire.get("is_stream"),
                wire.get("response_kind"),
                actualBytes,
                WsLimits.AGENT_WS_SEND_BUDGET_BYTES,
                preview);
        Map<String, Object> fallback = buildOversizedFallback(wire, actualBytes);
        String fallbackJson = Json.stringify(fallback);
        int fallbackBytes = fallbackJson.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (fallbackBytes > WsLimits.AGENT_WS_SEND_BUDGET_BYTES) {
            throw new IllegalStateException("oversized fallback exceeds WebSocket send budget: "
                    + "actual_bytes=" + fallbackBytes
                    + " max_bytes=" + WsLimits.AGENT_WS_SEND_BUDGET_BYTES);
        }
        sink.sendText(fallbackJson);
        return false;
    }

    private static int intValue(Object value) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value == null) {
            return 0;
        }
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    /**
     * Minimal sink interface — the WebSocket library (Spring's
     * WebSocketSession, Jetty, etc.) provides a {@code sendMessage}
     * that maps to {@link #sendText(String)}.
     */
    public interface Sink {
        void sendText(String text);
    }
}
