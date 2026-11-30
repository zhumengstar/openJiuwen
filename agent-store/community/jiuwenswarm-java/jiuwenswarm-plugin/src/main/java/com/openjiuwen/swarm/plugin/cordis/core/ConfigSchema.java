package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.List;

/**
 * TS {@code @standard-schema/spec} / {@code schemastery} {@code ~standard}
 * protocol. Java replacement (SKILL §4.7) — a small interface of our own.
 */
public interface ConfigSchema {

    Result validate(Object config);

    default Object merge(Object... configs) {
        if (configs == null || configs.length == 0) return null;
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        for (Object c : configs) {
            if (c instanceof java.util.Map<?, ?> m) {
                for (var e : m.entrySet()) {
                    out.put(String.valueOf(e.getKey()), e.getValue());
                }
            }
        }
        return out;
    }

    default Object simplify(Object config) {
        return config;
    }

    record Result(Object value, List<Issue> issues) {
        public boolean ok() {
            return issues == null || issues.isEmpty();
        }
    }

    record Issue(String message, List<String> path) {
    }
}
