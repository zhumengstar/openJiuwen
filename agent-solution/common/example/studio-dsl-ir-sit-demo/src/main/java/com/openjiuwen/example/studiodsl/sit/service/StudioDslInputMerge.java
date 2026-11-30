/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.sit.service;

import com.openjiuwen.service.spec.dto.ServeRequest;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Merges structured Start business fields from {@code metadata.inputs} into Runner inputs.
 *
 * <p>Verbatim port of the {@code openJiuwen/agent-solution} PR #560 helper
 * ({@code common/example/studio-dsl-ir-a2a-bridge-demo/.../ServeRequestInputsMerge.java},
 * merge commit {@code 2771745928771fdad60db8311a7cf2b3c9df693b}) so the SIT fixture exercises the
 * same caller-to-Start path as the delivered host. Behavior is unchanged: when the bag is absent,
 * inputs are unchanged; reserved keys are never overwritten or injected.
 */
final class StudioDslInputMerge {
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
    private StudioDslInputMerge() {
        throw new AssertionError("no StudioDslInputMerge instances");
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
