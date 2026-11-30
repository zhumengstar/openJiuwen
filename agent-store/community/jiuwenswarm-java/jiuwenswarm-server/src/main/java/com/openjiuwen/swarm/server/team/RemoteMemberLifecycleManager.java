/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.a2a.catalog.RemoteAgentEntry;
import com.openjiuwen.swarm.common.concurrent.Threads;
import org.a2aproject.sdk.spec.AgentCard;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Process-owned lease and health state for remote Team members.
 *
 * <p>The agent-runtime registry remains the card authority. This class adds the
 * missing Team lifecycle around it: single-flight bootstrap, bounded retry,
 * heartbeat, disconnect/reconnect, in-use protection, and atomic replacement.
 */
public final class RemoteMemberLifecycleManager implements AutoCloseable {
    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(30);
    public static final Duration DEFAULT_RETRY_DELAY = Duration.ofSeconds(1);
    public static final int DEFAULT_MAX_RETRIES = 5;

    private final A2ARemoteAgentCardRegistry registry;
    private final HealthProbe probe;
    private final Duration heartbeatInterval;
    private final Duration retryDelay;
    private final int maxRetries;
    private final ScheduledExecutorService scheduler;
    private final Map<String, RemoteState> states = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    public RemoteMemberLifecycleManager(A2ARemoteAgentCardRegistry registry, HealthProbe probe) {
        this(registry, probe, DEFAULT_HEARTBEAT_INTERVAL, DEFAULT_RETRY_DELAY,
                DEFAULT_MAX_RETRIES,
                Executors.newSingleThreadScheduledExecutor(Threads.daemonFactory("team-remote-health-")));
    }

    /** Create a lifecycle manager with explicit timing suitable for deployment policy and system tests. */
    public RemoteMemberLifecycleManager(A2ARemoteAgentCardRegistry registry, HealthProbe probe, Settings settings) {
        this(registry, probe, Objects.requireNonNull(settings, "settings").heartbeatInterval(),
                settings.retryDelay(), settings.maxRetries(),
                Executors.newSingleThreadScheduledExecutor(Threads.daemonFactory("team-remote-health-")));
    }

    RemoteMemberLifecycleManager(A2ARemoteAgentCardRegistry registry, HealthProbe probe,
            Duration heartbeatInterval, Duration retryDelay, int maxRetries,
            ScheduledExecutorService scheduler) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.probe = Objects.requireNonNull(probe, "probe");
        this.heartbeatInterval = positive(heartbeatInterval, "heartbeatInterval");
        this.retryDelay = positive(retryDelay, "retryDelay");
        if (maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries must not be negative");
        }
        this.maxRetries = maxRetries;
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    /** Adopt an entry discovered by agent-runtime and begin heartbeat checks. */
    public void observe(String agentName) {
        ensureOpen();
        String name = required(agentName);
        RemoteAgentEntry entry = registry.get(name).orElseThrow(() -> new RemoteLifecycleException(
                "REMOTE_AGENT_NOT_FOUND", "remote agent is not registered"));
        RemoteState state = states.computeIfAbsent(name, ignored -> new RemoteState());
        synchronized (state) {
            if (state.status == Status.CONNECTED && state.entry == entry) {
                if (state.heartbeat == null || state.heartbeat.isDone()) {
                    scheduleHeartbeat(name, state);
                }
                return;
            }
            adoptEntry(name, state, entry);
        }
    }

    /** Discover and register a remote member once, with a shared bounded retry lifecycle. */
    public CompletableFuture<Snapshot> bootstrap(String agentName, Bootstrapper bootstrapper) {
        ensureOpen();
        String name = required(agentName);
        Objects.requireNonNull(bootstrapper, "bootstrapper");
        RemoteState state = states.computeIfAbsent(name, ignored -> new RemoteState());
        synchronized (state) {
            if (state.bootstrap != null && !state.bootstrap.isDone()) {
                return state.bootstrap;
            }
            state.bootstrapper = bootstrapper;
            state.status = Status.CONNECTING;
            state.retries = 0;
            state.bootstrap = new CompletableFuture<>();
            attemptBootstrap(name, state, 0);
            return state.bootstrap;
        }
    }

