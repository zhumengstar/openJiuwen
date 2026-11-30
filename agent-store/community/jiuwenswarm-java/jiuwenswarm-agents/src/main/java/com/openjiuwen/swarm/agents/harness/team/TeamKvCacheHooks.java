/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Best-effort KVC hooks for Team product lifecycle owners.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/team/kv_cache_hooks.py}.
 *
 * <p>The affinity gate reads the server KVC application owner state and the
 * dispatch channel goes through the process KVC lifecycle bridge (prefetch /
 * offload on the product team session root). All methods stay best-effort:
 * failures log a warning and return safe defaults that preserve the owning
 * Team lifecycle.</p>
 */
public final class TeamKvCacheHooks {

    private static final Logger LOGGER = LoggerFactory.getLogger(TeamKvCacheHooks.class);

    /** Server-side dispatch channel, injected by the server composition root. */
    @FunctionalInterface
    public interface KvcSignalDispatcher {
        /**
         * Dispatch one KVC signal for a team session root.
         *
         * @param action signal kind
         * @param sessionId product team session id
         * @return whether a dispatch was scheduled
         */
        boolean dispatch(TeamKvcSignal action, String sessionId);
    }

    private static volatile KvcSignalDispatcher dispatcher;

    /** Server-side dispatch channel for member-scoped KVC signals. */
    @FunctionalInterface
    public interface MemberKvcSignalDispatcher {
        /**
         * Dispatch one member-scoped KVC signal.
         *
         * @param action signal kind
         * @param sessionId product team session id
         * @param teamName team name
         * @param memberId member id
         * @return completion of the best-effort action
         */
        CompletableFuture<Boolean> dispatch(
                MemberKvcSignal action, String sessionId, String teamName, String memberId);
    }

    private static volatile MemberKvcSignalDispatcher memberDispatcher;

    /**
     * Team KVC signal type.
     */
    public enum TeamKvcSignal {
        OFFLOAD,
        PREFETCH
    }

    /**
     * Member-scoped KVC signal type.
     */
    public enum MemberKvcSignal {
        PREFETCH,
        OFFLOAD,
        EVICT
    }

    /**
     * Functional interface for resolving a team name from a session id.
     */
    @FunctionalInterface
    public interface TeamNameResolver extends Function<String, String> {
    }

    /**
     * Functional interface for the stop-runtime callback.
     */
    @FunctionalInterface
    public interface StopRuntime {
        boolean stop(String sessionId, String reason, boolean stopRunner);
    }

    private TeamKvCacheHooks() {
    }

    /**
     * Install the server-side dispatch channel (composition-root wiring).
     *
     * @param signalDispatcher dispatch channel, {@code null} disables
     * @since 0.2.5
     */
    public static void setDispatcher(KvcSignalDispatcher signalDispatcher) {
        dispatcher = signalDispatcher;
    }

    /**
     * Install the server-side member-scoped dispatch channel
     * (composition-root wiring).
     *
     * @param signalDispatcher dispatch channel, {@code null} disables
     * @since 0.2.5
     */
    public static void setMemberDispatcher(MemberKvcSignalDispatcher signalDispatcher) {
        memberDispatcher = signalDispatcher;
    }

    /**
     * Fail closed without affecting the owning Team lifecycle.
     *
     * <p>The gate reads the server-installed supplier: enabled only while the
     * KVC application owner is live and in the ENABLED publication state.</p>
     *
     * @return whether Team KVC signals may be dispatched
     */
    public static boolean isEnabled() {
        try {
            return TeamKvCacheGate.isEnabled();
        } catch (RuntimeException exception) {
            LOGGER.debug("[TeamKVCacheHooks] affinity gate unavailable; disabled");
            return false;
        }
    }

    /**
     * Preserve bindings only when terminal KVC eviction needs them.
     *
     * <p>Disabled affinity uses the original stop call unchanged. Enabled affinity
     * leaves the Runner entry alive for agent-core's delete hook to snapshot and
     * then stop.
     *
     * @param stopRuntime the stop-runtime callback
     * @param sessionId   the session id
     * @param reason      the stop reason
     * @return the result of the stop call
     */
    public static boolean stopRuntimeBeforeTerminalDelete(
            StopRuntime stopRuntime, String sessionId, String reason) {
        if (isEnabled()) {
            return stopRuntime.stop(sessionId, reason, false);
        }
        return stopRuntime.stop(sessionId, reason, true);
    }

