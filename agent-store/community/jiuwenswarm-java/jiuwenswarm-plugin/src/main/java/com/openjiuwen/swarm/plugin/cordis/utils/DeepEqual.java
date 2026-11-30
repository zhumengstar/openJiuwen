package com.openjiuwen.swarm.plugin.cordis.utils;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * cosmokit {@code deepEqual(a, b)} — treats {@code null} and absent-key
 * identically (TS {@code undefined} vs missing key). Used by loader config
 * diff; wrong behavior → spurious entry reloads.
 */
public final class DeepEqual {

    private DeepEqual() {
    }

    public static boolean deepEqual(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return a == b;

        if (a instanceof Map<?, ?> ma && b instanceof Map<?, ?> mb) {
            // Absent key == null (TS deepEqual treats undefined and missing identically).
            // So we walk the union of keys, comparing values where present and
            // treating absent-on-one-side as null.
            java.util.Set<Object> allKeys = new java.util.LinkedHashSet<>();
            allKeys.addAll(ma.keySet());
            allKeys.addAll(mb.keySet());
            for (Object k : allKeys) {
                Object va = ma.get(k);
                Object vb = mb.get(k);
                if (!deepEqual(va, vb)) return false;
            }
            return true;
        }

        if (a instanceof List<?> la && b instanceof List<?> lb) {
            if (la.size() != lb.size()) return false;
            for (int i = 0; i < la.size(); i++) {
                if (!deepEqual(la.get(i), lb.get(i))) return false;
            }
            return true;
        }

        return Objects.equals(a, b);
    }
}