    /** Acquire a generation-stable invocation lease. */
    public Lease acquire(String agentName) {
        ensureOpen();
        String name = required(agentName);
        RemoteState state = states.computeIfAbsent(name, ignored -> new RemoteState());
        synchronized (state) {
            RemoteAgentEntry current = registry.get(name).orElse(null);
            if (current == null) {
                state.status = Status.DISCONNECTED;
                throw new RemoteLifecycleException("REMOTE_AGENT_NOT_FOUND", "remote agent is not registered");
            }
            if (state.status == Status.NEW) {
                adoptEntry(name, state, current);
            } else if (state.status == Status.CONNECTED && state.entry != current) {
                adoptEntry(name, state, current);
            }
            if (state.status != Status.CONNECTED) {
                throw new RemoteLifecycleException("REMOTE_AGENT_DISCONNECTED",
                        "remote agent is not connected: " + state.status.name().toLowerCase());
            }
            state.inUse.incrementAndGet();
            return new Lease(name, state.generation, current, state);
        }
    }

    /** Replace a card without invalidating calls holding the previous generation. */
    public Snapshot replace(String agentName, AgentCard card, int timeoutSeconds, boolean streaming) {
        ensureOpen();
        String name = required(agentName);
        Objects.requireNonNull(card, "card");
        RemoteState state = states.computeIfAbsent(name, ignored -> new RemoteState());
        synchronized (state) {
            registry.register(name, card, timeoutSeconds, streaming);
            RemoteAgentEntry entry = registry.get(name).orElseThrow();
            if (state.entry != entry || state.status != Status.CONNECTED) {
                adoptEntry(name, state, entry);
            }
            return toSnapshot(name, state);
        }
    }

    public void reportFailure(String agentName, Throwable error) {
        RemoteState state = states.get(required(agentName));
        if (state == null) {
            return;
        }
        synchronized (state) {
            markDisconnected(agentName, state, state.generation, error);
        }
    }

    /** Report a transport failure only when its lease still owns the active generation. */
    public void reportFailure(Lease lease, Throwable error) {
        if (lease == null || lease.owner() != this) {
            return;
        }
        RemoteState state = lease.state;
        synchronized (state) {
            markDisconnected(lease.agentName, state, lease.generation, error);
        }
    }

    public boolean disconnect(String agentName) {
        RemoteState state = states.get(required(agentName));
        if (state == null) {
            return false;
        }
        synchronized (state) {
            state.status = Status.DISCONNECTED;
            state.lastDisconnectedAt = System.currentTimeMillis();
            cancelHeartbeat(state);
            return true;
        }
    }

    public CompletableFuture<Snapshot> reconnect(String agentName) {
        RemoteState state = states.get(required(agentName));
        if (state != null && state.bootstrapper == null && registry.get(agentName).isPresent()) {
            observe(agentName);
            return CompletableFuture.completedFuture(snapshot(agentName).orElseThrow());
        }
        if (state == null || state.bootstrapper == null) {
            return CompletableFuture.failedFuture(new RemoteLifecycleException(
                    "REMOTE_BOOTSTRAP_UNAVAILABLE", "remote member has no bootstrap source"));
        }
        return bootstrap(agentName, state.bootstrapper);
    }

    public Optional<Snapshot> snapshot(String agentName) {
        RemoteState state = states.get(required(agentName));
        if (state == null) {
            return Optional.empty();
        }
        synchronized (state) {
            return Optional.of(toSnapshot(agentName, state));
        }
    }

    public Map<String, Snapshot> snapshots() {
        Map<String, Snapshot> result = new LinkedHashMap<>();
        states.keySet().stream().sorted().forEach(name -> snapshot(name).ifPresent(value -> result.put(name, value)));
        return Map.copyOf(result);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        states.values().forEach(state -> {
            synchronized (state) {
                state.status = Status.CLOSED;
                cancelHeartbeat(state);
                if (state.retry != null) {
                    state.retry.cancel(false);
                }
                if (state.bootstrap != null && !state.bootstrap.isDone()) {
                    state.bootstrap.completeExceptionally(new RemoteLifecycleException(
                            "REMOTE_LIFECYCLE_CLOSED", "remote lifecycle is closed"));
                }
            }
        });
        scheduler.shutdownNow();
    }

