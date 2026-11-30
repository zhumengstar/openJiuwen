/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session.kvcache;

import com.openjiuwen.core.kvcache.KVCacheConfig;
import com.openjiuwen.core.kvcache.KVCacheRuntime;
import com.openjiuwen.core.session.AgentSessionApi;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * KVC product implementation of Session lifecycle events.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/session/kv_cache/kv_cache_session_lifecycle_participant.py}.
 * Runtime owns the business lifecycle and invokes this optional participant.
 * The participant may maintain or release derived remote cache state, but it
 * must never delete Session metadata, messages, files, or Team business
 * state.</p>
 *
 * @since 0.2.5
 */
public class KvCacheSessionLifecycleParticipant {
    private static final System.Logger LOG = System.getLogger(KvCacheSessionLifecycleParticipant.class.getName());

    private final KVCacheRuntime runtime;
    private final SessionKvCacheTaskGuard guard;
    private final ExecutorService dispatchExecutor;
    private final Set<java.util.concurrent.Future<?>> pendingTasks = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final boolean ownsExecutor;

    /**
     * Create a participant bound to the shared runtime and the process guard.
     *
     * @param runtime shared KVC runtime
     */
    public KvCacheSessionLifecycleParticipant(KVCacheRuntime runtime) {
        this(runtime, KvCacheTaskGuards.get());
        guardSnapshot();
    }

    private void guardSnapshot() {
        // Reserved for future injection hooks; keeps ctor under 5 statements.
    }

    /**
     * Create a participant with explicit dependencies (tests inject here).
     *
     * @param runtime shared KVC runtime
     * @param guard task guard
     */
    public KvCacheSessionLifecycleParticipant(KVCacheRuntime runtime, SessionKvCacheTaskGuard guard) {
        this(runtime, guard, null);
    }

    /**
     * Create a participant with explicit dependencies and executor.
     *
     * @param runtime shared KVC runtime
     * @param guard task guard
     * @param dispatchExecutor dispatch executor, {@code null} creates default
     */
    public KvCacheSessionLifecycleParticipant(KVCacheRuntime runtime, SessionKvCacheTaskGuard guard,
            ExecutorService dispatchExecutor) {
        this.runtime = runtime;
        this.guard = guard;
        this.ownsExecutor = dispatchExecutor == null;
        this.dispatchExecutor = dispatchExecutor != null
                ? dispatchExecutor
                : Executors.newCachedThreadPool(runnable -> {
                    Thread thread = new Thread(runnable, "kvc-participant");
                    thread.setDaemon(true);
                    return thread;
                });
    }

    public String name() {
        return "kv_cache";
    }

    /**
     * Install the delete tombstone before the destructive boundary.
     *
     * <p>Mirrors Python's {@code before_delete}: a late foreground/task event
     * must not schedule a new prefetch or offload for a dying session.</p>
     *
     * @param sessionId product session id
     * @param isTeam whether the session is a Team session
     */
    public void beforeDelete(String sessionId, boolean isTeam) {
        guard.delete(sessionId, isTeam);
    }

    /**
     * Perform the terminal eviction within the 5s cleanup budget.
     *
     * <p>Mirrors Python's {@code release_resources}, which goes through the
     * Agent-Core Session release semantics to preserve its ordering and await
     * contract (TERMINAL, queued evict, bounded wait, local forget).</p>
     *
     * @param sessionId product session id
     * @param isTeam whether the session is a Team session
     * @return completion of the eviction
     */
    public java.util.concurrent.CompletableFuture<Boolean> releaseResources(String sessionId, boolean isTeam) {
        AgentSessionApi session = newSession(sessionId, isTeam);
        KvCacheTrajectorySpans.KvcActionSpan actionSpan = KvCacheTrajectorySpans.start(
                new KvCacheTrajectorySpans.KvcActionFacts(KvCacheTrajectorySpans.ACTION_EVICT,
                        sessionId, sessionId, "session_delete", "main", "Assistant", "main_agent",
                        isTeam ? "team" : "work"));
        return session.releaseKvc().orTimeout(
                (long) (KVCacheConfig.KVC_TERMINAL_CLEANUP_TIMEOUT_SECONDS * 1000), TimeUnit.MILLISECONDS)
                .whenComplete((succeeded, error) -> actionSpan.finish(error == null ? succeeded : null, error));
    }

