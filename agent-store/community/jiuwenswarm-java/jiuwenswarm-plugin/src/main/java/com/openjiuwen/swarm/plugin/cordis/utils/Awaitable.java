package com.openjiuwen.swarm.plugin.cordis.utils;

import java.util.concurrent.CompletableFuture;

/**
 * cosmokit {@code Awaitable<T>} helpers. On JDK 17 each method picks sync-or-async
 * statically; the TS union becomes a plain {@code Object} that may be a
 * {@link CompletableFuture}.
 */
public final class Awaitable {

    private Awaitable() {
    }

    public static boolean isFuture(Object value) {
        return value instanceof CompletableFuture<?>;
    }

    @SuppressWarnings("unchecked")
    public static <T> CompletableFuture<T> await(Object value) {
        if (value instanceof CompletableFuture<?> cf) {
            return (CompletableFuture<T>) cf;
        }
        return CompletableFuture.completedFuture((T) value);
    }

    public static Throwable errorOf(Object value) {
        if (value instanceof Throwable t) return t;
        if (value instanceof CompletableFuture<?> cf && cf.isCompletedExceptionally()) {
            try {
                cf.join();
            } catch (Throwable e) {
                return e;
            }
        }
        return null;
    }
}
