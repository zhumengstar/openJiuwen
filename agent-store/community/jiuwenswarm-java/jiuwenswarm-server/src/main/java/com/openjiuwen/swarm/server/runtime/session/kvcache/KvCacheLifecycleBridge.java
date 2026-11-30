/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session.kvcache;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Bridge from product session lifecycle facts to the published KVC
 * participant, plus the per-owner snapshot registry.
 *
 * <p>This is the Java translation of the wiring Python gets from
 * {@code RuntimeParticipantRegistry}: one owner publishes a participant
 * snapshot per registry, and the session-lifecycle dispatcher reads that
 * snapshot for every event. Publication is an atomic snapshot replace so no
 * event ever lands in an empty slot mid-transition.</p>
 *
 * @since 0.2.5
 */
public final class KvCacheLifecycleBridge {

    /** One published participant snapshot. */
    public record Snapshot(List<KvCacheSessionLifecycleParticipant> activity,
            List<KvCacheSessionLifecycleParticipant> delete) {
        /** Empty snapshot. */
        public static Snapshot empty() {
            return new Snapshot(List.of(), List.of());
        }
    }

    private final AtomicReference<Snapshot> snapshot = new AtomicReference<>(Snapshot.empty());
    private final KvCacheApplicationOwner owner;

    /**
     * Create a bridge attached to the application owner.
     *
     * @param owner application owner
     */
    public KvCacheLifecycleBridge(KvCacheApplicationOwner owner) {
        this.owner = owner;
        owner.attachRuntime(new KvCacheApplicationOwner.KvCacheParticipantRegistry() {
            @Override
            public void replaceParticipants(List<KvCacheSessionLifecycleParticipant> activity,
                    List<KvCacheSessionLifecycleParticipant> delete) {
                snapshot.set(new Snapshot(List.copyOf(activity), List.copyOf(delete)));
            }
        });
    }

    /**
     * Current published snapshot.
     *
     * @return snapshot, never {@code null}
     */
    public Snapshot snapshot() {
        return snapshot.get();
    }

    /**
     * Re-apply the configuration switch on a live config change (mirrors
     * Python's config-change {@code set_enabled} transition): activity
     * publication follows the config while delete cleanup is retained.
     *
     * <p>Fail-open: an owner that is suspended or tearing down keeps its
     * current state, because stopping the server must never resurrect KVC
     * management.</p>
     */
    public void refreshFromConfig() {
        KvCacheApplicationOwner.State current = owner.state();
        if (current == KvCacheApplicationOwner.State.SUSPENDED
                || current == KvCacheApplicationOwner.State.CLOSING
                || current == KvCacheApplicationOwner.State.CLOSED) {
            return;
        }
        owner.activateFromConfig();
    }

    /**
     * Publish a typing/prepare intent.
     *
     * @return {@code "scheduled"} / {@code "not_needed"} / {@code "disabled"}
     */
    public String sessionPreparing(String sessionId, String intentId, boolean isTeam, boolean hasHistory) {
        List<KvCacheSessionLifecycleParticipant> activity = snapshot.get().activity();
        if (activity.isEmpty()) {
            return "disabled";
        }
        boolean scheduled = false;
        for (KvCacheSessionLifecycleParticipant participant : activity) {
            scheduled |= "scheduled".equals(
                    participant.sessionPreparing(sessionId, intentId, isTeam, hasHistory));
        }
        return scheduled ? "scheduled" : "not_needed";
    }

    /**
     * Publish a foreground visibility change.
     */
    public void foregroundChanged(String sessionId, String viewId, boolean visible, boolean isTeam,
            boolean hasHistory) {
        forEachActivity(participant -> participant.foregroundChanged(
                sessionId, viewId, visible, isTeam, hasHistory));
    }

    /**
     * Publish an execution start.
     */
    public void executionStarted(String sessionId, boolean isTeam, boolean hasHistory) {
        forEachActivity(participant -> participant.executionStarted(sessionId, isTeam, hasHistory));
    }

    /**
     * Publish an execution finish.
     */
    public void executionFinished(String sessionId, boolean succeeded) {
        forEachActivity(participant -> participant.executionFinished(sessionId, succeeded));
    }

    /**
     * Publish session inactivity.
     */
    public void sessionInactive(String sessionId, boolean isTeam) {
        forEachActivity(participant -> participant.sessionInactive(sessionId, isTeam));
    }

    /**
     * Run the delete protocol: tombstone, bounded terminal evict, then
     * rollback or fact cleanup.
     *
     * @return completion of the release step
     */
    public java.util.concurrent.CompletableFuture<Boolean> sessionDeleting(String sessionId, boolean isTeam) {
        List<KvCacheSessionLifecycleParticipant> delete = snapshot.get().delete();
        for (KvCacheSessionLifecycleParticipant participant : delete) {
            participant.beforeDelete(sessionId, isTeam);
        }
        if (delete.isEmpty()) {
            return java.util.concurrent.CompletableFuture.completedFuture(false);
        }
        return delete.get(0).releaseResources(sessionId, isTeam);
    }

    /**
     * Rollback tombstones after a failed delete.
     */
    public void deleteFailed(String sessionId, boolean destructiveStarted) {
        for (KvCacheSessionLifecycleParticipant participant : snapshot.get().delete()) {
            participant.deleteFailed(sessionId, destructiveStarted);
        }
    }

    /**
     * Drop facts after a committed delete.
     */
    public void deleteCommitted(String sessionId) {
        for (KvCacheSessionLifecycleParticipant participant : snapshot.get().delete()) {
            participant.deleteCommitted(sessionId);
        }
    }

    private void forEachActivity(Consumer<KvCacheSessionLifecycleParticipant> action) {
        for (KvCacheSessionLifecycleParticipant participant : snapshot.get().activity()) {
            try {
                action.accept(participant);
            } catch (RuntimeException exception) {
                // Best-effort: lifecycle events never break the chat path.
            }
        }
    }
}
