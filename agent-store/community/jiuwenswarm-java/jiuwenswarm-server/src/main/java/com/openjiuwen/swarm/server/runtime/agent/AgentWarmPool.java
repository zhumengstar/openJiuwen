/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

/**
 * Bounded lifecycle owner for reusable and prewarmed agent runtimes.
 *
 * <p>Creation is single-flight per {@link AgentPoolKey}. Entries that enter
 * {@link AgentLifecycleState#DRAINING} are never leased again, and every close
 * path is idempotent. Background prewarming is opt-in through
 * {@code JIUWENSWARM_AGENT_PREWARM}; ordinary request acquisition remains
 * available when speculative prewarming is disabled.
 *
 * @since 0.2.5
 */
public final class AgentWarmPool implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(AgentWarmPool.class);
    private static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofMinutes(15);
    private static final Duration DEFAULT_MAX_LIFETIME = Duration.ofHours(4);
    private static final Duration DEFAULT_DRAIN_TIMEOUT = Duration.ofSeconds(10);

    /** Asynchronous factory for one independently closeable runtime. */
    @FunctionalInterface
    public interface Factory {
        CompletionStage<AgentRuntime> create(AgentPoolKey key);
    }

    /** Non-sensitive pool diagnostics. */
    public record Diagnostics(Map<AgentLifecycleState, Integer> states, int leases, int pins,
            int startups, boolean closed) {
    }

    private final Factory factory;
    private final int capacity;
    private final int warmCapacity;
    private final Duration idleTimeout;
    private final Duration maximumLifetime;
    private final Duration drainTimeout;
    private final Clock clock;
    private final boolean prewarmEnabled;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition leaseReleased = lock.newCondition();
    private final Map<AgentPoolKey, Entry> entries = new LinkedHashMap<>();
    private final Map<AgentPoolKey, CompletableFuture<Entry>> startups = new HashMap<>();
    private final Map<UUID, LeaseRegistration> leases = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor workers;
    private final ScheduledExecutorService reaper;
    private long sequence;
    private boolean closed;

    /** Create a production pool with conservative bounded defaults. */
    public AgentWarmPool(Factory factory) {
        this(factory, 32, 8, DEFAULT_IDLE_TIMEOUT, DEFAULT_MAX_LIFETIME,
                DEFAULT_DRAIN_TIMEOUT, Clock.systemUTC(), prewarmEnabledByEnvironment());
    }

    /** Create a pool with explicit lifecycle limits. */
    public AgentWarmPool(Factory factory, int capacity, int warmCapacity, Duration idleTimeout,
            Duration maximumLifetime, Duration drainTimeout, Clock clock, boolean prewarmEnabled) {
        this.factory = Objects.requireNonNull(factory, "factory");
        if (capacity < 1 || warmCapacity < 0 || warmCapacity > capacity) {
            throw new IllegalArgumentException("invalid agent pool capacity");
        }
        this.capacity = capacity;
        this.warmCapacity = warmCapacity;
        this.idleTimeout = positive(idleTimeout, "idleTimeout");
        this.maximumLifetime = positive(maximumLifetime, "maximumLifetime");
        this.drainTimeout = positive(drainTimeout, "drainTimeout");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.prewarmEnabled = prewarmEnabled;
        int workerCount = Math.max(1, Math.min(capacity, 4));
        this.workers = new ThreadPoolExecutor(workerCount, workerCount, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(Math.max(16, capacity * 2)), runnable -> {
                    Thread thread = new Thread(runnable, "agent-pool-worker");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        this.reaper = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "agent-pool-reaper");
            thread.setDaemon(true);
            return thread;
        });
        reaper.scheduleWithFixedDelay(this::evictExpiredSafely, 30, 30, TimeUnit.SECONDS);
    }

    /** Acquire a closeable lease, creating the matching runtime once if necessary. */
    public CompletableFuture<AgentLease> acquire(AgentPoolKey key, String sessionId, String channelId,
            String ownerId) {
        Objects.requireNonNull(key, "key");
        CompletableFuture<Entry> startup;
        lock.lock();
        try {
            requireOpen();
            Entry immediate = reusableEntry(key);
            if (immediate != null) {
                return CompletableFuture.completedFuture(registerLease(immediate, sessionId, channelId, ownerId));
            }
            startup = startups.get(key);
            if (startup == null) {
                makeCapacityForStartup();
                Entry entry = new Entry(key, ++sequence, clock.instant());
                entry.transition(AgentLifecycleState.STARTING);
                entries.put(key, entry);
                startup = new CompletableFuture<>();
                startups.put(key, startup);
                submitStartup(entry, startup);
            }
        } finally {
            lock.unlock();
        }
        return startup.thenApply(entry -> {
            lock.lock();
            try {
                requireOpen();
                if (!entry.isReusable() || !entry.runtime.isReady()) {
                    drainEntryLocked(entry);
                    throw new AgentPoolException("AGENT_NOT_READY", "Agent runtime failed its readiness probe");
                }
                return registerLease(entry, sessionId, channelId, ownerId);
            } finally {
                lock.unlock();
            }
        });
    }

    /** Speculatively prepare a runtime when background prewarming is enabled. */
    public CompletableFuture<Boolean> prewarm(AgentPoolKey key) {
        if (!prewarmEnabled) {
            return CompletableFuture.completedFuture(false);
        }
        lock.lock();
        try {
            requireOpen();
            if (reusableEntry(key) != null || startups.containsKey(key)) {
                return CompletableFuture.completedFuture(false);
            }
            long warm = entries.values().stream().filter(Entry::isUnclaimedReady).count();
            if (warm >= warmCapacity) {
                return CompletableFuture.completedFuture(false);
            }
            makeCapacityForStartup();
            Entry entry = new Entry(key, ++sequence, clock.instant());
            entry.transition(AgentLifecycleState.STARTING);
            entries.put(key, entry);
            CompletableFuture<Entry> startup = new CompletableFuture<>();
            startups.put(key, startup);
            submitStartup(entry, startup);
            return startup.thenApply(ignored -> true);
        } finally {
            lock.unlock();
        }
    }

    /** Pin an existing runtime for a persistent background owner. */
    public boolean pin(AgentPoolKey key) {
        lock.lock();
        try {
            Entry entry = reusableEntry(key);
            if (entry == null) {
                return false;
            }
            entry.pins++;
            entry.lastUsedAt = clock.instant();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Release one background pin. Extra releases are harmless. */
    public boolean unpin(AgentPoolKey key) {
        Entry closeCandidate = null;
        lock.lock();
        try {
            Entry entry = entries.get(key);
            if (entry == null || entry.pins == 0) {
                return false;
            }
            entry.pins--;
            if (entry.pins == 0 && entry.claims == 0 && entry.state == AgentLifecycleState.DRAINING) {
                closeCandidate = entry;
            }
        } finally {
            lock.unlock();
        }
        closeAsynchronously(closeCandidate);
        return true;
    }

    /** Reject a release made with a different owner and release valid leases once. */
    public boolean release(UUID leaseId, String ownerId) {
        LeaseRegistration registration = leases.get(leaseId);
        if (registration == null) {
            return false;
        }
        if (!registration.ownerId.equals(ownerId)) {
            throw new AgentPoolException("LEASE_OWNER_MISMATCH", "Agent lease belongs to a different owner");
        }
        if (!leases.remove(leaseId, registration)) {
            return false;
        }
        Entry closeCandidate = null;
        lock.lock();
        try {
            Entry entry = registration.entry;
            entry.claims = Math.max(0, entry.claims - 1);
            entry.lastUsedAt = clock.instant();
            if (entry.claims == 0) {
                if (entry.state == AgentLifecycleState.LEASED) {
                    entry.transition(AgentLifecycleState.READY);
                }
                if (entry.state == AgentLifecycleState.DRAINING && entry.pins == 0) {
                    closeCandidate = entry;
                }
            }
            leaseReleased.signalAll();
        } finally {
            lock.unlock();
        }
        closeAsynchronously(closeCandidate);
        return true;
    }

    /** Mark matching entries as draining; they accept no further leases. */
    public int drain(Predicate<AgentPoolKey> selector) {
        Objects.requireNonNull(selector, "selector");
        List<Entry> closeCandidates = new ArrayList<>();
        int affected = 0;
        lock.lock();
        try {
            for (Entry entry : entries.values()) {
                if (!selector.test(entry.key) || entry.state == AgentLifecycleState.CLOSED
                        || entry.state == AgentLifecycleState.DRAINING) {
                    continue;
                }
                drainEntryLocked(entry);
                affected++;
                if (entry.claims == 0 && entry.pins == 0) {
                    closeCandidates.add(entry);
                }
            }
        } finally {
            lock.unlock();
        }
        closeCandidates.forEach(this::closeAsynchronously);
        return affected;
    }

    /** Cancel work associated with a live lease without releasing another owner. */
    public CompletableFuture<Void> cancel(UUID leaseId, String ownerId) {
        LeaseRegistration registration = leases.get(leaseId);
        if (registration == null) {
            return CompletableFuture.completedFuture(null);
        }
        if (!registration.ownerId.equals(ownerId)) {
            return CompletableFuture.failedFuture(
                    new AgentPoolException("LEASE_OWNER_MISMATCH", "Agent lease belongs to a different owner"));
        }
        return registration.entry.runtime.cancel(registration.sessionId, ownerId).toCompletableFuture();
    }

    /** Run idle and maximum-lifetime eviction immediately. Useful for deterministic tests. */
    public int evictExpiredNow() {
        Instant now = clock.instant();
        List<AgentPoolKey> expired = new ArrayList<>();
        lock.lock();
        try {
            requireOpen();
            for (Entry entry : entries.values()) {
                boolean lifetimeExpired = !now.isBefore(entry.createdAt.plus(maximumLifetime));
                boolean idleExpired = entry.claims == 0 && entry.pins == 0
                        && !now.isBefore(entry.lastUsedAt.plus(idleTimeout));
                if (lifetimeExpired || idleExpired) {
                    expired.add(entry.key);
                }
            }
        } finally {
            lock.unlock();
        }
        return drain(expired::contains);
    }

    /** Return aggregate lifecycle diagnostics without tenant data or paths. */
    public Diagnostics diagnostics() {
        lock.lock();
        try {
            Map<AgentLifecycleState, Integer> counts = new EnumMap<>(AgentLifecycleState.class);
            for (AgentLifecycleState state : AgentLifecycleState.values()) {
                counts.put(state, 0);
            }
            int pins = 0;
            for (Entry entry : entries.values()) {
                counts.compute(entry.state, (ignored, count) -> count == null ? 1 : count + 1);
                pins += entry.pins;
            }
            return new Diagnostics(Map.copyOf(counts), leases.size(), pins, startups.size(), closed);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        close(drainTimeout);
    }

    /** Drain active leases, cancel remaining tasks, and close entries in reverse creation order. */
    public void close(Duration timeout) {
        Duration bounded = positive(timeout, "timeout");
        List<Entry> snapshot;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            entries.values().forEach(this::drainEntryLocked);
            snapshot = entries.values().stream()
                    .sorted(Comparator.comparingLong((Entry entry) -> entry.sequence).reversed()).toList();
        } finally {
            lock.unlock();
        }

        long deadline = System.nanoTime() + bounded.toNanos();
        lock.lock();
        try {
            while (!leases.isEmpty()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    break;
                }
                try {
                    leaseReleased.awaitNanos(remaining);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            lock.unlock();
        }

        for (LeaseRegistration registration : List.copyOf(leases.values())) {
            try {
                registration.entry.runtime.cancel(registration.sessionId, registration.ownerId)
                        .toCompletableFuture().join();
            } catch (CompletionException error) {
                LOG.warn("Agent task cancellation failed, poolKey={}", registration.entry.key.diagnosticId(), error);
            }
            leases.remove(registration.leaseId, registration);
        }
        for (Entry entry : snapshot) {
            closeEntry(entry);
        }
        List<CompletableFuture<Entry>> pendingStartups;
        lock.lock();
        try {
            pendingStartups = List.copyOf(startups.values());
            startups.clear();
            entries.clear();
        } finally {
            lock.unlock();
        }
        for (CompletableFuture<Entry> startup : pendingStartups) {
            startup.completeExceptionally(new AgentPoolException("POOL_CLOSED", "Agent pool is closed"));
        }
        reaper.shutdownNow();
        workers.shutdownNow();
    }

    private void submitStartup(Entry entry, CompletableFuture<Entry> flight) {
        try {
            workers.execute(() -> startEntry(entry, flight));
        } catch (RejectedExecutionException error) {
            startups.remove(entry.key, flight);
            entry.transition(AgentLifecycleState.FAILED);
            flight.completeExceptionally(new AgentPoolException("POOL_CAPACITY", "Agent startup queue is full", error));
        }
    }

    private void startEntry(Entry entry, CompletableFuture<Entry> flight) {
        try {
            CompletionStage<AgentRuntime> creation = factory.create(entry.key);
            if (creation == null) {
                throw new AgentPoolException("AGENT_START_FAILED", "Agent factory returned no creation stage");
            }
            AgentRuntime runtime = creation.toCompletableFuture().join();
            if (runtime == null) {
                throw new AgentPoolException("AGENT_START_FAILED", "Agent factory returned no runtime");
            }
            entry.runtime = runtime;
            CompletionStage<Void> startup = runtime.start();
            if (startup == null) {
                throw new AgentPoolException("AGENT_START_FAILED", "Agent runtime returned no startup stage");
            }
            startup.toCompletableFuture().join();
            if (!runtime.isReady()) {
                throw new AgentPoolException("AGENT_NOT_READY", "Agent runtime failed its readiness probe");
            }
            boolean closeAfterStart;
            lock.lock();
            try {
                startups.remove(entry.key, flight);
                closeAfterStart = closed || entry.state == AgentLifecycleState.DRAINING;
                if (!closeAfterStart) {
                    entry.transition(AgentLifecycleState.READY);
                    entry.lastUsedAt = clock.instant();
                }
            } finally {
                lock.unlock();
            }
            if (closeAfterStart) {
                closeEntry(entry);
                flight.completeExceptionally(new AgentPoolException("POOL_DRAINING", "Agent runtime was drained"));
            } else {
                flight.complete(entry);
            }
        } catch (CompletionException | AgentPoolException | IllegalArgumentException | IllegalStateException error) {
            failStartup(entry, flight, error);
        }
    }

    private void failStartup(Entry entry, CompletableFuture<Entry> flight, RuntimeException error) {
        lock.lock();
        try {
            startups.remove(entry.key, flight);
            if (entry.state != AgentLifecycleState.DRAINING && entry.state != AgentLifecycleState.CLOSED) {
                entry.transition(AgentLifecycleState.FAILED);
            }
        } finally {
            lock.unlock();
        }
        Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        AgentPoolException failure = error instanceof AgentPoolException poolError ? poolError
                : new AgentPoolException("AGENT_START_FAILED", "Agent runtime startup failed", cause);
        flight.completeExceptionally(failure);
        closeEntry(entry);
    }

    private AgentLease registerLease(Entry entry, String sessionId, String channelId, String ownerId) {
        if (!entry.isReusable()) {
            throw new AgentPoolException("POOL_DRAINING", "Agent runtime is not accepting leases");
        }
        UUID leaseId = UUID.randomUUID();
        String normalizedOwner = requireText(ownerId, "ownerId");
        String normalizedSession = requireText(sessionId, "sessionId");
        String normalizedChannel = requireText(channelId, "channelId");
        entry.claims++;
        entry.lastUsedAt = clock.instant();
        if (entry.state == AgentLifecycleState.READY) {
            entry.transition(AgentLifecycleState.LEASED);
        }
        LeaseRegistration registration = new LeaseRegistration(leaseId, normalizedOwner, normalizedSession, entry);
        leases.put(leaseId, registration);
        return new AgentLease(leaseId, entry.key, normalizedSession, normalizedChannel, normalizedOwner,
                clock.instant(), entry.runtime, this::release);
    }

    private Entry reusableEntry(AgentPoolKey key) {
        Entry entry = entries.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.state == AgentLifecycleState.FAILED || entry.state == AgentLifecycleState.CLOSED) {
            entries.remove(key, entry);
            return null;
        }
        if (!entry.isReusable()) {
            return null;
        }
        if (!entry.runtime.isReady()) {
            drainEntryLocked(entry);
            closeAsynchronously(entry);
            return null;
        }
        return entry;
    }

    private void makeCapacityForStartup() {
        if (entries.size() < capacity) {
            return;
        }
        Entry candidate = entries.values().stream()
                .filter(entry -> entry.claims == 0 && entry.pins == 0 && entry.state != AgentLifecycleState.STARTING)
                .min(Comparator.comparing(entry -> entry.lastUsedAt)).orElse(null);
        if (candidate == null) {
            throw new AgentPoolException("POOL_CAPACITY", "Agent pool capacity is exhausted");
        }
        drainEntryLocked(candidate);
        entries.remove(candidate.key, candidate);
        closeAsynchronously(candidate);
    }

    private void drainEntryLocked(Entry entry) {
        if (entry.state == AgentLifecycleState.CLOSED || entry.state == AgentLifecycleState.DRAINING) {
            return;
        }
        entry.transition(AgentLifecycleState.DRAINING);
    }

    private void closeAsynchronously(Entry entry) {
        if (entry == null) {
            return;
        }
        try {
            workers.execute(() -> closeEntry(entry));
        } catch (RejectedExecutionException error) {
            closeEntry(entry);
        }
    }

    private void closeEntry(Entry entry) {
        lock.lock();
        try {
            // A startup owns the entry until its readiness stage completes. It
            // observes DRAINING/closed and closes the newly-created runtime.
            if (startups.containsKey(entry.key)) {
                return;
            }
        } finally {
            lock.unlock();
        }
        if (!entry.closing.compareAndSet(false, true)) {
            return;
        }
        AgentRuntime runtime = entry.runtime;
        if (runtime != null) {
            try {
                runtime.close().toCompletableFuture().join();
            } catch (CompletionException error) {
                LOG.warn("Agent runtime close failed, poolKey={}", entry.key.diagnosticId(), error);
                lock.lock();
                try {
                    if (entry.state != AgentLifecycleState.CLOSED) {
                        entry.transition(AgentLifecycleState.FAILED);
                    }
                } finally {
                    lock.unlock();
                }
            }
        }
        lock.lock();
        try {
            if (entry.state != AgentLifecycleState.CLOSED) {
                if (entry.state != AgentLifecycleState.DRAINING && entry.state != AgentLifecycleState.FAILED) {
                    drainEntryLocked(entry);
                }
                entry.transition(AgentLifecycleState.CLOSED);
            }
            entries.remove(entry.key, entry);
        } finally {
            lock.unlock();
        }
    }

    private void evictExpiredSafely() {
        try {
            evictExpiredNow();
        } catch (AgentPoolException error) {
            if (!"POOL_CLOSED".equals(error.code())) {
                LOG.warn("Agent pool eviction failed: {}", error.getMessage());
            }
        }
    }

    private void requireOpen() {
        if (closed) {
            throw new AgentPoolException("POOL_CLOSED", "Agent pool is closed");
        }
    }

    private static Duration positive(Duration value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException(field + " must be positive");
        }
        return value;
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.trim();
    }

    private static boolean prewarmEnabledByEnvironment() {
        String raw = System.getenv("JIUWENSWARM_AGENT_PREWARM");
        if (raw == null) {
            return false;
        }
        return switch (raw.trim().toLowerCase()) {
            case "1", "true", "yes", "on" -> true;
            default -> false;
        };
    }

    private static final class Entry {
        private final AgentPoolKey key;
        private final long sequence;
        private final Instant createdAt;
        private final AtomicBoolean closing = new AtomicBoolean();
        private AgentLifecycleState state = AgentLifecycleState.NEW;
        private AgentRuntime runtime;
        private Instant lastUsedAt;
        private int claims;
        private int pins;

        private Entry(AgentPoolKey key, long sequence, Instant createdAt) {
            this.key = key;
            this.sequence = sequence;
            this.createdAt = createdAt;
            this.lastUsedAt = createdAt;
        }

        private void transition(AgentLifecycleState target) {
            state = state.transitionTo(target);
        }

        private boolean isReusable() {
            return runtime != null && (state == AgentLifecycleState.READY || state == AgentLifecycleState.LEASED);
        }

        private boolean isUnclaimedReady() {
            return state == AgentLifecycleState.READY && claims == 0 && pins == 0;
        }
    }

    private record LeaseRegistration(UUID leaseId, String ownerId, String sessionId, Entry entry) {
    }
}
