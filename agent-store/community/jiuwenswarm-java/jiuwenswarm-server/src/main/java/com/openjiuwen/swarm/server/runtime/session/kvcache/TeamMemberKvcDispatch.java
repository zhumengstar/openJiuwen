/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session.kvcache;

import com.openjiuwen.core.kvcache.KVCacheIdentity;
import com.openjiuwen.core.kvcache.KVCacheMetadata;
import com.openjiuwen.core.kvcache.KVCacheRuntime;
import com.openjiuwen.swarm.agents.harness.team.TeamKvCacheHooks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/**
 * Member-scoped Ascend KV cache actions for Team members.
 *
 * <p>Implements the product-side member affinity policy: before a member is
 * (re-)spawned its cache is prefetched, after a successful turn it is
 * offloaded, and after a failed or cancelled turn it is evicted. Every action
 * is best-effort and fail-open: the affinity gate must be live, and a member
 * identity without a registered binding resolves to a no-op with no remote
 * I/O.</p>
 *
 * @since 0.2.5
 */
public final class TeamMemberKvcDispatch {

    private static final Logger LOGGER = LoggerFactory.getLogger(TeamMemberKvcDispatch.class);

    private static volatile Supplier<KVCacheRuntime> runtimeSupplier = KvCacheApplicationRuntime::getKvCacheRuntime;

    private TeamMemberKvcDispatch() {
    }

    /**
     * Replace the shared runtime supplier (tests inject here).
     *
     * @param supplier runtime supplier, {@code null} restores the default
     * @since 0.2.5
     */
    public static void setRuntimeSupplier(Supplier<KVCacheRuntime> supplier) {
        runtimeSupplier = supplier == null ? KvCacheApplicationRuntime::getKvCacheRuntime : supplier;
    }

    /**
     * Dispatch one member-scoped KVC signal against the shared runtime.
     *
     * @param action    member signal kind
     * @param sessionId product team session id
     * @param teamName  team name
     * @param memberId  member id
     * @return completion of the best-effort action; {@code false} when skipped
     * @since 0.2.5
     */
    public static CompletableFuture<Boolean> dispatch(
            TeamKvCacheHooks.MemberKvcSignal action, String sessionId, String teamName, String memberId) {
        if (action == null || !TeamKvCacheHooks.isEnabled()
                || isBlank(sessionId) || isBlank(teamName) || isBlank(memberId)) {
            return CompletableFuture.completedFuture(false);
        }
        KVCacheRuntime runtime = runtimeSupplier.get();
        if (runtime == null) {
            LOGGER.warn("[TeamKvcDispatch] shared runtime unavailable; action={} session_id={} member_id={}",
                    action, sessionId, memberId);
            return CompletableFuture.completedFuture(false);
        }
        KVCacheIdentity identity = memberIdentity(sessionId.strip(), teamName.strip(), memberId.strip());
        KvCacheTrajectorySpans.KvcActionSpan actionSpan = KvCacheTrajectorySpans.start(
                new KvCacheTrajectorySpans.KvcActionFacts(wireAction(action), sessionId.strip(),
                        identity.cacheId(), "member_lifecycle", memberId.strip(), memberId.strip(),
                        "team_member", "team"));
        CompletableFuture<Boolean> result = switch (action) {
            case PREFETCH -> runtime.prepare(identity);
            case OFFLOAD -> runtime.suspend(identity);
            case EVICT -> runtime.release(identity);
        };
        return result.whenComplete((succeeded, error) -> {
            if (error != null) {
                LOGGER.warn("[TeamKvcDispatch] member action failed; action={} session_id={} member_id={} error={}",
                        action, sessionId, memberId, unwrapMessage(error));
            }
            actionSpan.finish(error == null ? succeeded : null, error);
        });
    }

    private static String wireAction(TeamKvCacheHooks.MemberKvcSignal action) {
        return switch (action) {
            case PREFETCH -> KvCacheTrajectorySpans.ACTION_PREFETCH;
            case OFFLOAD -> KvCacheTrajectorySpans.ACTION_OFFLOAD;
            case EVICT -> KvCacheTrajectorySpans.ACTION_EVICT;
        };
    }

    private static KVCacheIdentity memberIdentity(String sessionId, String teamName, String memberId) {
        String cacheId = KVCacheMetadata.teamMemberCacheIdentity(sessionId, teamName, memberId);
        return new KVCacheIdentity(cacheId, sessionId);
    }

    private static String unwrapMessage(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
