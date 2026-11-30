/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Manual deserializer for {@link E2AResponse}, mirroring Python's {@code _e2a_response_from_dict}.
 *
 * @since 0.2.0
 */
final class E2AResponseDeserializer {

    private E2AResponseDeserializer() {
    }

    static E2AResponse deserialize(Map<String, Object> data) {
        E2AProvenance prov = provenanceFromDict(data.get("provenance"));

        Object originRaw = data.getOrDefault("identity_origin", IdentityOrigin.AGENT.value());
        IdentityOrigin origin;
        if (originRaw instanceof IdentityOrigin io) {
            origin = io;
        } else if (originRaw instanceof String s) {
            origin = IdentityOrigin.fromRaw(s, IdentityOrigin.AGENT);
        } else {
            origin = IdentityOrigin.AGENT;
        }

        int sequence;
        Object seqRaw = data.getOrDefault("sequence", 0);
        try {
            // Mirror Python int(): truncate floats toward zero, coerce bool to 0/1, parse int strings.
            if (seqRaw instanceof Boolean b) {
                sequence = b ? 1 : 0;
            } else if (seqRaw instanceof Number n) {
                sequence = (int) n.doubleValue();
            } else {
                sequence = Integer.parseInt(String.valueOf(seqRaw));
            }
        } catch (NumberFormatException e) {
            sequence = 0;
        }

        Object ch = data.get("channel");
        if (ch == null) {
            ch = data.get("channel_id");
        }

        E2AResponse r = new E2AResponse();
        r.setProtocolVersion(strOr(data.get("protocol_version"), E2AEnvelope.E2A_PROTOCOL_VERSION));
        r.setResponseId(strOrNull(data.get("response_id")));
        r.setRequestId(strOrNull(data.get("request_id")));
        r.setSequence(sequence);
        r.setFinalResponse(boolOr(data.get("is_final"), false));
        r.setStatus(strOr(data.get("status"), E2AConstants.E2A_RESPONSE_STATUS_IN_PROGRESS));
        r.setResponseKind(strOr(data.get("response_kind"), ""));
        r.setTimestamp(normalizeTimestampValue(data.get("timestamp")));
        r.setProvenance(prov);
        r.setBody(objectMap(data.get("body")));
        r.setJsonrpcId(data.get("jsonrpc_id"));
        r.setCorrelationId(strOrNull(data.get("correlation_id")));
        r.setTaskId(strOrNull(data.get("task_id")));
        r.setContextId(strOrNull(data.get("context_id")));
        r.setSessionId(strOrNull(data.get("session_id")));
        r.setMessageId(strOrNull(data.get("message_id")));
        r.setStream(boolOr(data.get("is_stream"), false));
        r.setIdentityOrigin(origin);
        r.setChannel(ch == null ? null : String.valueOf(ch));
        r.setUserId(strOrNull(data.get("user_id")));
        r.setAgentRef(data.get("agent_ref"));
        r.setSourceAgentId(strOrNull(data.get("source_agent_id")));
        r.setMethod(strOrNull(data.get("method")));
        r.setProjections(objectMap(data.get("projections")));
        r.setChannelContext(objectMap(data.get("channel_context")));
        r.setMetadata(objectMap(data.get("metadata")));
        r.setA2aMetadata(objectMap(data.get("a2a_metadata")));
        r.setAcpMeta(objectMap(data.get("acp_meta")));
        return r;
    }

    private static E2AProvenance provenanceFromDict(Object raw) {
        if (raw == null || raw instanceof E2AProvenance p) {
            return raw == null ? new E2AProvenance() : (E2AProvenance) raw;
        }
        if (!(raw instanceof Map<?, ?> map)) {
            return new E2AProvenance();
        }
        E2AProvenance p = new E2AProvenance();
        p.setSourceProtocol(strOr(map.get("source_protocol"), E2AConstants.E2A_SOURCE_PROTOCOL_E2A));
        p.setConverter(strOrNull(map.get("converter")));
        p.setConvertedAt(strOrNull(map.get("converted_at")));
        p.setDetails(objectMap(map.get("details")));
        return p;
    }

    private static String normalizeTimestampValue(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof String s) {
            return s;
        }
        if (raw instanceof Number n) {
            // Preserve sub-second precision (Python uses datetime.fromtimestamp(float(raw))).
            double seconds = n.doubleValue();
            long whole = (long) seconds;
            long nanos = Math.round((seconds - whole) * 1_000_000_000L);
            return Instant.ofEpochSecond(whole, nanos).toString();
        }
        return String.valueOf(raw);
    }

    private static String strOrNull(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String strOr(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value);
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

    private static Map<String, Object> objectMap(Object raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                result.put(String.valueOf(e.getKey()), e.getValue());
            }
        }
        return result;
    }
}
