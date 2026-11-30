package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.function.Consumer;

/**
 * A listener callback: TS {@code (...args: any[]) => any}. Java rendering of
 * the JS function-shape — receives the stripped argument array
 * (thisArg and event name already removed) and may return a value.
 *
 * <p>Dispatch modes consume the return value:
 * {@code serial}/{@code bail} stop on the first bail value
 * ({@link EventsService#isBailed}), {@code waterfall} threads the value
 * through the {@code next} continuation. {@code emit}/{@code parallel}
 * ignore it.
 */
@FunctionalInterface
public interface Listener {

    /**
     * Adapt a void {@link Consumer} (the historical Java port shape).
     */
    static Listener from(Consumer<Object[]> consumer) {
        return args -> {
            consumer.accept(args);
            return null;
        };
    }

    Object apply(Object[] args);

    /**
     * Run this listener for side effects only, discarding the value.
     */
    default void accept(Object[] args) {
        apply(args);
    }
}
