package com.openjiuwen.swarm.plugin.cordis.utils;

import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.core.Disposable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * TS {@code @cordisjs/utils List<T>} — an effect-tracked ordered map keyed
 * by an incrementing counter. {@code push(value)} registers a disposable on
 * {@code ctx.effect(...)} so the entry is removed when the fiber disposes.
 * {@code filter}/{@code map} return {@link Stream}s (TS generators).
 *
 * <p>This depends on {@link Context}, so it lives after core in the same
 * single-module tree.
 */
public final class List<T> implements Iterable<T> {

    public final Context ctx;
    final String trace;
    private final Map<Integer, T> inner = new LinkedHashMap<>();
    private int sn = 0;

    public List(Context ctx, String trace) {
        this.ctx = ctx;
        this.trace = trace;
    }

    public int length() {
        return inner.size();
    }

    @SuppressWarnings("unchecked")
    public void push(T value) {
        ctx.effect(() -> {
            int key = ++this.sn;
            this.inner.put(key, value);
            return (Disposable<Void>) () -> {
                this.inner.remove(Integer.valueOf(key));
                return null;
            };
        }, this.trace + ".push()");
    }

    public Stream<T> filter(Predicate<T> predicate) {
        return StreamSupport.stream(inner.values().spliterator(), false)
                .filter(predicate);
    }

    public <U> Stream<U> map(java.util.function.Function<T, U> mapper) {
        return StreamSupport.stream(inner.values().spliterator(), false)
                .map(mapper);
    }

    @Override
    public java.util.Iterator<T> iterator() {
        return inner.values().iterator();
    }

    @Override
    public String toString() {
        return inner.values().toString();
    }
}
