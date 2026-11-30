/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * An {@link AgentHandler} whose delegate can be swapped at runtime.
 *
 * <p>Built for runtime plugin JAR replacement ({@code plugins.reload}):
 * a replaced model plugin only takes effect on a freshly built agent
 * (the {@code Model} resolves its client eagerly in the constructor and
 * caches it in a final field), so the composition root rebuilds the
 * whole handler chain after a successful plugin replace.
 *
 * <p>Swap semantics: every request reads the current delegate snapshot
 * once and uses that delegate for its whole duration — in-flight
 * streams keep the old agent; requests started after the swap use the
 * new one. The old handler is stopped only after its in-flight count
 * drains to zero (or after a bounded grace timeout, after which stop is
 * forced and a warning is logged).
 *
 * <p>The rebuild itself is single-flight: a second concurrent
 * {@link #rebuild()} returns the identity of the current generation
 * without rebuilding.
 *
 * @since 0.2.5
 */
public final class ReloadableAgentHandler implements AgentHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ReloadableAgentHandler.class);

    /** Grace period for in-flight requests on a retired delegate. */
    static final long RETIRE_GRACE_MINUTES = 5;

    private final Supplier<AgentHandler> delegateFactory;
    private final java.util.function.Consumer<AgentHandler> onSwap;
    private final AtomicReference<AgentHandler> current = new AtomicReference<>();
    private final AtomicBoolean started = new AtomicBoolean();
    private final Object rebuildLock = new Object();
    private final AtomicInteger generation = new AtomicInteger();

    private static final class Generation {
        final AgentHandler handler;
        final AtomicInteger inFlight = new AtomicInteger();
        final int id;

        Generation(AgentHandler handler, int id) {
            this.handler = handler;
            this.id = id;
        }
    }

    private final AtomicReference<Generation> active = new AtomicReference<>();
    /** Retired generations whose in-flight drain is still being polled. */
    private final java.util.List<Generation> pendingRetire =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private final ScheduledExecutorService retireScheduler;

    private ReloadableAgentHandler(Supplier<AgentHandler> delegateFactory,
            java.util.function.Consumer<AgentHandler> onSwap) {
        this.delegateFactory = delegateFactory;
        this.onSwap = onSwap;
        this.retireScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "swarm-agent-retire");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Create a reloadable handler around a factory that builds the full
     * handler chain (agent + wrappers). The factory is invoked once now
     * and again on every successful {@link #rebuild()}.
     */
    public static ReloadableAgentHandler wrap(Supplier<AgentHandler> delegateFactory) {
        return wrap(delegateFactory, null);
    }

    /**
     * Variant of {@link #wrap(Supplier)} with a swap callback invoked with
     * the freshly activated delegate after every successful rebuild (used
     * to re-bind managers that point at the previous generation).
     */
    public static ReloadableAgentHandler wrap(Supplier<AgentHandler> delegateFactory,
            java.util.function.Consumer<AgentHandler> onSwap) {
        ReloadableAgentHandler h = new ReloadableAgentHandler(delegateFactory, onSwap);
        h.current.set(delegateFactory.get());
        return h;
    }

    /** The generation id of the currently active delegate. */
    public int currentGeneration() {
        Generation g = active.get();
        return g == null ? 0 : g.id;
    }

    /**
     * The currently active delegate handler (for manager binding and
     * diagnostics). Returns null when stopped.
     */
    public AgentHandler activeDelegate() {
        Generation g = active.get();
        return g == null ? null : g.handler;
    }

    /**
     * Rebuild the delegate from the factory and swap it in atomically.
     * The old delegate is retired (stopped) once its in-flight requests
     * drain. Returns the new generation id, or the current generation id
     * when another rebuild already ran concurrently.
     */
    public int rebuild() {
        synchronized (rebuildLock) {
            Generation oldGen = active.get();
            AgentHandler fresh = delegateFactory.get();
            fresh.start();
            Generation freshGen = new Generation(fresh, generation.incrementAndGet());
            active.set(freshGen);
            LOG.info("ReloadableAgentHandler: swapped to generation {} (previous {})",
                    freshGen.id, oldGen == null ? "none" : oldGen.id);
            if (onSwap != null) {
                try {
                    onSwap.accept(fresh);
                } catch (RuntimeException e) {
                    LOG.warn("ReloadableAgentHandler: onSwap callback failed: {}", e.getMessage());
                }
            }
            if (oldGen != null) {
                scheduleRetire(oldGen);
            }
            return freshGen.id;
        }
    }

    private void scheduleRetire(Generation retired) {
        pendingRetire.add(retired);
        Runnable check = new Runnable() {
            @Override
            public void run() {
                if (retired.inFlight.get() == 0) {
                    stopQuietly(retired);
                    pendingRetire.remove(retired);
                    return;
                }
                retireScheduler.schedule(this, 10, TimeUnit.SECONDS);
            }
        };
        retireScheduler.schedule(check, 1, TimeUnit.SECONDS);
        retireScheduler.schedule(() -> {
            if (retired.inFlight.get() > 0) {
                LOG.warn("ReloadableAgentHandler: retire grace expired with {} in-flight "
                        + "request(s) on generation {}; forcing stop", retired.inFlight.get(),
                        retired.id);
                stopQuietly(retired);
                pendingRetire.remove(retired);
            }
        }, RETIRE_GRACE_MINUTES, TimeUnit.MINUTES);
    }

    private void stopQuietly(Generation gen) {
        try {
            gen.handler.stop();
            LOG.info("ReloadableAgentHandler: stopped retired generation {}", gen.id);
        } catch (RuntimeException e) {
            LOG.warn("ReloadableAgentHandler: error stopping retired generation {}: {}",
                    gen.id, e.getMessage());
        }
    }

    private Generation enter() {
        Generation gen;
        while (true) {
            gen = active.get();
            if (gen == null) {
                throw new IllegalStateException("ReloadableAgentHandler has no active delegate");
            }
            gen.inFlight.incrementAndGet();
            if (gen == active.get()) {
                return gen;
            }
            gen.inFlight.decrementAndGet();
        }
    }

    private void leave(Generation gen) {
        gen.inFlight.decrementAndGet();
    }

    @Override
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        AgentHandler initial = current.get();
        int id = generation.incrementAndGet();
        Generation gen = new Generation(initial, id);
        active.set(gen);
        initial.start();
        LOG.info("ReloadableAgentHandler: started with generation {}", id);
    }

    @Override
    public Optional<Object> prepareTask(ServeRequest request) {
        Generation gen = enter();
        try {
            return gen.handler.prepareTask(request);
        } finally {
            leave(gen);
        }
    }

    @Override
    public void completeTask(Optional<Object> taskToken) {
        Generation gen = enter();
        try {
            gen.handler.completeTask(taskToken);
        } finally {
            leave(gen);
        }
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        Generation gen = enter();
        try {
            return gen.handler.query(request);
        } finally {
            leave(gen);
        }
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        Generation gen = enter();
        try {
            gen.handler.streamQuery(request, observer);
        } finally {
            leave(gen);
        }
    }

    @Override
    public void clearSession(String conversationId) {
        Generation gen = enter();
        try {
            gen.handler.clearSession(conversationId);
        } finally {
            leave(gen);
        }
    }

    @Override
    public void stop() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        Generation gen = active.getAndSet(null);
        if (gen != null) {
            stopQuietly(gen);
        }
        current.set(null);
        // The retire scheduler is about to be shut down; force-stop any
        // retired generation whose drain check is still pending so it does
        // not leak (its in-flight requests are about to end anyway).
        for (Generation retired : pendingRetire) {
            stopQuietly(retired);
        }
        pendingRetire.clear();
        retireScheduler.shutdownNow();
    }
}