    /**
     * Restore the tombstone when deletion failed before destruction started.
     *
     * @param sessionId product session id
     * @param destructiveStarted whether destructive work already began
     */
    public void deleteFailed(String sessionId, boolean destructiveStarted) {
        if (destructiveStarted) {
            // Once business deletion has begun, restoring the tombstone could
            // allow stale activity to repopulate cache for a dying Session.
            return;
        }
        guard.restoreAfterFailedDelete(sessionId);
    }

    /**
     * Discard deduplication facts once deletion committed.
     *
     * @param sessionId product session id
     */
    public void deleteCommitted(String sessionId) {
        guard.forget(sessionId);
    }

    /**
     * Handle a typing/prepare intent (mirrors {@code session_preparing}).
     *
     * @param sessionId product session id
     * @param intentId typing intent id used for dedup
     * @param isTeam whether the session is a Team session
     * @param hasHistory whether the session has history
     * @return {@code "scheduled"} when a prefetch was dispatched,
     *         {@code "not_needed"} otherwise
     */
    public String sessionPreparing(String sessionId, String intentId, boolean isTeam, boolean hasHistory) {
        SessionKvCacheTaskGuard.KvcGuardActionRequest action = guard.setForeground(
                sessionId, "default-view", true, isTeam, hasHistory);
        action = guard.prepare(sessionId, intentId, isTeam, hasHistory);
        return schedule(action, "session_prepare") ? "scheduled" : "not_needed";
    }

    /**
     * Handle a foreground change (mirrors {@code foreground_changed}).
     *
     * @param sessionId product session id
     * @param viewId foreground view id
     * @param visible visibility
     * @param isTeam whether the session is a Team session
     * @param hasHistory whether the session has history
     */
    public void foregroundChanged(String sessionId, String viewId, boolean visible, boolean isTeam,
            boolean hasHistory) {
        SessionKvCacheTaskGuard.KvcGuardActionRequest action =
                guard.setForeground(sessionId, viewId, visible, isTeam, hasHistory);
        schedule(action, "foreground");
    }

    /**
     * Handle execution start (mirrors {@code execution_started}).
     *
     * @param sessionId product session id
     * @param isTeam whether the session is a Team session
     * @param hasHistory whether the session has history
     */
    public void executionStarted(String sessionId, boolean isTeam, boolean hasHistory) {
        SessionKvCacheTaskGuard.KvcGuardActionRequest action =
                guard.taskStarted(sessionId, isTeam, hasHistory);
        schedule(action, "task_started");
    }

    /**
     * Handle execution finish (mirrors {@code execution_finished}).
     *
     * @param sessionId product session id
     * @param succeeded whether the turn succeeded
     */
    public void executionFinished(String sessionId, boolean succeeded) {
        SessionKvCacheTaskGuard.KvcGuardActionRequest action = guard.taskFinished(sessionId, succeeded);
        schedule(action, "task_finished");
    }

    /**
     * Handle session inactivity (mirrors {@code session_inactive}).
     *
     * @param sessionId product session id
     * @param isTeam whether the session is a Team session
     */
    public void sessionInactive(String sessionId, boolean isTeam) {
        SessionKvCacheTaskGuard.KvcGuardActionRequest action =
                guard.setForeground(sessionId, "default-view", false, isTeam, true);
        schedule(action, "session_inactive");
    }

    private boolean schedule(SessionKvCacheTaskGuard.KvcGuardActionRequest action, String trigger) {
        if (action == null || closed.get()) {
            return false;
        }
        // Activity hints are latency optimizations. Dispatch them
        // independently so chat/execution never waits for remote
        // prefetch or offload I/O.
        try {
            java.util.concurrent.Future<?> task = dispatchExecutor.submit(() -> dispatch(action, trigger));
            pendingTasks.add(task);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException exception) {
            LOG.log(System.Logger.Level.WARNING, "KVC activity action rejected: {0}", action);
            return false;
        }
    }

