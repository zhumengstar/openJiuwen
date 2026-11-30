/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session.kvcache;

import com.openjiuwen.core.kvcache.KVCacheRuntime;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Compatibility tests for the owner state machine, mirroring the publication
 * rules fixed by Python {@code test_kv_cache_affinity_lifecycle.py}.
 */
class KvCacheApplicationOwnerTest {

    private static final class RecordingRegistry implements KvCacheApplicationOwner.KvCacheParticipantRegistry {
        final AtomicReference<List<KvCacheSessionLifecycleParticipant>> activity = new AtomicReference<>(List.of());
        final AtomicReference<List<KvCacheSessionLifecycleParticipant>> delete = new AtomicReference<>(List.of());
        final AtomicInteger replacements = new AtomicInteger();

        @Override
        public void replaceParticipants(List<KvCacheSessionLifecycleParticipant> activity,
                List<KvCacheSessionLifecycleParticipant> delete) {
            this.activity.set(List.copyOf(activity));
            this.delete.set(List.copyOf(delete));
            replacements.incrementAndGet();
        }
    }

    /** Owner that enables synchronously with an injected participant. */
    private static final class TestOwner extends KvCacheApplicationOwner {
        private final KvCacheSessionLifecycleParticipant participant;

        TestOwner(KvCacheSessionLifecycleParticipant participant) {
            this.participant = participant;
        }

        @Override
        protected boolean affinityEnabled() {
            return true;
        }

        @Override
        protected com.openjiuwen.core.kvcache.KVCacheRuntime acquireRuntime() {
            // Publication-only tests never dispatch KVC actions, so a null
            // runtime is safe; createParticipant ignores it.
            return null;
        }

        @Override
        protected KvCacheSessionLifecycleParticipant createParticipant(KVCacheRuntime runtime) {
            return participant;
        }
    }

    private static KvCacheSessionLifecycleParticipant disabledParticipant() {
        // Null runtime is never dereferenced in publication-only tests.
        return new KvCacheSessionLifecycleParticipant(null, new SessionKvCacheTaskGuard(), directExecutor());
    }

    private static java.util.concurrent.ExecutorService directExecutor() {
        return new java.util.concurrent.AbstractExecutorService() {
            @Override
            public void execute(Runnable command) {
                command.run();
            }

            @Override
            public void shutdown() {
            }

            @Override
            public List<Runnable> shutdownNow() {
                return List.of();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(long timeout, java.util.concurrent.TimeUnit unit) {
                return true;
            }
        };
    }

    @Test
    void disabledOwnerPublishesNothing() {
        KvCacheApplicationOwner owner = new KvCacheApplicationOwner() {
            @Override
            protected boolean affinityEnabled() {
                return false;
            }
        };
        RecordingRegistry registry = new RecordingRegistry();

        owner.attachRuntime(registry);
        owner.activateFromConfig();

        assertThat(owner.state()).isEqualTo(KvCacheApplicationOwner.State.DISABLED);
        assertThat(registry.activity.get()).isEmpty();
        assertThat(registry.delete.get()).isEmpty();
    }

    @Test
    void enabledOwnerPublishesActivityAndDelete() {
        KvCacheSessionLifecycleParticipant participant = disabledParticipant();
        KvCacheApplicationOwner owner = new TestOwner(participant);
        RecordingRegistry registry = new RecordingRegistry();

        owner.attachRuntime(registry);
        owner.setEnabled(true);

        assertThat(owner.state()).isEqualTo(KvCacheApplicationOwner.State.ENABLED);
        assertThat(registry.activity.get()).containsExactly(participant);
        assertThat(registry.delete.get()).containsExactly(participant);
    }

    @Test
    void setEnabledFalseKeepsTerminalCleanup() {
        KvCacheSessionLifecycleParticipant participant = disabledParticipant();
        KvCacheApplicationOwner owner = new TestOwner(participant);
        RecordingRegistry registry = new RecordingRegistry();
        owner.attachRuntime(registry);
        owner.setEnabled(true);
        owner.setEnabled(false);

        assertThat(owner.state()).isEqualTo(KvCacheApplicationOwner.State.TERMINAL_ONLY);
        assertThat(registry.activity.get()).isEmpty();
        assertThat(registry.delete.get()).containsExactly(participant);
    }

    @Test
    void suspendDetachesEverythingThenReEnableRestores() {
        KvCacheSessionLifecycleParticipant participant = disabledParticipant();
        KvCacheApplicationOwner owner = new TestOwner(participant);
        RecordingRegistry registry = new RecordingRegistry();
        owner.attachRuntime(registry);
        owner.setEnabled(true);
        owner.suspend();

        assertThat(owner.state()).isEqualTo(KvCacheApplicationOwner.State.SUSPENDED);
        assertThat(registry.activity.get()).isEmpty();
        assertThat(registry.delete.get()).isEmpty();

        owner.setEnabled(true);
        assertThat(owner.state()).isEqualTo(KvCacheApplicationOwner.State.ENABLED);
        assertThat(registry.activity.get()).containsExactly(participant);
    }

    @Test
    void suspendWhenDisabledStaysDisabled() {
        KvCacheApplicationOwner owner = new KvCacheApplicationOwner() {
            @Override
            protected boolean affinityEnabled() {
                return false;
            }
        };
        owner.suspend();

        assertThat(owner.state()).isEqualTo(KvCacheApplicationOwner.State.DISABLED);
    }

    @Test
    void closeIsFinalAndIdempotent() {
        KvCacheApplicationOwner owner = new TestOwner(disabledParticipant());
        RecordingRegistry registry = new RecordingRegistry();
        owner.attachRuntime(registry);

        owner.close().join();
        owner.close().join();

        assertThat(owner.isClosed()).isTrue();
        assertThat(registry.replacements.get()).isGreaterThanOrEqualTo(2);
        assertThatThrownBy(() -> owner.setEnabled(true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closing");
    }

    @Test
    void attachAfterCloseThrows() {
        KvCacheApplicationOwner owner = new TestOwner(disabledParticipant());
        owner.close().join();

        assertThatThrownBy(() -> owner.attachRuntime(new RecordingRegistry()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closing");
    }

    @Test
    void leaseReleaseDetachesWithoutClosingOwner() {
        KvCacheApplicationOwner owner = new TestOwner(disabledParticipant());
        RecordingRegistry registry = new RecordingRegistry();
        KvCacheApplicationOwner.RuntimeLease lease = owner.attachRuntime(registry);

        lease.release();
        lease.release();

        assertThat(owner.isClosed()).isFalse();
        assertThat(registry.activity.get()).isEmpty();
    }
}
