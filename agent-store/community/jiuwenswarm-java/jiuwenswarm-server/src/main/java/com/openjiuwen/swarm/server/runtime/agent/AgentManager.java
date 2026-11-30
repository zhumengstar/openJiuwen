/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Coordinates tenant/session ownership over the process-owned warm pool.
 *
 * <p>This manager is deliberately free of a global singleton. Spring or the
 * embedding server owns one instance and closes it exactly once. The pool is
 * the only runtime cache; the manager holds only active task ownership.
 *
 * @since 0.2.5
 */
public final class AgentManager implements AutoCloseable {
    /** Behavior revisions applied when an individual request omits an override. */
    public record Revisions(String channelPolicy, String modelTools, String skills, String runtime) {
        public Revisions {
            channelPolicy = value(channelPolicy);
            modelTools = value(modelTools);
            skills = value(skills);
            runtime = value(runtime);
        }

        public static Revisions initial() {
            return new Revisions("default", "default", "default", "agent-runtime-java");
        }

        private static String value(String candidate) {
            return candidate == null || candidate.isBlank() ? "default" : candidate.trim();
        }
    }

    /** Typed request identity used to construct the complete pool key. */
    public record RequestScope(String tenantId, String sessionId, String ownerId, String channelId,
            String mode, String workMode, String subMode, String projectId, String workspace,
            String modelName, String modelRevision, Revisions revisions) {
        public RequestScope {
            tenantId = required(tenantId, "tenantId");
            sessionId = required(sessionId, "sessionId");
            ownerId = required(ownerId, "ownerId");
            channelId = value(channelId, "default");
            mode = value(mode, "agent");
            workMode = value(workMode, "work");
            subMode = value(subMode, "");
            projectId = value(projectId, "default");
            workspace = value(workspace, "");
            modelName = value(modelName, "");
            modelRevision = value(modelRevision, "unconfigured");
        }
    }

    /** Non-sensitive manager diagnostics. */
    public record Diagnostics(int activeTasks, AgentWarmPool.Diagnostics pool) {
    }

    private final AgentWarmPool warmPool;
    private final Map<TenantSession, ActiveTask> activeTasks = new ConcurrentHashMap<>();
    private final AtomicReference<Revisions> revisions = new AtomicReference<>(Revisions.initial());
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Create a manager over the supplied warm pool. */
    public AgentManager(AgentWarmPool warmPool) {
        this.warmPool = Objects.requireNonNull(warmPool, "warmPool");
    }

    /** Create a manager and its single authoritative runtime pool. */
    public AgentManager(AgentWarmPool.Factory factory) {
        this(new AgentWarmPool(factory));
    }

    /** Acquire one task-owned lease and reject concurrent work for the same tenant/session. */
    public CompletableFuture<AgentLease> acquire(RequestScope request) {
        Objects.requireNonNull(request, "request");
        if (closed.get()) {
            return CompletableFuture.failedFuture(new AgentPoolException("POOL_CLOSED", "Agent manager is closed"));
        }
        Revisions effective = request.revisions() == null ? revisions.get() : request.revisions();
        AgentPoolKey key = new AgentPoolKey(request.tenantId(), request.mode(), request.workMode(), request.subMode(),
                request.projectId(), request.workspace(), request.channelId(), request.modelName(),
                request.modelRevision(), effective.channelPolicy(),
                effective.modelTools(), effective.skills(), effective.runtime());
        TenantSession session = new TenantSession(request.tenantId(), request.sessionId());
        ActiveTask existing = activeTasks.get(session);
        if (existing != null) {
            return CompletableFuture.failedFuture(new AgentPoolException("SESSION_BUSY",
                    "Session already has an active agent task"));
        }
        return warmPool.acquire(key, request.sessionId(), request.channelId(), request.ownerId()).thenApply(lease -> {
            ActiveTask task = new ActiveTask(lease.leaseId(), request.ownerId(), lease);
            ActiveTask raced = activeTasks.putIfAbsent(session, task);
            if (raced != null) {
                lease.close();
                throw new AgentPoolException("SESSION_BUSY", "Session already has an active agent task");
            }
            return lease;
        });
    }