    private void attemptBootstrap(String name, RemoteState state, int attempt) {
        CompletableFuture<Registration> discovery;
        try {
            discovery = state.bootstrapper.discover(name);
        } catch (RuntimeException error) {
            discovery = CompletableFuture.failedFuture(error);
        }
        if (discovery == null) {
            discovery = CompletableFuture.failedFuture(
                    new IllegalStateException("remote bootstrap returned no future"));
        }
        discovery.whenComplete((registration, error) -> {
            synchronized (state) {
                if (closed.get() || state.status == Status.CLOSED) {
                    return;
                }
                if (error == null && registration != null) {
                    registry.register(name, registration.card(), registration.timeoutSeconds(),
                            registration.streaming());
                    RemoteAgentEntry entry = registry.get(name).orElseThrow();
                    if (state.entry != entry || state.status != Status.CONNECTED) {
                        adoptEntry(name, state, entry);
                    }
                    state.bootstrap.complete(toSnapshot(name, state));
                    return;
                }
                state.lastError = safeError(error);
                state.retries = attempt + 1;
                if (attempt >= maxRetries) {
                    state.status = Status.DISCONNECTED;
                    state.lastDisconnectedAt = System.currentTimeMillis();
                    state.bootstrap.completeExceptionally(new RemoteLifecycleException(
                            "REMOTE_BOOTSTRAP_FAILED", "remote bootstrap retries exhausted"));
                    return;
                }
                state.status = Status.RETRYING;
                state.retry = scheduler.schedule(() -> attemptBootstrap(name, state, attempt + 1),
                        retryDelay.toMillis(), TimeUnit.MILLISECONDS);
            }
        });
    }

    private void scheduleHeartbeat(String name, RemoteState state) {
        cancelHeartbeat(state);
        state.heartbeat = scheduler.scheduleWithFixedDelay(() -> heartbeat(name, state),
                heartbeatInterval.toMillis(), heartbeatInterval.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void heartbeat(String name, RemoteState state) {
        RemoteAgentEntry entry;
        long generation;
        synchronized (state) {
            if (closed.get() || state.status != Status.CONNECTED) {
                return;
            }
            entry = registry.get(name).orElse(null);
            generation = state.generation;
            if (entry == null) {
                markDisconnected(name, state, generation,
                        new IllegalStateException("remote registry entry disappeared"));
                return;
            }
        }
        CompletableFuture<Boolean> result;
        try {
            result = probe.healthy(entry);
        } catch (RuntimeException error) {
            synchronized (state) {
                markDisconnected(name, state, generation, error);
            }
            return;
        }
        if (result == null) {
            synchronized (state) {
                markDisconnected(name, state, generation,
                        new IllegalStateException("health probe returned no future"));
            }
            return;
        }
        result.whenComplete((healthy, error) -> {
            synchronized (state) {
                if (state.status != Status.CONNECTED || state.generation != generation || state.entry != entry) {
                    return;
                }
                if (error != null || !Boolean.TRUE.equals(healthy)) {
                    markDisconnected(name, state, generation, error == null
                            ? new IllegalStateException("remote heartbeat failed") : error);
                } else {
                    state.lastHeartbeatAt = System.currentTimeMillis();
                    RemoteAgentEntry replacement = registry.get(name).orElse(null);
                    if (replacement != null && replacement != state.entry) {
                        adoptEntry(name, state, replacement);
                    }
                }
            }
        });
    }

    private void adoptEntry(String name, RemoteState state, RemoteAgentEntry entry) {
        state.status = Status.CONNECTED;
        state.generation++;
        state.lastConnectedAt = System.currentTimeMillis();
        state.lastError = "";
        state.entry = entry;
        scheduleHeartbeat(name, state);
    }

    private void markDisconnected(String name, RemoteState state, long expectedGeneration, Throwable error) {
        if (state.status != Status.CONNECTED || state.generation != expectedGeneration) {
            return;
        }
        state.status = Status.DISCONNECTED;
        state.lastError = safeError(error);
        state.lastDisconnectedAt = System.currentTimeMillis();
        cancelHeartbeat(state);
        if (state.bootstrapper != null) {
            scheduleReconnect(name, state);
        }
    }

    private void scheduleReconnect(String name, RemoteState state) {
        if (state.retry != null && !state.retry.isDone()) {
            return;
        }
        state.retry = scheduler.schedule(() -> bootstrap(name, state.bootstrapper),
                retryDelay.toMillis(), TimeUnit.MILLISECONDS);
    }

    private static void cancelHeartbeat(RemoteState state) {
        if (state.heartbeat != null) {
            state.heartbeat.cancel(false);
            state.heartbeat = null;
        }
    }

    private static Snapshot toSnapshot(String name, RemoteState state) {
        return new Snapshot(name, state.status, state.generation, state.inUse.get(), state.retries,
                state.lastHeartbeatAt, state.lastConnectedAt, state.lastDisconnectedAt, state.lastError);
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new RemoteLifecycleException("REMOTE_LIFECYCLE_CLOSED", "remote lifecycle is closed");
        }
    }

    private static Duration positive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    private static String required(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("remote agent name is required");
        }
        return value.strip();
    }

