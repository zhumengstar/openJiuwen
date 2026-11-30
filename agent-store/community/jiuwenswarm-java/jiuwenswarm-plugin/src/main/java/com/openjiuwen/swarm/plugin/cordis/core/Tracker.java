package com.openjiuwen.swarm.plugin.cordis.core;

/**
 * TS {@code Tracker} — metadata describing how a tracked service proxies
 * its accesses: {@code associate} (the linked service-name prefix, e.g.
 * {@code "foo"} makes {@code ctx.foo.bar} route to {@code ctx["foo.bar"]}),
 * {@code property} (the slot holding the service's own ctx, conventionally
 * {@code "ctx"}), {@code noShadow} (skip the shadow-layer for this tracker).
 */
public record Tracker(String associate, String property, boolean noShadow) {

    public Tracker(String property) {
        this(null, property, false);
    }

    public Tracker(String associate, String property) {
        this(associate, property, false);
    }
}
