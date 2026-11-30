/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.debug_trace;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Process-wide bridge between a run's {@link DebugStreamLogger} and the
 * subagent dispatch sites.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/debug_trace/context.py}.
 * The logger is created per-run as a local in
 * {@code JiuWenSwarmDeepAdapter} and is otherwise unreachable from
 * the dispatch code paths. Two bridges connect them:
 *
 * <ol>
 *   <li>A {@link ThreadLocal}-style binding that mirrors Python's
 *       {@code ContextVar}. Java has no native {@code asyncio.ContextVar}
 *       copy-on-fork, so the binding is best-effort across thread
 *       boundaries (callers MUST re-publish on every new thread, which
 *       the subagent-dispatch helpers do).</li>
 *   <li>A {@code session_id -> logger} registry for dispatch sites
 *       that run in a task whose context snapshot predates the
 *       per-request binding (the DeepAgent supervisor task).</li>
 * </ol>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@code ContextVar} + {@code Token} → {@link ThreadLocal} with
 *       explicit save/restore; the {@code setDebugTraceLogger} call
 *       returns a {@link Token} the caller MUST pass back to
 *       {@link #resetDebugTraceLogger(Token)}.</li>
 *   <li>The session-keyed registry uses
 *       {@link ConcurrentHashMap} (Python's
 *       {@code _LOGGERS_BY_SESSION} dict).</li>
 *   <li>All read paths never mutate the bindings; the adapter owns
 *       the binding lifetime (mirrors Python's "Only ever reads the
 *       ContextVar (never set/reset) — the adapter owns the binding
 *       lifetime" note in {@code subagent_capture.py}).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class DebugTraceContext {

    private static final ThreadLocal<DebugStreamLogger> CURRENT = new ThreadLocal<>();
    private static final ConcurrentMap<String, DebugStreamLogger> BY_SESSION = new ConcurrentHashMap<>();

    private DebugTraceContext() {
    }

    /**
     * Return the active run's logger, or {@code null} when not in a
     * debug run. Mirrors Python's {@code get_debug_trace_logger}.
     */
    public static DebugStreamLogger getDebugTraceLogger() {
        return CURRENT.get();
    }

    /**
     * Publish {@code logger} as the active run's logger. Returns a
     * {@link Token} the caller MUST pass to
     * {@link #resetDebugTraceLogger(Token)} when the run ends.
     */
    public static Token setDebugTraceLogger(DebugStreamLogger logger) {
        DebugStreamLogger previous = CURRENT.get();
        CURRENT.set(logger);
        return new Token(previous);
    }

    /**
     * Restore the previous logger binding using the token from
     * {@link #setDebugTraceLogger(DebugStreamLogger)}.
     */
    public static void resetDebugTraceLogger(Token token) {
        if (token == null) {
            CURRENT.remove();
            return;
        }
        if (token.previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(token.previous);
        }
    }

    /**
     * Register {@code logger} as the active logger for {@code sessionId}.
     * Pairs with {@link #unregisterDebugTraceLogger(String)}; the
     * adapter calls these at run start / end so dispatch sites running
     * outside the per-request context scope (the DeepAgent supervisor
     * task) can still recover the logger.
     */
    public static void registerDebugTraceLogger(String sessionId, DebugStreamLogger logger) {
        if (sessionId != null && !sessionId.isEmpty() && logger != null) {
            BY_SESSION.put(sessionId, logger);
        }
    }

    /**
     * Drop the logger registered for {@code sessionId}. No-op if no
     * logger is registered or the id is empty.
     */
    public static void unregisterDebugTraceLogger(String sessionId) {
        if (sessionId != null && !sessionId.isEmpty()) {
            BY_SESSION.remove(sessionId);
        }
    }

    /**
     * Return the logger registered for {@code sessionId}, or
     * {@code null}. Fallback for dispatch sites that run in a task
     * whose context snapshot predates the per-request binding.
     */
    public static DebugStreamLogger getDebugTraceLoggerForSession(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return null;
        }
        return BY_SESSION.get(sessionId);
    }

    /** Reset all bindings. Test-only utility. */
    public static void resetAll() {
        CURRENT.remove();
        BY_SESSION.clear();
    }

    /**
     * Opaque token returned by {@link #setDebugTraceLogger(DebugStreamLogger)}
     * so the previous binding can be restored. Mirrors Python's
     * {@code contextvars.Token}.
     */
    public static final class Token {
        private final DebugStreamLogger previous;

        Token(DebugStreamLogger previous) {
            this.previous = previous;
        }
    }
}