    /**
     * Resolve a Team binding only after the affinity gate succeeds.
     *
     * @param action           the KVC signal to dispatch
     * @param sessionId       the session id
     * @param reason          the dispatch reason
     * @param resolveTeamName the team-name resolver
     * @return {@code false} when disabled or lookup failed
     */
    public static boolean dispatchForSession(
            TeamKvcSignal action, String sessionId, String reason, TeamNameResolver resolveTeamName) {
        if (!isEnabled()) {
            return false;
        }
        String teamName;
        try {
            teamName = resolveTeamName.apply(sessionId);
        } catch (RuntimeException exc) {
            LOGGER.warn("[TeamKVCacheHooks] binding lookup failed; preserving lifecycle: "
                    + "action={} session_id={} error={}", action, sessionId, exc.getMessage());
            return false;
        }
        return dispatchSignal(action, sessionId, teamName, reason, true);
    }

    /**
     * Dispatch a Team signal using only an already known binding.
     *
     * @param action      the KVC signal to dispatch
     * @param sessionId   the session id
     * @param teamName    the team name (may be null)
     * @param reason      the dispatch reason
     * @param gateChecked whether the affinity gate was already checked
     * @return {@code false} when disabled, no team name, or dispatch failed
     */
    public static boolean dispatchSignal(
            TeamKvcSignal action, String sessionId, String teamName, String reason, boolean gateChecked) {
        if ((!gateChecked && !isEnabled()) || teamName == null || teamName.isBlank()) {
            return false;
        }
        KvcSignalDispatcher channel = dispatcher;
        if (channel == null) {
            LOGGER.warn("[TeamKVCacheHooks] dispatch channel not installed; "
                    + "action={} session_id={} team_name={}", action, sessionId, teamName);
            return false;
        }
        try {
            return channel.dispatch(action, sessionId);
        } catch (RuntimeException exc) {
            LOGGER.warn("[TeamKVCacheHooks] dispatch failed; preserving lifecycle: "
                    + "action={} session_id={} error={}", action, sessionId, exc.getMessage());
            return false;
        }
    }

    /**
     * Dispatch a best-effort member-scoped KVC signal (prefetch / offload /
     * evict) for one team member.
     *
     * <p>The affinity gate is checked first; when the feature is off or the
     * channel is not installed, the call resolves {@code false} without any
     * remote I/O. Failures inside the channel are logged and converted to
     * {@code false} so a KVC problem never breaks a member turn.</p>
     *
     * @param action    member signal kind
     * @param sessionId product team session id
     * @param teamName  team name
     * @param memberId  member id
     * @return completion of the best-effort action; {@code false} when skipped
     * @since 0.2.5
     */
    public static CompletableFuture<Boolean> dispatchMemberSignal(
            MemberKvcSignal action, String sessionId, String teamName, String memberId) {
        if (!isEnabled() || action == null
                || isBlank(sessionId) || isBlank(teamName) || isBlank(memberId)) {
            return CompletableFuture.completedFuture(false);
        }
        MemberKvcSignalDispatcher channel = memberDispatcher;
        if (channel == null) {
            LOGGER.warn("[TeamKVCacheHooks] member dispatch channel not installed; "
                    + "action={} session_id={} member_id={}", action, sessionId, memberId);
            return CompletableFuture.completedFuture(false);
        }
        try {
            return channel.dispatch(action, sessionId.strip(), teamName.strip(), memberId.strip());
        } catch (RuntimeException exc) {
            LOGGER.warn("[TeamKVCacheHooks] member dispatch failed; preserving lifecycle: "
                    + "action={} session_id={} member_id={} error={}",
                    action, sessionId, memberId, exc.getMessage());
            return CompletableFuture.completedFuture(false);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
