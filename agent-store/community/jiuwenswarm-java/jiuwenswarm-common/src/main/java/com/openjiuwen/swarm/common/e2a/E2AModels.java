/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * E2A data-model module-level helpers.
 *
 * <p>Mirrors the module-level functions of Python's {@code jiuwenswarm.common.e2a.models}: {@code utc_now_iso()} and
 * {@code merge_params_to_acp_prompt(envelope)}. The dataclasses themselves live in their own classes
 * ({@link E2AEnvelope}, {@link E2AResponse}, {@link E2AProvenance}, {@link E2AFileRef}, {@link E2AAuth}).
 *
 * @since 0.2.0
 */
public final class E2AModels {

    /** E2A payload protocol version. Mirrors Python {@code E2A_PROTOCOL_VERSION}. */
    public static final String E2A_PROTOCOL_VERSION = E2AEnvelope.E2A_PROTOCOL_VERSION;

    private E2AModels() {
    }

    /**
     * Current UTC instant as an RFC 3339 string (used for {@code provenance.converted_at}, response
     * {@code timestamp} defaults).
     *
     * @return the ISO-8601 UTC string
     * @since 0.2.0
     */
    public static String utcNowIso() {
        return Instant.now().toString();
    }

    /**
     * When {@code method == "session/prompt"}, complete the ACP-required {@code prompt} from {@code envelope.params}
     * and return a new params dict.
     *
     * <p>Priority (mirrors Python {@code merge_params_to_acp_prompt}):
     * <ol>
     *   <li>If {@code params.prompt} already set, return unchanged.</li>
     *   <li>Otherwise if {@code params.content_blocks} (non-empty list), use as {@code prompt}.</li>
     *   <li>Otherwise use the first non-empty of {@code params.text}/{@code params.content}/{@code params.query} to
     *       build a single text ContentBlock.</li>
     * </ol>
     * Then merge {@code session_id} and {@code _meta} (from {@code envelope.acp_meta}) as needed.
     *
     * @param envelope envelope
     * @return a new params dict
     * @since 0.2.0
     */
    public static Map<String, Object> mergeParamsToAcpPrompt(E2AEnvelope envelope) {
        Map<String, Object> p = new LinkedHashMap<>(envelope.getParams());
        if (!"session/prompt".equals(envelope.getMethod())) {
            return p;
        }
        if (p.containsKey("prompt")) {
            return p;
        }
        List<Object> blocks = new java.util.ArrayList<>();
        Object cb = p.get("content_blocks");
        if (cb instanceof List<?> list && !list.isEmpty()) {
            blocks.addAll(list);
        } else {
            Object text = firstNonEmptyString(p.get("text"), p.get("content"), p.get("query"));
            if (text != null) {
                Map<String, Object> block = new LinkedHashMap<>();
                block.put("type", "text");
                block.put("text", text);
                blocks.add(block);
            }
        }
        if (!blocks.isEmpty()) {
            p.put("prompt", blocks);
        }
        if (envelope.getSessionId() != null && !p.containsKey("session_id")) {
            p.put("session_id", envelope.getSessionId());
        }
        if (!envelope.getAcpMeta().isEmpty()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> existingMeta = (Map<String, Object>) p.getOrDefault("_meta", new LinkedHashMap<>());
            Map<String, Object> merged = new LinkedHashMap<>(existingMeta);
            merged.putAll(envelope.getAcpMeta());
            p.put("_meta", merged);
        }
        return p;
    }

    private static String firstNonEmptyString(Object... candidates) {
        for (Object c : candidates) {
            if (c instanceof String s && !s.isEmpty()) {
                return s;
            }
        }
        return null;
    }
}