    /** Complete and release the task represented by {@code lease}. */
    public boolean complete(AgentLease lease) {
        if (lease == null) {
            return false;
        }
        TenantSession session = new TenantSession(lease.poolKey().tenantId(), lease.sessionId());
        ActiveTask task = activeTasks.get(session);
        if (task == null) {
            lease.close();
            return false;
        }
        if (!task.leaseId.equals(lease.leaseId()) || !task.ownerId.equals(lease.ownerId())) {
            throw new AgentPoolException("LEASE_OWNER_MISMATCH", "Active task belongs to a different owner");
        }
        if (!activeTasks.remove(session, task)) {
            return false;
        }
        lease.close();
        return true;
    }

    /** Cancel one tenant/session task without affecting any other task. */
    public CompletableFuture<Boolean> cancel(String tenantId, String sessionId, String ownerId) {
        TenantSession key = new TenantSession(required(tenantId, "tenantId"), required(sessionId, "sessionId"));
        ActiveTask task = activeTasks.get(key);
        if (task == null) {
            return CompletableFuture.completedFuture(false);
        }
        if (ownerId != null && !ownerId.isBlank() && !task.ownerId.equals(ownerId.trim())) {
            return CompletableFuture.failedFuture(
                    new AgentPoolException("LEASE_OWNER_MISMATCH", "Active task belongs to a different owner"));
        }
        return warmPool.cancel(task.leaseId, task.ownerId).thenApply(ignored -> true);
    }

    /** Return the active lease only to its owning tenant. */
    public Optional<AgentLease> activeLease(String tenantId, String sessionId) {
        ActiveTask task = activeTasks.get(new TenantSession(required(tenantId, "tenantId"),
                required(sessionId, "sessionId")));
        return task == null ? Optional.empty() : Optional.of(task.lease);
    }

    /** Drain all runtimes for one tenant without disturbing unrelated tenants. */
    public int drainTenant(String tenantId) {
        String normalized = required(tenantId, "tenantId");
        return warmPool.drain(key -> key.tenantId().equals(normalized));
    }

    /**
     * Publish new behavior revisions and drain only entries whose effective
     * revisions differ. Active leases finish on their existing runtime.
     */
    public int updateRevisions(Revisions next) {
        Objects.requireNonNull(next, "next");
        Revisions previous = revisions.getAndSet(next);
        if (previous.equals(next)) {
            return 0;
        }
        return warmPool.drain(key -> !key.channelPolicyRevision().equals(next.channelPolicy())
                || !key.modelToolRevision().equals(next.modelTools())
                || !key.skillRevision().equals(next.skills())
                || !key.runtimeRevision().equals(next.runtime()));
    }

    /** Prewarm an explicit behavior key. */
    public CompletableFuture<Boolean> prewarm(AgentPoolKey key) {
        return warmPool.prewarm(key);
    }

    /** Pin a ready pool entry for a background owner. */
    public boolean pin(AgentPoolKey key) {
        return warmPool.pin(key);
    }

    /** Release a background pin. */
    public boolean unpin(AgentPoolKey key) {
        return warmPool.unpin(key);
    }

    /** Return non-sensitive counts for health and metrics surfaces. */
    public Diagnostics diagnostics() {
        return new Diagnostics(activeTasks.size(), warmPool.diagnostics());
    }

    /** Return the current default revisions. */
    public Revisions revisions() {
        return revisions.get();
    }

    /** Return the sole runtime pool owned by this manager. */
    public AgentWarmPool warmPool() {
        return warmPool;
    }

    /** Close once, delegating bounded drain and cancellation to the pool. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        warmPool.close();
        activeTasks.clear();
    }

    /** Build a safe diagnostic payload with no credentials, prompts, or paths. */
    public Map<String, Object> diagnosticPayload() {
        Diagnostics diagnostics = diagnostics();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("active_tasks", diagnostics.activeTasks());
        result.put("states", diagnostics.pool().states());
        result.put("leases", diagnostics.pool().leases());
        result.put("pins", diagnostics.pool().pins());
        result.put("startups", diagnostics.pool().startups());
        result.put("closed", diagnostics.pool().closed());
        return Map.copyOf(result);
    }

    private static String required(String candidate, String field) {
        if (candidate == null || candidate.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return candidate.trim();
    }

    private static String value(String candidate, String fallback) {
        return candidate == null || candidate.isBlank() ? fallback : candidate.trim();
    }

    private record TenantSession(String tenantId, String sessionId) {
    }

    private record ActiveTask(UUID leaseId, String ownerId, AgentLease lease) {
    }
}
