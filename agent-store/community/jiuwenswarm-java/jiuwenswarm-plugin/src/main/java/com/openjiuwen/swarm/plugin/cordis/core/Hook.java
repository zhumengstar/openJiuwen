package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.function.Consumer;

/**
 * TS {@code interface Hook extends EventOptions} — a registered listener
 * carrying its owning {@link Context} and the {@code callback}.
 *
 * <p>The callback type is {@link Listener} (a {@code Function<Object[], Object>})
 * so dispatch modes that consume listener return values
 * ({@code serial}/{@code bail}/{@code waterfall}) work as in TS. Void
 * listeners pass through the {@link Listener#from(Consumer)} adapter.
 */
record Hook(Context ctx, Listener callback, EventOptions options) {
    boolean isGlobal() {
        return options.global();
    }

    boolean isPrepend() {
        return options.prepend();
    }
}
