/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session.kvcache;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Lightweight, process-local product Session facts for KVC lifecycle.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/session/kv_cache/kv_cache_task_guard.py}.
 * This class deliberately owns no provider/model objects and writes no files.
 * It only turns authoritative product events into deduplicated logical
 * actions; Session delegates execution and ordering to the shared KVC
 * runtime.</p>
 *
 * @since 0.2.5
 */
public class SessionKvCacheTaskGuard {
    private final Map<String, SessionKvcFacts> facts = new LinkedHashMap<>();

    /**
     * One deduplicated action request for a product session.
     *
     * @param action {@code prefetch} or {@code offload}
     * @param sessionId product session id
     * @param isTeam whether the session is a Team session
     * @since 0.2.5
     */
    public record KvcGuardActionRequest(String action, String sessionId, boolean isTeam) {
    }

    /** Mutable per-session facts. */
    static final class SessionKvcFacts {
        final String sessionId;
        boolean isTeam;
        final Set<String> foregroundViewIds = new HashSet<>();
        int runningTasks;
        boolean hasCompletedInference;
        boolean hasHistory;
        String lastPrepareIntentId;
        boolean deleted;

        SessionKvcFacts(String sessionId) {
            this.sessionId = sessionId;
        }
    }

    /**
     * Discard all facts for one session (mirrors {@code forget}).
     *
     * @param sessionId product session id
     */
    public void forget(String sessionId) {
        facts.remove(normalize(sessionId));
    }

    /**
     * Return the current facts snapshot for one session.
     *
     * @param sessionId product session id
     * @return facts, or {@code null} when unknown
     */
    public SessionKvcFacts snapshot(String sessionId) {
        return facts.get(normalize(sessionId));
    }

    /**
     * Record a foreground change and decide an offload when the session loses
     * its last foreground view (mirrors {@code set_foreground}).
     *
     * @return the offload request, or {@code null} when no action is needed
     */
    public synchronized KvcGuardActionRequest setForeground(
            String sessionId, String viewId, boolean visible, boolean isTeam, boolean hasHistory) {
        SessionKvcFacts sessionFacts = ensure(sessionId, isTeam, hasHistory);
        if (sessionFacts == null || sessionFacts.deleted) {
            return null;
        }
        String normalizedViewId = normalizeOr(viewId, "default-view");
        if (visible) {
            sessionFacts.foregroundViewIds.add(normalizedViewId);
            // Merely looking at a Session does not prefetch it.
            return null;
        }
        sessionFacts.foregroundViewIds.remove(normalizedViewId);
        return maybeOffload(sessionFacts);
    }

    /**
     * Record a typing intent and decide a prefetch (mirrors {@code prepare}).
     *
     * @return the prefetch request, or {@code null} when no action is needed
     */
    public synchronized KvcGuardActionRequest prepare(
            String sessionId, String intentId, boolean isTeam, boolean hasHistory) {
        SessionKvcFacts sessionFacts = ensure(sessionId, isTeam, hasHistory);
        if (sessionFacts == null || sessionFacts.deleted) {
            return null;
        }
        String normalizedIntentId = normalize(intentId);
        if (!normalizedIntentId.isEmpty() && normalizedIntentId.equals(sessionFacts.lastPrepareIntentId)) {
            return null;
        }
        sessionFacts.lastPrepareIntentId = normalizedIntentId.isEmpty() ? null : normalizedIntentId;
        if (!sessionFacts.hasCompletedInference && !sessionFacts.hasHistory) {
            return null;
        }
        return request(sessionFacts, "prefetch");
    }

    /**
     * Record one task start with a chat.send fallback prefetch
     * (mirrors {@code task_started}).
     *
     * @return the prefetch request, or {@code null} when no action is needed
     */
    public synchronized KvcGuardActionRequest taskStarted(
            String sessionId, boolean isTeam, boolean hasHistory) {
        SessionKvcFacts sessionFacts = ensure(sessionId, isTeam, hasHistory);
        if (sessionFacts == null || sessionFacts.deleted) {
            return null;
        }
        sessionFacts.runningTasks++;
        if (sessionFacts.hasCompletedInference || sessionFacts.hasHistory) {
            return request(sessionFacts, "prefetch");
        }
        return null;
    }

    /**
     * Record one task finish and decide an offload when idle
     * (mirrors {@code task_finished}).
     *
     * @return the offload request, or {@code null} when no action is needed
     */
    public synchronized KvcGuardActionRequest taskFinished(String sessionId, boolean succeeded) {
        SessionKvcFacts sessionFacts = facts.get(normalize(sessionId));
        if (sessionFacts == null || sessionFacts.deleted) {
            return null;
        }
        sessionFacts.runningTasks = Math.max(0, sessionFacts.runningTasks - 1);
        if (succeeded) {
            sessionFacts.hasCompletedInference = true;
        }
        return maybeOffload(sessionFacts);
    }

    /**
     * Install the delete tombstone (mirrors {@code delete}).
     *
     * @param sessionId product session id
     * @param isTeam whether the session is a Team session
     */
    public synchronized void delete(String sessionId, boolean isTeam) {
        SessionKvcFacts sessionFacts = ensure(sessionId, isTeam, false);
        if (sessionFacts == null || sessionFacts.deleted) {
            return;
        }
        sessionFacts.deleted = true;
        sessionFacts.foregroundViewIds.clear();
    }

    /**
     * Undo the tombstone after a failed delete (mirrors
     * {@code restore_after_failed_delete}).
     *
     * @param sessionId product session id
     */
    public synchronized void restoreAfterFailedDelete(String sessionId) {
        SessionKvcFacts sessionFacts = facts.get(normalize(sessionId));
        if (sessionFacts == null) {
            return;
        }
        sessionFacts.deleted = false;
    }

    private SessionKvcFacts ensure(String sessionId, boolean isTeam, boolean hasHistory) {
        String normalizedSessionId = normalize(sessionId);
        if (normalizedSessionId.isEmpty() || "new".equals(normalizedSessionId)) {
            return null;
        }
        SessionKvcFacts sessionFacts = facts.get(normalizedSessionId);
        if (sessionFacts == null) {
            sessionFacts = new SessionKvcFacts(normalizedSessionId);
            facts.put(normalizedSessionId, sessionFacts);
        }
        sessionFacts.isTeam = isTeam;
        sessionFacts.hasHistory = sessionFacts.hasHistory || hasHistory;
        return sessionFacts;
    }

    private KvcGuardActionRequest maybeOffload(SessionKvcFacts sessionFacts) {
        if (sessionFacts.deleted || sessionFacts.runningTasks > 0 || !sessionFacts.foregroundViewIds.isEmpty()) {
            return null;
        }
        if (!sessionFacts.hasCompletedInference) {
            return null;
        }
        return request(sessionFacts, "offload");
    }

    private static KvcGuardActionRequest request(SessionKvcFacts sessionFacts, String action) {
        return new KvcGuardActionRequest(action, sessionFacts.sessionId, sessionFacts.isTeam);
    }

    private static String normalizeOr(String value, String fallback) {
        String normalized = normalize(value);
        return normalized.isEmpty() ? fallback : normalized;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.strip();
    }
}