    private static String safeError(Throwable error) {
        Throwable cause = error;
        while (cause != null && cause.getCause() != null
                && (cause instanceof java.util.concurrent.CompletionException
                || cause instanceof java.util.concurrent.ExecutionException)) {
            cause = cause.getCause();
        }
        String message = cause == null ? "remote operation failed" : cause.getMessage();
        return com.openjiuwen.swarm.common.SensitiveDataFilter.sanitize(
                message == null || message.isBlank() ? "remote operation failed" : message);
    }

    public enum Status {
        NEW, CONNECTING, CONNECTED, RETRYING, DISCONNECTED, CLOSED
    }

    public record Snapshot(String agentName, Status status, long generation, int activeLeases, int retries,
            long lastHeartbeatAt, long lastConnectedAt, long lastDisconnectedAt, String lastError) {
    }

    public record Registration(AgentCard card, int timeoutSeconds, boolean streaming) {
        public Registration {
            Objects.requireNonNull(card, "card");
            if (timeoutSeconds < 1) {
                throw new IllegalArgumentException("timeoutSeconds must be positive");
            }
        }
    }

    /** Remote lifecycle timing and retry policy. */
    public record Settings(Duration heartbeatInterval, Duration retryDelay, int maxRetries) {
        public Settings {
            positive(heartbeatInterval, "heartbeatInterval");
            positive(retryDelay, "retryDelay");
            if (maxRetries < 0) {
                throw new IllegalArgumentException("maxRetries must not be negative");
            }
        }
    }

    @FunctionalInterface
    public interface Bootstrapper {
        CompletableFuture<Registration> discover(String agentName);
    }

    @FunctionalInterface
    public interface HealthProbe {
        CompletableFuture<Boolean> healthy(RemoteAgentEntry entry);
    }

    public final class Lease implements AutoCloseable {
        private final String agentName;
        private final long generation;
        private final RemoteAgentEntry entry;
        private final RemoteState state;
        private final AtomicBoolean released = new AtomicBoolean();

        private Lease(String agentName, long generation, RemoteAgentEntry entry, RemoteState state) {
            this.agentName = agentName;
            this.generation = generation;
            this.entry = entry;
            this.state = state;
        }

        public String agentName() {
            return agentName;
        }

        public long generation() {
            return generation;
        }

        public RemoteAgentEntry entry() {
            return entry;
        }

        /**
         * Start the synchronous remote-call preparation while this generation is current.
         * The returned asynchronous work may continue after a replacement.
         */
        public <T> T start(Supplier<T> starter) {
            Objects.requireNonNull(starter, "starter");
            synchronized (state) {
                if (released.get()) {
                    throw new RemoteLifecycleException("REMOTE_LEASE_RELEASED", "remote invocation lease is closed");
                }
                if (state.status != Status.CONNECTED || state.generation != generation || state.entry != entry) {
                    throw new RemoteLifecycleException("REMOTE_GENERATION_REPLACED",
                            "remote agent generation changed before invocation started");
                }
                return starter.get();
            }
        }

        private RemoteMemberLifecycleManager owner() {
            return RemoteMemberLifecycleManager.this;
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                state.inUse.decrementAndGet();
            }
        }
    }

    private static final class RemoteState {
        private final AtomicInteger inUse = new AtomicInteger();
        private volatile Status status = Status.NEW;
        private volatile long generation;
        private volatile int retries;
        private volatile long lastHeartbeatAt;
        private volatile long lastConnectedAt;
        private volatile long lastDisconnectedAt;
        private volatile String lastError = "";
        private volatile RemoteAgentEntry entry;
        private volatile Bootstrapper bootstrapper;
        private volatile CompletableFuture<Snapshot> bootstrap;
        private volatile ScheduledFuture<?> heartbeat;
        private volatile ScheduledFuture<?> retry;
    }

    /** Stable remote lifecycle failure. */
    public static final class RemoteLifecycleException extends RuntimeException {
        private final String code;

        public RemoteLifecycleException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }
}
