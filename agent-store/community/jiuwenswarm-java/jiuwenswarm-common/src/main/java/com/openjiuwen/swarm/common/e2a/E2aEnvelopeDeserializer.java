/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Manual deserializer for {@link E2AEnvelope}, mirroring Python's {@code _envelope_from_dict}.
 *
 * <p>Handles provenance migration, legacy {@code payload} merge, timestamp normalization and the
 * {@code req_method} → {@code method} fallback exactly as the Python source.
 *
 * @since 0.2.0
 */
final class E2AEnvelopeDeserializer {

    private E2AEnvelopeDeserializer() {
    }

    static E2AEnvelope deserialize(Map<String, Object> data) {
        E2AProvenance prov = provenanceFromDict(data.get("provenance"));
        prov = migrateLegacyBinding(data, prov);

        Object originRaw = data.getOrDefault("identity_origin", IdentityOrigin.USER.value());
        IdentityOrigin origin;
        if (originRaw instanceof IdentityOrigin io) {
            origin = io;
        } else if (originRaw instanceof String s) {
            origin = IdentityOrigin.fromRaw(s, IdentityOrigin.USER);
        } else {
            origin = IdentityOrigin.USER;
        }

        Map<String, Object> params = paramsWithOptionalLegacyPayload(data);

        Object authRaw = data.get("auth");
        E2AAuth auth;
        if (authRaw == null) {
            auth = null;
        } else if (authRaw instanceof E2AAuth a) {
            auth = a;
        } else if (authRaw instanceof Map<?, ?> am) {
            auth = new E2AAuth();
            auth.setMethodId(strOrNull(am.get("method_id")));
            auth.setBearerToken(strOrNull(am.get("bearer_token")));
            auth.setApiKeyRef(strOrNull(am.get("api_key_ref")));
            auth.setCredentialRef(strOrNull(am.get("credential_ref")));
            auth.setExtraHeaders(stringMap(am.get("extra_headers")));
            auth.setMeta(objectMap(am.get("_meta")));
        } else {
            auth = null;
        }

        Map<String, Object> channelContext = objectMap(data.get("channel_context"));
        Object metaTop = data.get("metadata");
        if (metaTop instanceof Map<?, ?> mt) {
            Set<String> wireKeys = E2AConstants.E2A_WIRE_INTERNAL_METADATA_KEYS;
            for (Map.Entry<?, ?> e : mt.entrySet()) {
                String k = String.valueOf(e.getKey());
                if (wireKeys.contains(k)) {
                    continue;
                }
                if (!channelContext.containsKey(k)) {
                    channelContext.put(k, e.getValue());
                }
            }
        }

        // Seed app_id into channel_context when absent (mirrors Python _envelope_from_dict).
        Object appId = data.get("app_id");
        if (appId != null && !channelContext.containsKey("app_id")) {
            channelContext.put("app_id", appId);
        }

        Object ch = data.get("channel");
        if (ch == null) {
            ch = data.get("channel_id");
        }

        String rawMethod = strOrNull(data.get("method"));
        if (rawMethod == null && data.containsKey("req_method")) {
            Object rm = data.get("req_method");
            if (rm instanceof String s) {
                rawMethod = s;
            } else {
                rawMethod = enumValue(rm);
            }
        }

        E2AEnvelope env = new E2AEnvelope();
        env.setProtocolVersion(strOr(data.get("protocol_version"), E2AEnvelope.E2A_PROTOCOL_VERSION));
        env.setProvenance(prov);
        env.setRequestId(strOrNull(data.get("request_id")));
        env.setJsonrpcId(data.get("jsonrpc_id"));
        env.setCorrelationId(strOrNull(data.get("correlation_id")));
        env.setTaskId(strOrNull(data.get("task_id")));
        env.setContextId(strOrNull(data.get("context_id")));
        env.setSessionId(strOrNull(data.get("session_id")));
        env.setMessageId(strOrNull(data.get("message_id")));
        env.setTimestamp(normalizeTimestampValue(data.get("timestamp")));
        env.setIdentityOrigin(origin);
        env.setChannel(ch == null ? null : String.valueOf(ch));
        env.setUserId(strOrNull(data.get("user_id")));
        env.setAgentRef(data.get("agent_ref"));
        env.setChatId(strOrNull(data.get("chat_id")));
        env.setSourceAgentId(strOrNull(data.get("source_agent_id")));
        env.setMethod(rawMethod);
        env.setParams(params);
        env.setExtMethod(strOrNull(data.get("ext_method")));
        env.setSessionUpdateKind(strOrNull(data.get("session_update_kind")));
        env.setStream(boolOr(data.get("is_stream"), false));
        env.setExpectedOutputModes(stringList(data.get("expected_output_modes")));
        env.setAuth(auth);
        env.setChannelContext(channelContext);
        env.setA2aMetadata(objectMap(data.get("a2a_metadata")));
        env.setAcpMeta(objectMap(data.get("acp_meta")));
        return env;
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

    private static E2AProvenance migrateLegacyBinding(Map<String, Object> data, E2AProvenance prov) {
        Object legacy = data.get("binding");
        if (legacy == null) {
            return prov;
        }
        if (prov.getDetails().containsKey("migrated_from_binding")) {
            return prov;
        }
        if (legacy instanceof Map<?, ?> m && m.containsKey("value")) {
            legacy = m.get("value");
        }
        String legacyS = legacy == null ? "" : String.valueOf(legacy);
        Map<String, Object> d = new LinkedHashMap<>(prov.getDetails());
        d.put("migrated_from_binding", legacyS);
        String sp = prov.getSourceProtocol();
        if (E2AConstants.E2A_SOURCE_PROTOCOL_E2A.equals(sp)) {
            if (E2AConstants.E2A_SOURCE_PROTOCOL_ACP.equals(legacyS)) {
                sp = E2AConstants.E2A_SOURCE_PROTOCOL_ACP;
            } else if (E2AConstants.E2A_SOURCE_PROTOCOL_A2A.equals(legacyS)) {
                sp = E2AConstants.E2A_SOURCE_PROTOCOL_A2A;
            } else if ("internal".equals(legacyS) || "hybrid".equals(legacyS)) {
                sp = E2AConstants.E2A_SOURCE_PROTOCOL_E2A;
            }
        }
        E2AProvenance result = new E2AProvenance();
        result.setSourceProtocol(sp);
        result.setConverter(prov.getConverter());
        result.setConvertedAt(prov.getConvertedAt());
        result.setDetails(d);
        return result;
    }

    private static Map<String, Object> paramsWithOptionalLegacyPayload(Map<String, Object> data) {
        Map<String, Object> p = objectMap(data.get("params"));
        Object raw = data.get("payload");
        if (!(raw instanceof Map<?, ?> pm) || pm.isEmpty()) {
            return p;
        }
        for (Map.Entry<?, ?> e : pm.entrySet()) {
            String k = String.valueOf(e.getKey());
            if (p.containsKey(k)) {
                continue;
            }
            Object v = e.getValue();
            if (v == null) {
                continue;
            }
            if (v instanceof List<?> l && l.isEmpty()) {
                continue;
            }
            if (v instanceof Map<?, ?> m && m.isEmpty()) {
                continue;
            }
            p.put(k, v);
        }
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

    private static String enumValue(Object obj) {
        if (obj == null) {
            return null;
        }
        try {
            return (String) obj.getClass().getMethod("value").invoke(obj);
        } catch (ReflectiveOperationException e) {
            return String.valueOf(obj);
        }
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

    private static Map<String, String> stringMap(Object raw) {
        Map<String, String> result = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                result.put(String.valueOf(e.getKey()), e.getValue() == null ? null : String.valueOf(e.getValue()));
            }
        }
        return result;
    }

    private static List<String> stringList(Object raw) {
        List<String> result = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                result.add(item == null ? null : String.valueOf(item));
            }
        }
        return result;
    }
}
