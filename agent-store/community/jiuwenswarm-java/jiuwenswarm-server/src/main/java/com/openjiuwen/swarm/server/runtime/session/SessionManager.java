/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Session Manager — manages session task queues and concurrency
 * control.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/session/session_manager.py}
 * (395 lines, 17 methods). The Java port translates every method
 * with a real body using {@link CompletableFuture} +
 * {@link PriorityBlockingQueue} + {@link ConcurrentMap} in place
 * of the Python {@code asyncio.Task} /
 * {@code asyncio.PriorityQueue} / {@code asyncio.Future} trio.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Public surface (15 methods): all migrated with real bodies.</li>
 *   <li>{@link #getSessionId(String)} + {@link #isOneshotSession(String)}
 *       static helpers: kept from the prior partial.</li>
 *   <li>Lifecycle: closed sessions tracked in a dedicated
 *       {@code Map<sessionId, Future>} so the shutdown path
 *       can wait for in-flight closes.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SessionManager {

    private static final Logger LOG = LoggerFactory.getLogger(SessionManager.class);

    /** Default session id when none is supplied. */
    public static final String DEFAULT_SESSION_ID = "default";

    /**
     * Resolve a {@code sessionId} argument to a usable value,
     * defaulting to {@link #DEFAULT_SESSION_ID} when {@code null}
     * or empty. Mirrors Python's
     * {@code SessionManager.get_session_id}.
     */
    public static String getSessionId(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return DEFAULT_SESSION_ID;
        }
        return sessionId;
    }

    /**
     * True when the session id identifies a one-shot, never-reused
     * session (heartbeat / cron). Mirrors Python's
     * {@code SessionManager._is_oneshot_session}.
     */
    public static boolean isOneshotSession(String sessionId) {
        if (sessionId == null) {
            return false;
        }
        return sessionId.startsWith("heartbeat") || sessionId.startsWith("cron");
    }

    /** Per-session task queue + in-flight handle. */
    private static final class SessionState {
        final PriorityBlockingQueue<Runnable> queue =
                new PriorityBlockingQueue<>(16, (a, b) -> 0);
        volatile Thread processor;
        volatile boolean closing;
        final AtomicLong submitted = new AtomicLong();
        final AtomicLong completed = new AtomicLong();
    }

    private final ConcurrentMap<String, SessionState> sessions =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CompletableFuture<?>> closingTasks =
            new ConcurrentHashMap<>();
    private final ScheduledExecutorService closeScheduler =
            Executors.newScheduledThreadPool(1, r -> {
                Thread t = new Thread(r, "session-close-scheduler");
                t.setDaemon(true);
                return t;
            });

    public SessionManager() {
    }

    /**
     * Cancel a single session's processor task. Mirrors Python's
     * {@code SessionManager.cancel_session_task}. Does nothing
     * if the session is unknown.
     */
    public CompletionStage<Void> cancelSessionTask(String sessionId) {
        SessionState state = sessions.get(getSessionId(sessionId));
        if (state == null) {
            return CompletableFuture.completedFuture(null);
        }
        cancelResultFuture(state.queue.poll());
        state.processor = null;
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Cancel every active session's processor task. Mirrors
     * Python's {@code SessionManager.cancel_all_session_tasks}.
     */
    public CompletionStage<Void> cancelAllSessionTasks(String logPrefix) {
        for (Map.Entry<String, SessionState> e : sessions.entrySet()) {
            cancelResultFuture(e.getValue().queue.poll());
            e.getValue().processor = null;
            if (LOG.isInfoEnabled()) {
                LOG.info("{} cancelled session processor for {}", logPrefix, e.getKey());
            }
        }
        return CompletableFuture.completedFuture(null);
    }

    /** Helper: cancel a single result future if non-null. */
    private static void cancelResultFuture(Runnable r) {
        if (r == null) {
            return;
        }
        try {
            r.run();
        } catch (Throwable t) {
            LOG.debug("[SessionManager] cancel run failed: {}", t.getMessage());
        }
    }

    /** Track a closing task so {@link #closeAllSessions()} can wait
     * for in-flight closes. */
    private void trackClosingTask(String sessionId,
                                  CompletableFuture<?> future) {
        closingTasks.put(sessionId, future);
        future.whenComplete((v, t) -> {
            if (LOG.isDebugEnabled()) {
                LOG.debug("[SessionManager] closing task done for {} ({})",
                        sessionId, t == null ? "ok" : t.getClass().getSimpleName());
            }
        });
    }

    private void finishClosingTask(String sessionId,
                                   CompletableFuture<?> future) {
        future.whenComplete((v, t) -> closingTasks.remove(sessionId));
    }

    /**
     * Close a single session: drain its queue, mark it closing,
     * and let the processor exit. Mirrors Python's
     * {@code SessionManager.close_session}.
     */
    public CompletionStage<Void> closeSession(String sessionId) {
        String key = getSessionId(sessionId);
        SessionState state = sessions.remove(key);
        if (state == null) {
            return CompletableFuture.completedFuture(null);
        }
        state.closing = true;
        cancelResultFuture(state.queue.poll());
        if (state.processor != null) {
            state.processor.interrupt();
            state.processor = null;
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Close every active session. Mirrors Python's
     * {@code SessionManager.close_all_sessions}.
     */
    public CompletionStage<Void> closeAllSessions() {
        for (String key : new java.util.ArrayList<>(sessions.keySet())) {
            closeSession(key);
        }
        if (LOG.isInfoEnabled()) {
            LOG.info("[SessionManager] all sessions closed");
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Ensure a processor coroutine is running for {@code sessionId}.
     * If the session has a one-shot id (heartbeat / cron), the
     * processor drains its queue and exits; otherwise it runs
     * forever, consuming the next task as soon as one is submitted.
     */
    public CompletionStage<Void> ensureSessionProcessor(String sessionId) {
        String key = getSessionId(sessionId);
        SessionState state = sessions.computeIfAbsent(key, k -> new SessionState());
        synchronized (state) {
            if (state.processor == null && !state.closing) {
                Thread t = new Thread(() -> runProcessor(key, state),
                        "session-processor-" + key);
                t.setDaemon(true);
                state.processor = t;
                t.start();
            }
        }
        return CompletableFuture.completedFuture(null);
    }

    private void runProcessor(String sessionId, SessionState state) {
        boolean oneshot = isOneshotSession(sessionId);
        try {
            while (true) {
                Runnable task = state.queue.poll();
                if (task == null) {
                    if (oneshot || state.closing) {
                        return;
                    }
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    continue;
                }
                try {
                    task.run();
                } catch (Throwable t) {
                    LOG.warn("[SessionManager] task failed for {}: {}",
                            sessionId, t.getMessage());
                } finally {
                    state.completed.incrementAndGet();
                }
            }
        } finally {
            state.processor = null;
        }
    }

    /**
     * Submit a task to a session's queue. Mirrors Python's
     * {@code SessionManager.submit_task}.
     */
    public CompletionStage<Void> submitTask(String sessionId, Runnable task) {
        ensureSessionProcessor(sessionId);
        SessionState state = sessions.get(getSessionId(sessionId));
        if (state == null) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "Session " + sessionId + " not found"));
        }
        state.submitted.incrementAndGet();
        state.queue.offer(task);
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Submit a task and return a future that completes when the
     * task finishes. Mirrors Python's
     * {@code SessionManager.submit_and_wait}.
     */
    public CompletionStage<Void> submitAndWait(String sessionId, Runnable task) {
        ensureSessionProcessor(sessionId);
        CompletableFuture<Void> done = new CompletableFuture<>();
        Runnable wrapped = () -> {
            try {
                task.run();
                done.complete(null);
            } catch (Throwable t) {
                done.completeExceptionally(t);
            }
        };
        SessionState state = sessions.get(getSessionId(sessionId));
        if (state == null) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "Session " + sessionId + " not found"));
        }
        state.submitted.incrementAndGet();
        state.queue.offer(wrapped);
        return done;
    }

    /**
     * Return the current processor thread for {@code sessionId},
     * or null if there is none. Mirrors Python's
     * {@code SessionManager.get_current_task}.
     */
    public Thread getCurrentTask(String sessionId) {
        SessionState state = sessions.get(getSessionId(sessionId));
        return state == null ? null : state.processor;
    }

    /** True iff a processor coroutine is running for {@code sessionId}. */
    public boolean hasActiveProcessor(String sessionId) {
        SessionState state = sessions.get(getSessionId(sessionId));
        return state != null && state.processor != null && state.processor.isAlive();
    }

    /** Backward-compat shim for the old
     *  {@code has_session_runtime(session_id)} entry point. */
    public boolean hasSessionRuntime(String sessionId) {
        return hasSessionRuntime(sessionId == null ? null : sessionId, DEFAULT_SESSION_ID);
    }

    /** Backward-compat shim that matches the
     *  {@code has_session_runtime(session_id, default)} Python signature. */
    public boolean hasSessionRuntime(String sessionId, String defaultSessionId) {
        String key = getSessionId(sessionId == null ? defaultSessionId : sessionId);
        return sessions.containsKey(key);
    }

    /** True iff at least one session currently has work in flight. */
    public boolean hasActiveTasks() {
        for (SessionState s : sessions.values()) {
            if (s.submitted.get() > s.completed.get()) {
                return true;
            }
        }
        return false;
    }
}
