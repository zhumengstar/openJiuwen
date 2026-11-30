package com.openjiuwen.swarm.plugin.cordis.core;

/**
 * TS {@code interface EventOptions} — {@code prepend?: boolean, global?: boolean}.
 */
public record EventOptions(boolean prepend, boolean global) {

    public static final EventOptions DEFAULT = new EventOptions(false, false);

    public static EventOptions prependOnly() {
        return new EventOptions(true, false);
    }

    public static EventOptions globalPrepend() {
        return new EventOptions(true, true);
    }

    public static EventOptions globalOnly() {
        return new EventOptions(false, true);
    }
}
