/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Python {@code RestFulAPI._format_response} parity for a 2xx HTTP body.
 *
 * <p>When the body is already a plugin result envelope
 * ({@code errCode}/{@code errMessage}/{@code data}), return it as-is so
 * {@link FlowApiEngine#formatApiOutputs(Object, boolean)} can peel {@code data}
 * and expose fields such as {@code SSTANDARDANSWER} at {@code userFields} top
 * level. Otherwise wrap the parsed JSON (or raw text) under a success envelope,
 * keeping {@code statusCode}/{@code raw_output}/{@code body} for End-alias
 * projection.
 *
 * @since 0.1.3
 */
final class FlowApiHttpEnvelope {
    /** Shared Jackson mapper for HTTP body JSON parse. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Map&lt;String, Object&gt; type token for body parse. */
    private static final TypeReference<Map<String, Object>> MAP_TYPE =
            new TypeReference<Map<String, Object>>() { };

    private FlowApiHttpEnvelope() {
    }

    /**
     * Build the plugin invoke envelope from an HTTP status and body.
     *
     * @param statusCode HTTP status code
     * @param body response body text (may be null)
     * @return plugin invoke envelope {@code {errCode, errMessage, data}}
     */
    static Map<String, Object> fromHttpBody(
            final int statusCode, final String body) {
        final String safeBody = body == null ? "" : body;
        final Map<String, Object> parsed = tryParseJsonObject(safeBody);
        if (hasPluginResultEnvelope(parsed)) {
            return copyStringKeyedMap(parsed);
        }
        return wrapAsSuccessEnvelope(statusCode, safeBody, parsed);
    }

    /**
     * Whether {@code parsed} matches Python's plugin result shape
     * ({@code errCode} + {@code errMessage} + {@code data} all present).
     *
     * @param parsed parsed JSON object (empty when body is not a JSON object)
     * @return true when the map is a plugin result envelope
     */
    static boolean hasPluginResultEnvelope(final Map<String, Object> parsed) {
        return parsed != null
                && parsed.containsKey("errCode")
                && parsed.containsKey("errMessage")
                && parsed.containsKey("data");
    }

    /**
     * Wrap a non-envelope HTTP body as a success envelope.
     *
     * @param statusCode HTTP status code
     * @param safeBody non-null body text
     * @param parsed parsed JSON object (empty when body is not a JSON object)
     * @return success envelope
     */
    private static Map<String, Object> wrapAsSuccessEnvelope(
            final int statusCode,
            final String safeBody,
            final Map<String, Object> parsed) {
        final Map<String, Object> data = new LinkedHashMap<>();
        data.put("statusCode", statusCode);
        data.put(FlowApiEngine.OLD_IR_PLUGIN_RESPONSE, safeBody);
        data.put("body", safeBody);
        if (parsed != null && !parsed.isEmpty()) {
            data.putAll(parsed);
        }
        final Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("errCode", 0);
        envelope.put("errMessage", "success");
        envelope.put("data", data);
        return envelope;
    }

    /**
     * Parse body as a JSON object map; empty map when not an object
     * (G.MET.05 / G.MET.06 — never return null for a Map).
     *
     * @param safeBody non-null body text
     * @return parsed map, or empty map when parse fails / JSON null
     */
    private static Map<String, Object> tryParseJsonObject(
            final String safeBody) {
        try {
            final Map<String, Object> parsed =
                    MAPPER.readValue(safeBody, MAP_TYPE);
            return parsed == null ? new LinkedHashMap<>() : parsed;
        } catch (JsonProcessingException ignored) {
            return new LinkedHashMap<>();
        }
    }

    /**
     * Shallow copy with string keys (preserves nested {@code data} as-is).
     *
     * @param source source map
     * @return mutable copy
     */
    private static Map<String, Object> copyStringKeyedMap(
            final Map<String, Object> source) {
        final Map<String, Object> out = new LinkedHashMap<>();
        source.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }
}
