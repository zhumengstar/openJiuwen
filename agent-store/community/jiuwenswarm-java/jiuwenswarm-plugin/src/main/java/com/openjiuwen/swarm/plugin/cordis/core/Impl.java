package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.function.Supplier;

/**
 * TS {@code interface Impl} — a registered service implementation: its
 * {@code name}, owning {@link Fiber}, {@code value}, and optional
 * {@code check} guard.
 */
public record Impl(String name, Fiber fiber, Object value, Supplier<Boolean> check) {
    public Impl {
        if (name == null) throw new IllegalArgumentException("Impl.name null");
    }
}
