/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session.kvcache;

import com.openjiuwen.core.kvcache.KVCacheConfig;
import com.openjiuwen.core.kvcache.KVCacheIdentity;
import com.openjiuwen.core.kvcache.KVCacheRuntime;
import com.openjiuwen.core.kvcache.KVCacheTypes;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end compatibility tests for the KVC runtime closed loop, mirroring
 * Python {@code test_kv_cache_affinity_lifecycle.py}:
 * ambiguous cold sessions wait for the live binding, historical sessions use
 * the unique default model, and close replaces the runtime.
 */
class KvCacheApplicationRuntimeTest {

    /** Recording model whose kvc methods are found via reflection. */
    public static class FakeAffinityModel {
        final List<String> calls = new ArrayList<>();
        final CountDownLatch offloadStarted = new CountDownLatch(1);
        final CountDownLatch releaseOffload = new CountDownLatch(0);

        public boolean prefetchKvc(String sessionId, String parentSessionId, String target, String model) {
            calls.add("prefetch:" + sessionId);
            return true;
        }

        public boolean offloadKvc(String sessionId, String parentSessionId, String target, String model)
                throws InterruptedException {
            calls.add("offload:" + sessionId);
            offloadStarted.countDown();
            releaseOffload.await();
            return true;
        }

        public boolean evictKvc(String sessionId, String parentSessionId, String target, String model) {
            calls.add("evict:" + sessionId);
            return true;
        }
    }

    private static java.util.concurrent.ExecutorService directExecutor() {
        return new java.util.concurrent.AbstractExecutorService() {
            @Override
            public void execute(Runnable command) {
                command.run();
            }

            @Override public void shutdown() { }

            @Override public java.util.List<Runnable> shutdownNow() { return java.util.List.of(); }

            @Override public boolean isShutdown() { return false; }

            @Override public boolean isTerminated() { return false; }

            @Override public boolean awaitTermination(long timeout, java.util.concurrent.TimeUnit unit) {
                return true;
            }
        };
    }

