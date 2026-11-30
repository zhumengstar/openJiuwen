package com.openjiuwen.swarm.plugin.cordis.core;

/**
 * TS {@code type Property = Property.Service | Property.Accessor}. The
 * reflect layer's {@code props} map holds either a marker that {@code name}
 * is a service slot, or an accessor (computed property) with get/set callbacks.
 */
public sealed interface Property permits Property.Service, Property.Accessor {

    @FunctionalInterface
    interface TriFunction<A, B, C, R> {
        R apply(A a, B b, C c);
    }

    @FunctionalInterface
    interface QuadFunction<A, B, C, D, R> {
        R apply(A a, B b, C c, D d);
    }

    /**
     * TS {@code Property.Service} — {@code name} is a service slot.
     */
    record Service() implements Property {
    }

    /**
     * TS {@code Property.Accessor} — a computed property. {@code get} reads,
     * {@code set} writes (may be null for read-only).
     */
    record Accessor(
            TriFunction<Context, Object, String, Object> get,
            QuadFunction<Context, Object, Object, String, Boolean> set
    ) implements Property {
    }
}
