package com.openjiuwen.swarm.plugin.cordis.core;

/**
 * TS {@code [symbols.init]} for class plugins that are not {@link Service}
 * subclasses (e.g. the Include entry tree). A class plugin implementing this
 * interface has its {@link #init()} invoked by the fiber's effect runner right
 * after construction, exactly as TS runs {@code instance[Service.init]()}:
 * the returned value must be a valid effect shape ({@link Disposable},
 * {@link java.util.concurrent.CompletableFuture}, {@link Iterable}, or
 * {@link AsyncIterator}) and is collected by the fiber.
 */
@FunctionalInterface
public interface PluginInit {

    /**
     * Run after construction; the return value is consumed by
     * {@code Fiber._execute} as the effect result.
     */
    Object init();
}
