/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** Weak identity keys; values must never retain the key object. */
final class WeakIdentityMap<K extends Object, V extends Object> {
    private final ReferenceQueue<K> queue = new ReferenceQueue<>();
    private final Map<Key<K>, V> entries = new HashMap<>();

    synchronized V computeIfAbsent(K key, Supplier<V> factory) {
        expunge();
        Key<K> lookup = new Key<>(key, null);
        V value = entries.get(lookup);
        if (value == null) {
            value = factory.get();
            entries.put(new Key<>(key, queue), value);
        }
        return value;
    }

    synchronized int size() {
        expunge();
        return entries.size();
    }

    synchronized List<V> valuesSnapshot() {
        expunge();
        return List.copyOf(entries.values());
    }

    private void expunge() {
        Object dead;
        while ((dead = queue.poll()) != null) {
            entries.remove(dead);
        }
    }

    private static final class Key<K extends Object> extends WeakReference<K> {
        private final int hash;

        Key(K referent, ReferenceQueue<K> queue) {
            super(referent, queue);
            hash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            return other instanceof Key<?> key && get() != null && get() == key.get();
        }
    }
}
