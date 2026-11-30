package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.function.Supplier;

/**
 * TS {@code type Disposable<T = any> = () => T}. A teardown callback. In
 * Java it's a {@link Supplier} of some result; most disposables return
 * {@code null} (or {@code Void}) synchronously.
 */
@FunctionalInterface
public interface Disposable<T> extends Supplier<T> {

    static Runnable toRunnable(Disposable<?> d) {
        return d::get;
    }

    @Override
    T get();
}