    private void dispatch(SessionKvCacheTaskGuard.KvcGuardActionRequest action, String trigger) {
        try {
            LOG.log(System.Logger.Level.INFO, "KVC {0} dispatched: session_id={1}",
                    action.action(), action.sessionId());
            KvCacheTrajectorySpans.KvcActionSpan actionSpan =
                    KvCacheTrajectorySpans.start(lifecycleFacts(action, trigger));
            AgentSessionApi session = newSession(action.sessionId(), action.isTeam());
            java.util.concurrent.CompletableFuture<Boolean> operation;
            try {
                operation = "offload".equals(action.action())
                        ? session.suspendKvc() : session.prepareKvc();
            } catch (RuntimeException exception) {
                actionSpan.finish(null, exception);
                throw exception;
            }
            joinAndFinish(actionSpan, operation);
        } catch (RuntimeException exception) {
            LOG.log(System.Logger.Level.WARNING, "KVC activity action failed: {0} error={1}",
                    action, exception.toString());
        } finally {
            pendingTasks.removeIf(future -> future.isDone());
        }
    }

    private void joinAndFinish(KvCacheTrajectorySpans.KvcActionSpan actionSpan,
            java.util.concurrent.CompletableFuture<Boolean> operation) {
        boolean succeeded;
        try {
            succeeded = Boolean.TRUE.equals(operation.join());
        } catch (java.util.concurrent.CompletionException
                | java.util.concurrent.CancellationException exception) {
            Throwable cause = exception.getCause() == null ? exception : exception.getCause();
            actionSpan.finish(null, cause);
            throw exception;
        }
        actionSpan.finish(succeeded, null);
    }

    private KvCacheTrajectorySpans.KvcActionFacts lifecycleFacts(
            SessionKvCacheTaskGuard.KvcGuardActionRequest action, String trigger) {
        return new KvCacheTrajectorySpans.KvcActionFacts(action.action(), action.sessionId(),
                action.sessionId(), trigger, "main", "Assistant", "main_agent",
                action.isTeam() ? "team" : "work");
    }

    private AgentSessionApi newSession(String sessionId, boolean isTeam) {
        // Mirrors the Python lazy Session construction: the light-weight
        // session only carries the runtime reference, never business state.
        // Team roots use the team session (self-pointing lineage identity).
        if (isTeam) {
            return com.openjiuwen.core.session.AgentTeamSession.createAgentTeamSession(
                    sessionId, Map.of(), "agent_team", runtime);
        }
        return new com.openjiuwen.core.session.AgentSession(
                sessionId, Map.of(), null, null, true, Map.of(), runtime);
    }

    /**
     * Cancel pending hint tasks without touching the shared runtime.
     *
     * <p>Mirrors Python's {@code close}: cancelling these tasks is
     * local-only; it cannot send root eviction.</p>
     */
    public void close() {
        closed.set(true);
        List<java.util.concurrent.Future<?>> tasks = List.copyOf(pendingTasks);
        for (java.util.concurrent.Future<?> task : tasks) {
            task.cancel(true);
        }
        pendingTasks.clear();
        if (ownsExecutor) {
            dispatchExecutor.shutdown();
            try {
                if (!dispatchExecutor.awaitTermination(
                        (long) KVCacheConfig.KVC_TERMINAL_CLEANUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    dispatchExecutor.shutdownNow();
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                dispatchExecutor.shutdownNow();
            }
        }
    }

    /**
     * Guard accessor used by lifecycle dispatchers.
     *
     * @return the process task guard
     */
    public SessionKvCacheTaskGuard guard() {
        return guard;
    }

    /**
     * Diagnostic helper for tests.
     *
     * @param consumer receives the pending task count
     */
    public void inspectPending(Consumer<Integer> consumer) {
        consumer.accept(pendingTasks.size());
    }
}