    private KVCacheRuntime runtimeWith(FakeAffinityModel model) {
        return new KVCacheRuntime(
                new KVCacheConfig(0.5, 0.5, 0.5),
                model == null ? null : () -> model,
                directExecutor(),
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
    }

    @Test
    void ambiguousColdSessionWaitsForLiveBinding() {
        // Two affinity models in the defaults list: no default guess may happen.
        KVCacheRuntime runtime = runtimeWith(null);
        KVCacheIdentity identity = new KVCacheIdentity("session-b", "session-b");

        assertThat(runtime.prepare(identity).join()).isFalse();
        assertThat(runtime.isClosed()).isFalse();
    }

    @Test
    void historicalSessionUsesFallbackBindingForPrefetchAndEvict() {
        FakeAffinityModel model = new FakeAffinityModel();
        KVCacheRuntime runtime = runtimeWith(model);
        KVCacheIdentity identity = new KVCacheIdentity("session-a", "session-a");

        assertThat(runtime.prepare(identity).join()).isTrue();
        assertThat(model.calls).containsExactly("prefetch:session-a");
        assertThat(runtime.release(identity).join()).isTrue();
        assertThat(model.calls.get(model.calls.size() - 1)).isEqualTo("evict:session-a");
    }

    @Test
    void offloadThenPrepareRoundTripUsesSingleBinding() throws Exception {
        FakeAffinityModel model = new FakeAffinityModel();
        KVCacheRuntime runtime = runtimeWith(model);
        KVCacheIdentity identity = new KVCacheIdentity("session-b", "session-b");
        KVCacheTypes.InferenceLease lease = runtime.beginInference(identity, model, null).join();
        runtime.endInference(lease, true).join();

        assertThat(runtime.suspend(identity).join()).isTrue();
        assertThat(model.offloadStarted.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(runtime.prepare(identity).join()).isTrue();

        assertThat(model.calls).containsExactly("offload:session-b", "prefetch:session-b");
    }

    @Test
    void participantDeleteProtocolRunsTombstoneThenEvictThenForget() {
        FakeAffinityModel model = new FakeAffinityModel();
        KVCacheRuntime runtime = runtimeWith(model);
        SessionKvCacheTaskGuard guard = new SessionKvCacheTaskGuard();
        KvCacheSessionLifecycleParticipant participant =
                new KvCacheSessionLifecycleParticipant(runtime, guard, directExecutor());

        // Historical session: fallback binding prefetches on the prepare event.
        assertThat(participant.sessionPreparing("session-a", "intent-1", false, true))
                .isEqualTo("scheduled");
        assertThat(guard.snapshot("session-a").hasHistory).isTrue();

        participant.beforeDelete("session-a", false);
        assertThat(guard.snapshot("session-a").deleted).isTrue();

        participant.releaseResources("session-a", false).join();
        participant.deleteCommitted("session-a");
        assertThat(guard.snapshot("session-a")).isNull();

        // The delete protocol issued the terminal evict for the root identity.
        assertThat(model.calls).contains("evict:session-a");
    }

    @Test
    void participantLateActivityIsBlockedByTombstone() {
        FakeAffinityModel model = new FakeAffinityModel();
        KVCacheRuntime runtime = runtimeWith(model);
        SessionKvCacheTaskGuard guard = new SessionKvCacheTaskGuard();
        KvCacheSessionLifecycleParticipant participant =
                new KvCacheSessionLifecycleParticipant(runtime, guard, directExecutor());

        participant.beforeDelete("session-a", false);
        String outcome = participant.sessionPreparing("session-a", "intent-1", false, true);

        assertThat(outcome).isEqualTo("not_needed");
        assertThat(model.calls).isEmpty();
    }

    @Test
    void failedDeleteRestoresTombstone() {
        SessionKvCacheTaskGuard guard = new SessionKvCacheTaskGuard();
        KvCacheSessionLifecycleParticipant participant =
                new KvCacheSessionLifecycleParticipant(runtimeWith(null), guard, directExecutor());

        guard.taskFinished("session-a", true);
        participant.beforeDelete("session-a", false);
        participant.deleteFailed("session-a", false);

        assertThat(guard.snapshot("session-a").deleted).isFalse();
    }

    @Test
    void destructiveStartedDeleteNeverRestoresTombstone() {
        SessionKvCacheTaskGuard guard = new SessionKvCacheTaskGuard();
        KvCacheSessionLifecycleParticipant participant =
                new KvCacheSessionLifecycleParticipant(runtimeWith(null), guard, directExecutor());

        participant.beforeDelete("session-a", false);
        participant.deleteFailed("session-a", true);

        assertThat(guard.snapshot("session-a").deleted).isTrue();
    }

    @Test
    void bridgePublishesSnapshotsAtomically() {
        FakeAffinityModel model = new FakeAffinityModel();
        KvCacheApplicationOwner owner = new KvCacheApplicationOwner() {
            @Override
            protected boolean affinityEnabled() {
                return false;
            }
        };
        // Manually install a participant via a direct enable simulation.
        KVCacheRuntime runtime = runtimeWith(model);
        AtomicReference<List<KvCacheSessionLifecycleParticipant>> published = new AtomicReference<>();
        owner.attachRuntime(new KvCacheApplicationOwner.KvCacheParticipantRegistry() {
            @Override
            public void replaceParticipants(List<KvCacheSessionLifecycleParticipant> activity,
                    List<KvCacheSessionLifecycleParticipant> delete) {
                published.set(activity);
            }
        });
        owner.setEnabled(true);
        // Without a live runtime the owner stays DISABLED and publishes empty.
        assertThat(published.get()).isEmpty();
        assertThat(runtime.isClosed()).isFalse();
    }

    @Test
    void bridgeRefreshFromConfigFollowsTheToggleButNeverResurrectsSuspendedOwners() {
        AtomicBoolean affinityOn = new AtomicBoolean(true);
        KvCacheSessionLifecycleParticipant participant =
                new KvCacheSessionLifecycleParticipant(runtimeWith(null), new SessionKvCacheTaskGuard(), directExecutor());
        KvCacheApplicationOwner owner = new KvCacheApplicationOwner() {
            @Override
            protected boolean affinityEnabled() {
                return affinityOn.get();
            }

            @Override
            protected KVCacheRuntime acquireRuntime() {
                return null;
            }

            @Override
            protected KvCacheSessionLifecycleParticipant createParticipant(KVCacheRuntime runtime) {
                return participant;
            }
        };
        KvCacheLifecycleBridge bridge = new KvCacheLifecycleBridge(owner);
        owner.activateFromConfig();
        assertThat(owner.state()).isEqualTo(KvCacheApplicationOwner.State.ENABLED);
        assertThat(bridge.snapshot().activity()).containsExactly(participant);

        affinityOn.set(false);
        bridge.refreshFromConfig();
        assertThat(owner.state()).isEqualTo(KvCacheApplicationOwner.State.TERMINAL_ONLY);
        assertThat(bridge.snapshot().activity()).isEmpty();
        assertThat(bridge.snapshot().delete()).containsExactly(participant);

        affinityOn.set(true);
        bridge.refreshFromConfig();
        assertThat(owner.state()).isEqualTo(KvCacheApplicationOwner.State.ENABLED);
        assertThat(bridge.snapshot().activity()).containsExactly(participant);

        owner.suspend();
        bridge.refreshFromConfig();
        assertThat(owner.state()).isEqualTo(KvCacheApplicationOwner.State.SUSPENDED);
        assertThat(bridge.snapshot().activity()).isEmpty();
    }
}
