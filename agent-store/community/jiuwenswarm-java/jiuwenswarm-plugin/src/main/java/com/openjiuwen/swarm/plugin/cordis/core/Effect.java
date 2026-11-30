package com.openjiuwen.swarm.plugin.cordis.core;

/**
 * TS {@code type Effect = Disposable | Iterable<Disposable> |
 * Promise<Disposable> | AsyncIterable<Disposable>}. The four shapes a
 * plugin's {@code apply} / a service's {@code init} may return. Java
 * dispatches on {@link #type()} inside {@link Fiber#_execute}.
 *
 * <p>We don't enforce sealed-hierarchy at runtime — an effect's {@code apply}
 * may return any of the four shapes directly and {@code Fiber#_execute}
 * uses {@code instanceof} to pick the branch.
 */
public final class Effect {
    private Effect() {
    }
}
