package com.openjiuwen.swarm.plugin.cordis.utils;

import java.util.LinkedHashMap;

/**
 * cosmokit {@code Dict<T>} — an insertion-ordered {@code Record<string, T>}.
 * In Java: a thin alias around {@link LinkedHashMap} preserving insertion
 * order (TS object iteration is insertion-ordered).
 */
public final class Dict {

    private Dict() {
    }

    public static <V> LinkedHashMap<String, V> of() {
        return new LinkedHashMap<>();
    }

    public static <V> LinkedHashMap<String, V> of(String k1, V v1) {
        LinkedHashMap<String, V> m = new LinkedHashMap<>();
        m.put(k1, v1);
        return m;
    }

    public static <V> LinkedHashMap<String, V> of(String k1, V v1, String k2, V v2) {
        LinkedHashMap<String, V> m = new LinkedHashMap<>();
        m.put(k1, v1);
        m.put(k2, v2);
        return m;
    }
}
