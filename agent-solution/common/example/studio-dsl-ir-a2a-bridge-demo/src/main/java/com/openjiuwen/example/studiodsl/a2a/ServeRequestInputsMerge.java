/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.a2a;

import com.openjiuwen.service.spec.dto.ServeRequest;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Merges structured Start business fields from {@code metadata.inputs} into Runner inputs.
 *
 * <p>Phase-1 opt-in for this demo only: when the bag is absent, inputs are unchanged. Reserved
 * keys from {@code JiuwenCoreAgentHandler#buildInputs} (and system keys such as {@code
 * run_context}) are never overwritten or injected from the bag.
 *
 * @since 0.1.1
 */
final class ServeRequestInputsMerge {
    /** Bag key under message or request metadata. */
    static final String INPUTS_BAG_KEY = "inputs";

    private static final Set<String> RESERVED_KEYS = Set.of(
            "query",
            "conversation_id",
            "messages",
            "user_id",
            "space_id",
            "tenant_id",
            // System multimodal/attachment context — clients must not forge request_parts.
            "run_context");

    /**
     * Prevents accidental instantiation of this utility.
     *
     * @throws AssertionError always, when invoked
     */
    private ServeRequestInputsMerge() {
        throw new AssertionError("no ServeRequestInputsMerge instances");
    }

    /**
     * Merges {@code metadata.inputs} entries into {@code inputs} without touching reserved keys.
     *
     * @param inputs Runner inputs map (mutated in place when a bag is present)
     * @param request current serve request; ignored when {@code null}
     */
    static void mergeInto(Map<String, Object> inputs, ServeRequest request) {
        if (inputs == null || request == null) {
            return;
        }
        Optional<Map<?, ?>> bag = resolveInputsBag(request);
        if (bag.isEmpty()) {
            return;
        }
        for (Map.Entry<?, ?> entry : bag.get().entrySet()) {
            Object rawKey = entry.getKey();
            if (!(rawKey instanceof String key) || key.isBlank() || RESERVED_KEYS.contains(key)) {
                continue;
            }
            inputs.put(key, entry.getValue());
        }
    }

    /**
     * Resolves the structured inputs bag: message metadata first, then request metadata.
     *
     * @param request serve request
     * @return bag map when present and typed as a map
     */
    static Optional<Map<?, ?>> resolveInputsBag(ServeRequest request) {
        Optional<Map<?, ?>> fromMessage = asObjectMap(request.lastUserMessageMetadata().get(INPUTS_BAG_KEY));
        if (fromMessage.isPresent()) {
            return fromMessage;
        }
        Map<String, Object> metadata = request.getMetadata();
        if (metadata == null || metadata.isEmpty()) {
            return Optional.empty();
        }
        return asObjectMap(metadata.get(INPUTS_BAG_KEY));
    }

    /**
     * Narrows a raw bag value to a map.
     *
     * @param raw candidate bag value
     * @return map view when {@code raw} is a {@link Map}
     */
    private static Optional<Map<?, ?>> asObjectMap(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return Optional.empty();
        }
        return Optional.of(new LinkedHashMap<>(map));
    }
}
