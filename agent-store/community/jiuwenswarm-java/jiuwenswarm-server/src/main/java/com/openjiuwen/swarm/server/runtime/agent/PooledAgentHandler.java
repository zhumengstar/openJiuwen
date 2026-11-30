/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

import com.openjiuwen.core.sysop.cwd.CwdContext;
import com.openjiuwen.core.sysop.CwdState;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Agent Runtime Java adapter that brackets every request with a typed pool lease.
 *
 * <p>The delegate remains responsible for model execution. This wrapper aligns
 * JiuwenSwarm ownership with Agent Runtime Java's
 * {@link AgentHandler#prepareTask(ServeRequest)} and
 * {@link AgentHandler#completeTask(Optional)} contract.
 *
 * @since 0.2.5
 */
public final class PooledAgentHandler implements AgentHandler {
    private final UUID handlerId = UUID.randomUUID();
    private final AgentHandler delegate;
    private final TenantAgentPool tenantPool;
    private final AtomicBoolean started;
    private final Map<String, TaskToken> activeTasks = new ConcurrentHashMap<>();
    private final Map<String, java.lang.ref.WeakReference<AgentHandler>> interruptedHandlers = new ConcurrentHashMap<>();

    private PooledAgentHandler(AgentHandler delegate, TenantAgentPool tenantPool, AtomicBoolean started) {
        this.delegate = delegate;
        this.tenantPool = Objects.requireNonNull(tenantPool, "tenantPool");
        this.started = Objects.requireNonNull(started, "started");
    }

    /** Wrap a runtime handler with a bounded, explicitly owned lifecycle pool. */
    public static PooledAgentHandler wrap(AgentHandler delegate) {
        Objects.requireNonNull(delegate, "delegate");
        AtomicBoolean ready = new AtomicBoolean();
        AgentWarmPool pool = new AgentWarmPool(key -> CompletableFuture.completedFuture(
                new SharedRuntime(ready)));
        return new PooledAgentHandler(delegate, new TenantAgentPool(new AgentManager(pool)), ready);
    }

    /** Create a handler that routes each pool key to an independently owned runtime handler. */
    public static PooledAgentHandler route(AgentWarmPool.Factory factory) {
        Objects.requireNonNull(factory, "factory");
        return new PooledAgentHandler(null, new TenantAgentPool(new AgentManager(factory)), new AtomicBoolean());
    }

    @Override
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        try {
            if (delegate != null) {
                delegate.start();
            }
        } catch (RuntimeException | Error error) {
            started.set(false);
            throw error;
        }
    }

    @Override
    public Optional<Object> prepareTask(ServeRequest request) {
        AgentLease lease = tenantPool.acquire(request).join();
        Optional<Object> delegateToken = Optional.empty();
        try {
            AgentHandler selected = handler(lease);
            delegateToken = selected.prepareTask(request);
            TaskToken token = new TaskToken(handlerId, lease, selected, delegateToken, new AtomicBoolean());
            TaskToken existing = activeTasks.putIfAbsent(taskKey(request), token);
            if (existing != null) {
                selected.completeTask(delegateToken);
                tenantPool.complete(lease);
                throw new AgentPoolException("SESSION_BUSY", "Session already has an active runtime task");
            }
            return Optional.of(token);
        } catch (AgentPoolException | IllegalArgumentException | IllegalStateException error) {
            tenantPool.complete(lease);
            throw error;
        }
    }

    @Override
    public void completeTask(Optional<Object> taskToken) {
        if (taskToken == null || taskToken.isEmpty() || !(taskToken.get() instanceof TaskToken token)
                || !handlerId.equals(token.handlerId) || !token.completed.compareAndSet(false, true)) {
            return;
        }
        try {
            token.handler.completeTask(token.delegateToken);
        } finally {
            activeTasks.remove(taskKey(token.lease), token);
            tenantPool.complete(token.lease);
        }
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        try (WorkspaceBinding ignored = WorkspaceBinding.from(request)) {
            return activeHandler(request).query(request);
        }
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        try (WorkspaceBinding ignored = WorkspaceBinding.from(request)) {
            AgentHandler selected = activeHandler(request);
            interruptedHandlers.remove(request.getConversationId());
            selected.streamQuery(request, new QueryStreamObserver() {
                @Override
                public void onNext(QueryChunk chunk) {
                    if (QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())
                            || chunk.getData() instanceof Map<?, ?> data
                                    && "permission.awaiting".equals(data.get("type"))) {
                        interruptedHandlers.put(request.getConversationId(), new java.lang.ref.WeakReference<>(selected));
                    }
                    observer.onNext(chunk);
                }

                @Override
                public void onComplete() {
                    observer.onComplete();
                }

                @Override
                public void onError(Throwable error) {
                    observer.onError(error);
                }

                @Override
                public boolean isCancelled() {
                    return observer.isCancelled();
                }
            });
        }
    }

    @Override
    public void clearSession(String conversationId) {
        java.lang.ref.WeakReference<AgentHandler> interrupted = interruptedHandlers.remove(conversationId);
        AgentHandler pending = interrupted == null ? null : interrupted.get();
        if (pending != null) {
            pending.clearSession(conversationId);
        }
        activeTasks.entrySet().stream().filter(entry -> entry.getKey().endsWith("\u001f" + conversationId))
                .map(Map.Entry::getValue).forEach(token -> token.handler.clearSession(conversationId));
        if (delegate != null) {
            delegate.clearSession(conversationId);
        }
    }

    @Override
    public void stop() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        try {
            tenantPool.close();
        } finally {
            activeTasks.clear();
            interruptedHandlers.clear();
            if (delegate != null) {
                delegate.stop();
            }
        }
    }

    /** Return non-sensitive lifecycle metrics for health/diagnostic adapters. */
    public Map<String, Object> diagnostics() {
        return tenantPool.diagnostics();
    }

    /** Return the explicitly owned tenant pool for control-plane composition. */
    public TenantAgentPool tenantPool() {
        return tenantPool;
    }

    /** Return the authoritative manager so control-plane revisions can drain this pool. */
    public AgentManager agentManager() {
        return tenantPool.manager();
    }

    private AgentHandler activeHandler(ServeRequest request) {
        if (delegate != null) {
            return delegate;
        }
        TaskToken token = activeTasks.get(taskKey(request));
        if (token == null) {
            throw new AgentPoolException("AGENT_TASK_MISSING", "Agent task was not prepared for this request");
        }
        return token.handler;
    }

    private AgentHandler handler(AgentLease lease) {
        if (delegate != null) {
            return delegate;
        }
        if (lease.runtime() instanceof HandlerAgentRuntime runtime) {
            return runtime.handler();
        }
        throw new AgentPoolException("AGENT_RUNTIME_INVALID", "Pool runtime does not expose an AgentHandler");
    }

    private static String taskKey(ServeRequest request) {
        Map<String, Object> metadata = request.getMetadata();
        Object tenant = request.getTenantId();
        if (tenant == null || String.valueOf(tenant).isBlank()) {
            tenant = metadata == null ? null : metadata.get("tenant_id");
        }
        if (tenant == null || String.valueOf(tenant).isBlank()) {
            tenant = request.getUserId();
        }
        return (tenant == null || String.valueOf(tenant).isBlank() ? "default" : String.valueOf(tenant).strip())
                + "\u001f" + request.getConversationId();
    }

    private static String taskKey(AgentLease lease) {
        return lease.poolKey().tenantId() + "\u001f" + lease.sessionId();
    }

    private record TaskToken(UUID handlerId, AgentLease lease, AgentHandler handler, Optional<Object> delegateToken,
            AtomicBoolean completed) {
    }

    /** Request-scoped bridge to agent-core-java's public CWD context. */
    private static final class WorkspaceBinding implements AutoCloseable {
        private final CwdState previous;
        private final String previousTenantRoot;
        private final boolean active;

        private WorkspaceBinding(CwdState previous, String previousTenantRoot, boolean active) {
            this.previous = previous;
            this.previousTenantRoot = previousTenantRoot;
            this.active = active;
        }

        private static WorkspaceBinding from(ServeRequest request) {
            Path workspace = workspace(request);
            if (workspace == null) {
                return new WorkspaceBinding(null, null, false);
            }
            CwdState previous = CwdContext.snapshot();
            String previousTenantRoot = CwdContext.getTenantRoot();
            String root = workspace.toString();
            CwdContext.initCwd(root, root, root, null);
            CwdContext.setTenantRoot(root);
            return new WorkspaceBinding(previous, previousTenantRoot, true);
        }

        private static Path workspace(ServeRequest request) {
            if (request == null) {
                return null;
            }
            Map<String, Object> metadata = request.getMetadata();
            Object value = metadata == null ? null : metadata.get("project_dir");
            if (value == null || String.valueOf(value).isBlank()) {
                value = metadata == null ? null : metadata.get("workspace_dir");
            }
            if (value == null || String.valueOf(value).isBlank()) {
                return null;
            }
            try {
                Path candidate = Path.of(String.valueOf(value).strip());
                if (!candidate.isAbsolute() || Files.isSymbolicLink(candidate)
                        || !Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalArgumentException("project workspace must be an existing normal directory");
                }
                return candidate.toRealPath();
            } catch (IOException | SecurityException error) {
                throw new IllegalArgumentException("project workspace cannot be resolved", error);
            }
        }

        @Override
        public void close() {
            if (!active) {
                return;
            }
            CwdContext.reset();
            String previousCwd = previous == null ? null : previous.getCwd();
            String previousOriginalCwd = previous == null ? null : previous.getOriginalCwd();
            String restoreCwd = previousCwd == null ? previousOriginalCwd : previousCwd;
            if (restoreCwd != null) {
                CwdContext.initCwd(restoreCwd, previous.getProjectRoot(), previous.getWorkspace(),
                        previous.getTeamWorkspace());
                if (previousOriginalCwd != null) {
                    CwdContext.setOriginalCwd(previousOriginalCwd);
                }
            }
            if (previousTenantRoot != null) {
                CwdContext.setTenantRoot(previousTenantRoot);
            }
        }
    }

    private static final class SharedRuntime implements AgentRuntime {
        private final AtomicBoolean processReady;
        private final AtomicBoolean closed = new AtomicBoolean();

        private SharedRuntime(AtomicBoolean processReady) {
            this.processReady = processReady;
        }

        @Override
        public CompletableFuture<Void> start() {
            if (!processReady.get()) {
                return CompletableFuture.failedFuture(
                        new AgentPoolException("AGENT_NOT_READY", "Agent handler has not started"));
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public boolean isReady() {
            return processReady.get() && !closed.get();
        }

        @Override
        public CompletableFuture<Void> cancel(String sessionId, String ownerId) {
            // ServeOrchestrator owns the execution handle and performs targeted cancellation.
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> close() {
            closed.set(true);
            return CompletableFuture.completedFuture(null);
        }
    }
}
