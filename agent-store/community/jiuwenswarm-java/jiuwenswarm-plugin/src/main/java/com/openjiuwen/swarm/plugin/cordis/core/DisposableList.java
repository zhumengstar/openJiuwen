package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TS {@code class DisposableList<T extends WeakKey>} — an insertion-ordered
 * map keyed by an incrementing serial number, with a {@code WeakMap} for
 * value→sn lookups. Java uses {@link LinkedHashMap} plus a
 * {@link java.util.WeakHashMap} for the reverse index.
 *
 * <p><b>Concurrency (SKILL §4.4):</b> the TS list is single-threaded; the
 * Java one is <em>not</em> thread-safe. Guard every push/delete/clear with
 * the fiber lock when used inside {@link Fiber#effect}.
 */
public final class DisposableList<T> implements Iterable<T> {

    private final Map<Integer, T> map = new LinkedHashMap<>();
    private final java.util.WeakHashMap<T, Integer> weak = new java.util.WeakHashMap<>();
    private int sn = 0;

    public int size() {
        return map.size();
    }

    /**
     * TS {@code push(value)} — returns a remover Runnable.
     */
    public Runnable push(T value) {
        int s = ++this.sn;
        map.put(s, value);
        weak.put(value, s);
        final int key = s;
        return () -> map.remove(Integer.valueOf(key));
    }

    /**
     * TS {@code unshift(value)} — insert at the front (used by internal/listener).
     */
    public Runnable unshift(T value) {
        int s = ++this.sn;
        LinkedHashMap<Integer, T> next = new LinkedHashMap<>();
        next.put(s, value);
        next.putAll(map);
        map.clear();
        map.putAll(next);
        weak.put(value, s);
        final int key = s;
        return () -> map.remove(Integer.valueOf(key));
    }

    public boolean delete(T value) {
        Integer s = weak.get(value);
        if (s == null) return false;
        return map.remove(s) != null;
    }

    /**
     * TS {@code clear()} — returns the values in reverse insertion order.
     */
    public List<T> clear() {
        List<T> values = new ArrayList<>(map.values());
        java.util.Collections.reverse(values);
        map.clear();
        weak.clear();
        return values;
    }

    public List<T> toList() {
        return new ArrayList<>(map.values());
    }

    @Override
    public java.util.Iterator<T> iterator() {
        return map.values().iterator();
    }
}
