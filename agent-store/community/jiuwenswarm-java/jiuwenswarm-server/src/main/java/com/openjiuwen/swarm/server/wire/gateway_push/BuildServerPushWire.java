/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.wire.gateway_push;

import com.openjiuwen.swarm.common.e2a.E2AConstants;
import com.openjiuwen.swarm.common.e2a.E2AProvenance;
import com.openjiuwen.swarm.common.e2a.E2AResponse;
import com.openjiuwen.swarm.common.e2a.IdentityOrigin;
import com.openjiuwen.swarm.common.e2a.WireCodec;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Encode an AgentServer → Gateway server-push frame in the same
 * E2A wire shape used by the WebSocket single-frame response.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/gateway_push/wire.py:build_server_push_wire}.
 * Two code paths:
 *
 * <ul>
 *   <li>If {@code response_kind} is present, encode as
 *       {@link E2AResponse} (unary shape).</li>
 *   <li>Otherwise encode as
 *       {@link com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk}
 *       (stream chunk shape).</li>
 * </ul>
 *
 * <p>Both branches tag the resulting frame with
 * {@link E2AConstants#E2A_WIRE_SERVER_PUSH_KEY}{@code = true} in the
 * metadata so the Gateway can route the frame as a server-push
 * instead of a request response.
 *
 * @since 0.2.5
 */
public final class BuildServerPushWire {

    private static final String CONVERTER =
            "jiuwenswarm.server.gateway_push.wire:build_server_push_wire";

    private BuildServerPushWire() {
    }

    /**
     * Encode {@code msg} as an E2A push frame. Returns the wire dict
     * the Gateway expects to receive on its WebSocket.
     */
    public static Map<String, Object> buildServerPushWire(Map<String, Object> msg) {
        if (msg == null) {
            return new LinkedHashMap<>();
        }
        Object responseKindObj = msg.get("response_kind");
        String responseKind = responseKindObj == null ? "" : responseKindObj.toString().strip();
        if (!responseKind.isEmpty()) {
            return encodeAsResponse(msg, responseKind);
        }
        return encodeAsChunk(msg);
    }

    private static Map<String, Object> encodeAsResponse(Map<String, Object> msg, String responseKind) {
        E2AResponse resp = new E2AResponse();
        resp.setResponseId(stringValue(msg.get("request_id")));
        resp.setRequestId(stringValue(msg.get("request_id")));
        resp.setSequence(0);
        resp.setFinalResponse(true);
        resp.setStatus(E2AConstants.E2A_RESPONSE_STATUS_SUCCEEDED);
        resp.setResponseKind(responseKind);
        resp.setTimestamp(utcNowIso());
        E2AProvenance provenance = new E2AProvenance();
        provenance.setSourceProtocol("e2a");
        provenance.setConverter(CONVERTER);
        provenance.setConvertedAt(utcNowIso());
        provenance.setDetails(Map.of("kind", "server_push"));
        resp.setProvenance(provenance);
        resp.setBody(msg.get("body") instanceof Map<?, ?> bm
                ? new LinkedHashMap<>((Map<String, Object>) bm)
                : new LinkedHashMap<>());
        resp.setChannel(orEmpty(msg.get("channel_id")));
        resp.setSessionId(stringValueOrNull(msg.get("session_id")));
        resp.setIdentityOrigin(IdentityOrigin.AGENT);
        resp.setStream(false);
        resp.setMetadata(msg.get("metadata") instanceof Map<?, ?> mm
                ? new LinkedHashMap<>((Map<String, Object>) mm)
                : new LinkedHashMap<>());
        Map<String, Object> wire = resp.toDict();
        addServerPushMetadata(wire);
        return wire;
    }

    private static Map<String, Object> encodeAsChunk(Map<String, Object> msg) {
        AgentResponseChunk chunk = new AgentResponseChunk();
        chunk.setRequestId(stringValue(msg.get("request_id")));
        chunk.setChannelId(stringValue(msg.get("channel_id")));
        if (msg.get("payload") instanceof Map<?, ?> pm) {
            chunk.setPayload((Map<String, Object>) pm);
        }
        chunk.setComplete(Boolean.TRUE.equals(msg.get("is_complete")));
        Map<String, Object> wire = WireCodec.encodeAgentChunkForWire(
                chunk, stringValue(msg.get("request_id")), 0, false);
        addServerPushMetadata(wire);
        Object mdObj = msg.get("metadata");
        if (mdObj instanceof Map<?, ?> sm) {
            Map<String, Object> md = wire.get("metadata") instanceof Map<?, ?>
                    ? new LinkedHashMap<>((Map<String, Object>) wire.get("metadata"))
                    : new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : sm.entrySet()) {
                String key = String.valueOf(e.getKey());
                if (E2AConstants.E2A_WIRE_INTERNAL_METADATA_KEYS.contains(key)) {
                    continue;
                }
                md.put(key, e.getValue());
            }
            wire.put("metadata", md);
        }
        Object sid = msg.get("session_id");
        if (sid != null && !sid.toString().strip().isEmpty()) {
            wire.put("session_id", sid.toString());
        }
        return wire;
    }

    private static void addServerPushMetadata(Map<String, Object> wire) {
        Object existing = wire.get("metadata");
        Map<String, Object> md = existing instanceof Map<?, ?>
                ? new LinkedHashMap<>((Map<String, Object>) existing)
                : new LinkedHashMap<>();
        md.put(E2AConstants.E2A_WIRE_SERVER_PUSH_KEY, true);
        wire.put("metadata", md);
    }

    private static String utcNowIso() {
        return java.time.Instant.now().toString();
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String stringValueOrNull(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value);
        return s.isEmpty() ? null : s;
    }

    private static String orEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
