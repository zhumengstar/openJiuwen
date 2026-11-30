/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * AgentServer ↔ Gateway WebSocket wire codec: {@link E2AResponse} encode/decode with legacy fallback.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.wire_codec}. Decodes inbound JSON into
 * {@link AgentResponse}/{@link AgentResponseChunk} (unwrapping E2A envelopes, falling back to legacy blobs stashed in
 * {@code metadata}); encodes outbound agent objects to E2A wire dicts (stashing the legacy payload into
 * {@code metadata} on failure). {@link #encodeJsonParseErrorWire} produces an {@code E2A.INVALID_JSON} error frame.
 *
 * @since 0.2.0
 */
public final class WireCodec {

    private static final Logger LOG = LoggerFactory.getLogger(WireCodec.class);

    private WireCodec() {
    }

    /**
     * Whether a JSON object is an E2A response wire shape (distinguished from {@link E2AEnvelope} by a non-empty
     * {@code response_kind}).
     *
     * @param data data
     * @return true if E2A response wire shape
     * @since 0.2.0
     */
    public static boolean isE2aResponseWireDict(Map<String, Object> data) {
        if (data == null || "event".equals(data.get("type"))) {
            return false;
        }
        if (!E2AEnvelope.E2A_PROTOCOL_VERSION.equals(data.get("protocol_version"))) {
            return false;
        }
        Object rk = data.get("response_kind");
        return rk instanceof String s && !s.strip().isEmpty();
    }

    /**
     * Parse a non-streaming WebSocket JSON into an {@link AgentResponse}.
     *
     * @param data wire data
     * @return the agent response
     * @throws IllegalArgumentException on unrecognized wire shape
     * @since 0.2.0
     */
    public static AgentResponse parseAgentServerWireUnary(Map<String, Object> data) {
        String rid = String.valueOf(data.getOrDefault("request_id", ""));
        if (isE2aResponseWireDict(data)) {
            E2AResponse e2a;
            try {
                e2a = E2AResponse.fromDict(new LinkedHashMap<>(data));
            } catch (Exception e) {
                LOG.error("[E2A][wire][in][FAIL] stage=from_dict unary request_id={} err={}", rid, e.getMessage(), e);
                throw e;
            }
            Map<String, Object> meta = e2a.getMetadata() != null ? new LinkedHashMap<>(e2a.getMetadata())
                    : new LinkedHashMap<>();
            Object legacy = meta.get(E2AConstants.E2A_WIRE_LEGACY_AGENT_RESPONSE_KEY);
            if (legacy instanceof Map<?, ?> lm) {
                LOG.warn("[E2A][wire][in][fallback] unary request_id={} response_id={} legacy_key={} json_bytes≈{}",
                        rid, e2a.getResponseId(), E2AConstants.E2A_WIRE_LEGACY_AGENT_RESPONSE_KEY,
                        String.valueOf(legacy).getBytes(StandardCharsets.UTF_8).length);
                return rawDictToAgentResponse(mapToObjMap(lm));
            }
            try {
                AgentResponse out = GatewayNormalize.e2aResponseToAgentResponse(e2a);
                LOG.debug("[E2A][wire][in] unary request_id={} response_kind={}", rid, e2a.getResponseKind());
                return out;
            } catch (Exception e) {
                LOG.error("[E2A][wire][in][FAIL] stage=inverse unary request_id={} response_kind={} err={}",
                        rid, e2a.getResponseKind(), e.getMessage(), e);
                Object legacyInv = meta.get(E2AConstants.E2A_WIRE_LEGACY_AGENT_RESPONSE_KEY);
                if (legacyInv instanceof Map<?, ?> lm) {
                    LOG.warn("[E2A][wire][in][fallback] unary inverse failed, using legacy blob request_id={}", rid);
                    return rawDictToAgentResponse(mapToObjMap(lm));
                }
                throw e;
            }
        }
        if (deprecatedUnaryShape(data)) {
            LOG.warn("[E2A][wire][in][deprecated_legacy_shape] unary request_id={} keys={}", rid,
                    data.keySet().stream().limit(24).toList());
            return rawDictToAgentResponse(data);
        }
        throw new IllegalArgumentException(
                "parse_agent_server_wire_unary: unrecognized wire shape keys="
                        + data.keySet().stream().limit(32).toList());
    }

    /**
     * Parse a streaming WebSocket JSON into an {@link AgentResponseChunk}.
     *
     * @param data wire data
     * @return the agent chunk
     * @throws IllegalArgumentException on unrecognized wire shape
     * @since 0.2.0
     */
    public static AgentResponseChunk parseAgentServerWireChunk(Map<String, Object> data) {
        String rid = String.valueOf(data.getOrDefault("request_id", ""));
        if (isE2aResponseWireDict(data)) {
            E2AResponse e2a;
            try {
                e2a = E2AResponse.fromDict(new LinkedHashMap<>(data));
            } catch (Exception e) {
                LOG.error("[E2A][wire][in][FAIL] stage=from_dict chunk request_id={} err={}", rid, e.getMessage(), e);
                throw e;
            }
            Map<String, Object> meta = e2a.getMetadata() != null ? new LinkedHashMap<>(e2a.getMetadata())
                    : new LinkedHashMap<>();
            Object legacy = meta.get(E2AConstants.E2A_WIRE_LEGACY_AGENT_CHUNK_KEY);
            if (legacy instanceof Map<?, ?> lm) {
                LOG.warn("[E2A][wire][in][fallback] chunk request_id={} response_id={} legacy_key={} json_bytes≈{}",
                        rid, e2a.getResponseId(), E2AConstants.E2A_WIRE_LEGACY_AGENT_CHUNK_KEY,
                        String.valueOf(legacy).getBytes(StandardCharsets.UTF_8).length);
                return rawDictToAgentChunk(mapToObjMap(lm));
            }
            try {
                AgentResponseChunk out = GatewayNormalize.e2aResponseToAgentChunk(e2a);
                LOG.debug("[E2A][wire][in] chunk request_id={} response_kind={} is_final={}", rid,
                        e2a.getResponseKind(), e2a.isFinalResponse());
                return out;
            } catch (Exception e) {
                LOG.error("[E2A][wire][in][FAIL] stage=inverse chunk request_id={} response_kind={} is_final={} err={}",
                        rid, e2a.getResponseKind(), e2a.isFinalResponse(), e.getMessage(), e);
                Object legacyInv = meta.get(E2AConstants.E2A_WIRE_LEGACY_AGENT_CHUNK_KEY);
                if (legacyInv instanceof Map<?, ?> lm) {
                    LOG.warn("[E2A][wire][in][fallback] chunk inverse failed, using legacy blob request_id={}", rid);
                    return rawDictToAgentChunk(mapToObjMap(lm));
                }
                throw e;
            }
        }
        if (deprecatedChunkShape(data)) {
            LOG.warn("[E2A][wire][in][deprecated_legacy_shape] chunk request_id={} keys={}", rid,
                    data.keySet().stream().limit(24).toList());
            return rawDictToAgentChunk(data);
        }
        throw new IllegalArgumentException(
                "parse_agent_server_wire_chunk: unrecognized wire shape keys="
                        + data.keySet().stream().limit(32).toList());
    }

    /**
     * Encode an {@link AgentResponse} to an E2A wire dict; on failure stash the full legacy payload into
     * {@code metadata} and log.
     *
     * @param resp agent response
     * @param responseId response id
     * @param sequence sequence number
     * @return the E2A wire dict
     * @since 0.2.0
     */
    public static Map<String, Object> encodeAgentResponseForWire(AgentResponse resp, String responseId, int sequence) {
        String rid = resp.getRequestId();
        try {
            E2AResponse e2a = GatewayNormalize.e2aResponseFromAgentResponse(resp, responseId, sequence, null);
            try {
                return e2a.toDict();
            } catch (Exception te) {
                LOG.error("[E2A][wire][out][FAIL] stage=to_dict unary request_id={} response_id={} err={} "
                        + "legacy_stashed=true", rid, responseId, te.getMessage(), te);
                return fallbackWireUnaryFromLegacy(asDict(resp), responseId, sequence, te);
            }
        } catch (Exception e) {
            LOG.error("[E2A][wire][out][FAIL] stage=encode unary request_id={} response_id={} err={} "
                    + "legacy_stashed=true", rid, responseId, e.getMessage(), e);
            return fallbackWireUnaryFromLegacy(asDict(resp), responseId, sequence, e);
        }
    }

    /**
     * Encode an {@link AgentResponseChunk} to an E2A wire dict; on failure stash the full legacy payload into
     * {@code metadata}.
     *
     * @param chunk agent chunk
     * @param responseId response id
     * @param sequence sequence number
     * @param isStream streaming flag
     * @return the E2A wire dict
     * @since 0.2.0
     */
    public static Map<String, Object> encodeAgentChunkForWire(AgentResponseChunk chunk, String responseId,
            int sequence, boolean isStream) {
        String rid = chunk.getRequestId();
        try {
            E2AResponse e2a = GatewayNormalize.e2aResponseFromAgentChunk(chunk, responseId, sequence, isStream, null);
            try {
                return e2a.toDict();
            } catch (Exception te) {
                LOG.error("[E2A][wire][out][FAIL] stage=to_dict chunk request_id={} response_id={} seq={} err={} "
                        + "legacy_stashed=true", rid, responseId, sequence, te.getMessage(), te);
                return fallbackWireChunkFromLegacy(asDict(chunk), responseId, sequence, te, isStream);
            }
        } catch (Exception e) {
            LOG.error("[E2A][wire][out][FAIL] stage=encode chunk request_id={} response_id={} seq={} err={} "
                    + "legacy_stashed=true", rid, responseId, sequence, e.getMessage(), e);
            return fallbackWireChunkFromLegacy(asDict(chunk), responseId, sequence, e, isStream);
        }
    }

    /**
     * Single-frame E2A-shaped error for inbound JSON parse failures (no legacy blob).
     *
     * @param requestId request id
     * @param channelId channel id
     * @param message error message
     * @param responseId response id (default empty → derived)
     * @return the E2A wire dict
     * @since 0.2.0
     */
    public static Map<String, Object> encodeJsonParseErrorWire(String requestId, String channelId, String message,
            String responseId) {
        String ts = E2AModels.utcNowIso();
        String ridOut = responseId != null && !responseId.isEmpty() ? responseId
                : (requestId != null && !requestId.isEmpty() ? requestId : "invalid-json");

        E2AProvenance prov = new E2AProvenance(E2AConstants.E2A_SOURCE_PROTOCOL_E2A);
        prov.setConverter("jiuwenswarm.common.e2a.wire_codec:encode_json_parse_error_wire");
        prov.setConvertedAt(ts);
        prov.setDetails(Map.of("kind", "json_parse_error"));

        E2AResponse e2a = new E2AResponse();
        e2a.setProtocolVersion(E2AEnvelope.E2A_PROTOCOL_VERSION);
        e2a.setResponseId(ridOut);
        e2a.setRequestId(requestId == null || requestId.isEmpty() ? null : requestId);
        e2a.setSequence(0);
        e2a.setFinalResponse(true);
        e2a.setStatus(E2AConstants.E2A_RESPONSE_STATUS_FAILED);
        e2a.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_E2A_ERROR);
        e2a.setTimestamp(ts);
        e2a.setProvenance(prov);
        e2a.setBody(Map.of("code", "E2A.INVALID_JSON", "message", message, "details", Map.of()));
        e2a.setChannel(channelId == null || channelId.isEmpty() ? null : channelId);
        e2a.setIdentityOrigin(IdentityOrigin.AGENT);
        e2a.setStream(false);
        return e2a.toDict();
    }

    // ==================== private helpers ====================

    private static AgentResponse rawDictToAgentResponse(Map<String, Object> data) {
        AgentResponse r = new AgentResponse(String.valueOf(data.getOrDefault("request_id", "")),
                String.valueOf(data.getOrDefault("channel_id", "")));
        r.setOk(boolOr(data.get("ok"), true));
        r.setPayload(objMapOrNull(data.get("payload")));
        r.setMetadata(objMapOrNull(data.get("metadata")));
        return r;
    }

    private static AgentResponseChunk rawDictToAgentChunk(Map<String, Object> data) {
        AgentResponseChunk c = new AgentResponseChunk(String.valueOf(data.getOrDefault("request_id", "")),
                String.valueOf(data.getOrDefault("channel_id", "")));
        c.setPayload(objMapOrNull(data.get("payload")));
        c.setComplete(boolOr(data.get("is_complete"), false));
        return c;
    }

    private static boolean deprecatedUnaryShape(Map<String, Object> data) {
        return data.containsKey("request_id") && data.containsKey("channel_id") && data.containsKey("ok")
                && !isE2aResponseWireDict(data);
    }

    private static boolean deprecatedChunkShape(Map<String, Object> data) {
        return data.containsKey("request_id") && data.containsKey("channel_id")
                && data.containsKey("is_complete") && data.containsKey("payload")
                && !data.containsKey("ok") && !isE2aResponseWireDict(data);
    }

    private static Map<String, Object> fallbackWireUnaryFromLegacy(Map<String, Object> legacy, String responseId,
            int sequence, Throwable exc) {
        String ts = E2AModels.utcNowIso();
        E2AProvenance prov = new E2AProvenance(E2AConstants.E2A_SOURCE_PROTOCOL_E2A);
        prov.setConverter("jiuwenswarm.common.e2a.wire_codec:_fallback_wire_unary_from_legacy");
        prov.setConvertedAt(ts);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("error", exc.getMessage());
        details.put("kind", "wire_encode_fallback");
        prov.setDetails(details);

        E2AResponse e2a = new E2AResponse();
        e2a.setProtocolVersion(E2AEnvelope.E2A_PROTOCOL_VERSION);
        e2a.setResponseId(responseId);
        e2a.setRequestId(String.valueOf(legacy.getOrDefault("request_id", "")));
        e2a.setSequence(sequence);
        e2a.setFinalResponse(true);
        e2a.setStatus(E2AConstants.E2A_RESPONSE_STATUS_FAILED);
        e2a.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_E2A_ERROR);
        e2a.setTimestamp(ts);
        e2a.setProvenance(prov);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "E2A.WIRE_ENCODE_ERROR");
        body.put("message", "Failed to encode AgentResponse as E2A; see metadata legacy blob");
        Map<String, Object> bodyDetails = new LinkedHashMap<>();
        bodyDetails.put("error", exc.getMessage());
        body.put("details", bodyDetails);
        e2a.setBody(body);
        Object ch = legacy.get("channel_id");
        e2a.setChannel(ch == null || String.valueOf(ch).isEmpty() ? null : String.valueOf(ch));
        e2a.setMetadata(Map.of(E2AConstants.E2A_WIRE_LEGACY_AGENT_RESPONSE_KEY, legacy));
        e2a.setIdentityOrigin(IdentityOrigin.AGENT);
        e2a.setStream(false);
        return e2a.toDict();
    }

    private static Map<String, Object> fallbackWireChunkFromLegacy(Map<String, Object> legacy, String responseId,
            int sequence, Throwable exc, boolean isStream) {
        String ts = E2AModels.utcNowIso();
        E2AProvenance prov = new E2AProvenance(E2AConstants.E2A_SOURCE_PROTOCOL_E2A);
        prov.setConverter("jiuwenswarm.common.e2a.wire_codec:_fallback_wire_chunk_from_legacy");
        prov.setConvertedAt(ts);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("error", exc.getMessage());
        details.put("kind", "wire_encode_chunk_fallback");
        prov.setDetails(details);

        E2AResponse e2a = new E2AResponse();
        e2a.setProtocolVersion(E2AEnvelope.E2A_PROTOCOL_VERSION);
        e2a.setResponseId(responseId);
        e2a.setRequestId(String.valueOf(legacy.getOrDefault("request_id", "")));
        e2a.setSequence(sequence);
        e2a.setFinalResponse(boolOr(legacy.get("is_complete"), false));
        e2a.setStatus(E2AConstants.E2A_RESPONSE_STATUS_FAILED);
        e2a.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_E2A_ERROR);
        e2a.setTimestamp(ts);
        e2a.setProvenance(prov);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "E2A.WIRE_ENCODE_ERROR");
        body.put("message", "Failed to encode AgentResponseChunk as E2A; see metadata legacy blob");
        Map<String, Object> bodyDetails = new LinkedHashMap<>();
        bodyDetails.put("error", exc.getMessage());
        body.put("details", bodyDetails);
        e2a.setBody(body);
        Object ch = legacy.get("channel_id");
        e2a.setChannel(ch == null || String.valueOf(ch).isEmpty() ? null : String.valueOf(ch));
        e2a.setMetadata(Map.of(E2AConstants.E2A_WIRE_LEGACY_AGENT_CHUNK_KEY, legacy));
        e2a.setIdentityOrigin(IdentityOrigin.AGENT);
        e2a.setStream(isStream);
        return e2a.toDict();
    }

    private static Map<String, Object> asDict(AgentResponse resp) {
        return Json.MAPPER.convertValue(resp, Json.MAP_TYPE);
    }

    private static Map<String, Object> asDict(AgentResponseChunk chunk) {
        return Json.MAPPER.convertValue(chunk, Json.MAP_TYPE);
    }

    private static boolean boolOr(Object value, boolean fallback) {
        // Mirror Python bool() truthiness so string "yes"/"1"/"false" and numbers/collections
        // behave like the Python source. A null (key absent after Jackson parse) falls back.
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0;
        }
        if (value instanceof CharSequence cs) {
            return cs.length() > 0;
        }
        if (value instanceof Collection<?> c) {
            return !c.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }

    private static Map<String, Object> mapToObjMap(Map<?, ?> m) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            result.put(String.valueOf(e.getKey()), e.getValue());
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> objMapOrNull(Object value) {
        if (value instanceof Map<?, ?> m) {
            return new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) m);
        }
        return null;
    }

    /**
     * Recursively convert an arbitrary value to a JSON-safe representation.
     * Primitives are returned as-is; {@link java.time.temporal.Temporal} types
     * become ISO strings; {@link Enum} values become their wire value; maps and
     * collections are recursively converted. Mirrors Python {@code _json_safe}.
     *
     * @param value the value to convert
     * @return the JSON-safe value
     */
    static Object jsonSafe(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String || value instanceof Integer || value instanceof Long
                || value instanceof Double || value instanceof Float || value instanceof Boolean) {
            return value;
        }
        if (value instanceof java.time.temporal.Temporal t) {
            return t.toString();
        }
        if (value instanceof Enum<?> e) {
            return e.name();
        }
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                result.put(String.valueOf(e.getKey()), jsonSafe(e.getValue()));
            }
            return result;
        }
        if (value instanceof Collection<?> c) {
            java.util.List<Object> result = new java.util.ArrayList<>();
            for (Object v : c) {
                result.add(jsonSafe(v));
            }
            return result;
        }
        return String.valueOf(value);
    }
}
