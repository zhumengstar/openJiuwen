package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TS {@code Inject} — the {@code @Inject(name, config?)} decorator and the
 * {@code Inject.resolve(inject)} helper. In Java (no decorators — SKILL §3.5,
 * divergence #4) class-level inject is a {@link Map} returned by
 * {@link Plugin#inject()}; method-level inject becomes an explicit
 * {@code ctx.inject(deps, this::method)} call from the constructor.
 *
 * <p>{@link #resolve(Map)} normalizes the {@code Inject} value (array,
 * checkProto-marked object, plain object) into a {@link Map} with null
 * configs filled in as null.
 */
public final class Inject {

    private Inject() {
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> resolve(Map<String, Object> inject) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (inject == null) return result;
        for (var e : inject.entrySet()) {
            result.put(e.getKey(), e.getValue() == null ? null : e.getValue());
        }
        return result;
    }

    /**
     * Convenience overload for an array-form {@code ["foo", "bar"]}.
     */
    public static Map<String, Object> resolve(List<String> inject) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (inject == null) return result;
        for (String name : inject) {
            result.put(name, null);
        }
        return result;
    }

    /**
     * TS {@code Inject.resolve(fiber.entry.options.inject, fiber.inject)} —
     * merge entry-level inject declarations into an existing fiber inject map
     * without overwriting existing entries.
     */
    public static void mergeInto(Map<String, Object> target, Map<String, Object> source) {
        if (target == null || source == null) return;
        for (var e : source.entrySet()) {
            target.putIfAbsent(e.getKey(), e.getValue() == null ? null : e.getValue());
        }
    }
}
