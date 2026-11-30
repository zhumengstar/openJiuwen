package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * TS {@code AsyncDisposable} hybrid: a function that when called returns
 * the eventual cleanup result, and a thenable that resolves once the
 * dispose settles. In Java this is a {@link java.util.function.Supplier} of
 * a {@link CompletableFuture} (the "call it" half) plus an explicit
 * {@link #asFuture()} accessor for the "await it" half.
 *
 * <p>{@link Fiber#effect} returns an {@code AsyncDisposable}; {@link #get()}
 * triggers the dispose if not already triggered, {@link #asFuture()} is the
 * same future composed with the disposer chain so awaiting it waits for all
 * collected disposables to settle.
 */
public interface AsyncDisposable extends Disposable<CompletableFuture<Void>> {

    @Override
    CompletableFuture<Void> get();

    default CompletableFuture<Void> asFuture() {
        return get();
    }

    default CompletableFuture<Void> then(Function<Void, Void> onFulfilled, Function<Throwable, Void> onRejected) {
        return asFuture().handle((v, err) -> {
            if (err != null && onRejected != null) {
                onRejected.apply(err);
            } else if (onFulfilled != null) {
                onFulfilled.apply(v);
            }
            return v;
        });
    }
}
