/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class AgentWarmPoolTest {
    private static final AgentPoolKey KEY = key("tenant-a", "default");

    @Test
    void startupIsSingleFlightAndLeasesAreOwnerCheckedAndIdempotent() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-04T00:00:00Z"));
        AtomicInteger creates = new AtomicInteger();
        CompletableFuture<AgentRuntime> creation = new CompletableFuture<>();
        TestRuntime runtime = new TestRuntime("one", new ArrayList<>());
        AgentWarmPool pool = pool(key -> {
            creates.incrementAndGet();
            return creation;
        }, clock, 4, true);

        CompletableFuture<AgentLease> first = pool.acquire(KEY, "session-1", "web", "request-1");
        CompletableFuture<AgentLease> second = pool.acquire(KEY, "session-2", "web", "request-2");
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(creates).hasValue(1));
        assertThat(pool.diagnostics().startups()).isOne();

        creation.complete(runtime);
        AgentLease firstLease = first.join();
        AgentLease secondLease = second.join();
        assertThat(firstLease.runtime()).isSameAs(secondLease.runtime());
        assertThat(pool.diagnostics().leases()).isEqualTo(2);
        assertThatThrownBy(() -> pool.release(firstLease.leaseId(), "foreign-request"))
                .isInstanceOf(AgentPoolException.class)
                .hasMessageContaining("different owner");

        firstLease.close();
        firstLease.close();
        secondLease.close();
        assertThat(pool.diagnostics().leases()).isZero();
        pool.close();
        assertThat(runtime.closeCalls).hasValue(1);
    }

    @Test
    void capacityContentionFailsWithoutEvictingLeasedRuntime() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-04T00:00:00Z"));
        AgentWarmPool pool = pool(key -> CompletableFuture.completedFuture(new TestRuntime(
                key.diagnosticId(), new ArrayList<>())), clock, 1, false);
        AgentLease first = pool.acquire(KEY, "session-1", "web", "request-1").join();

        assertThatThrownBy(() -> pool.acquire(key("tenant-a", "other"),
                "session-2", "web", "request-2"))
                .isInstanceOf(AgentPoolException.class)
                .hasMessage("Agent pool capacity is exhausted");

        first.close();
        pool.close();
    }

    @Test
    void revisionDrainDoesNotAffectOtherTenantAndNoDrainingEntryIsReused() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-04T00:00:00Z"));
        AtomicInteger creates = new AtomicInteger();
        List<String> closed = new CopyOnWriteArrayList<>();
        AgentWarmPool pool = pool(key -> CompletableFuture.completedFuture(
                new TestRuntime("runtime-" + creates.incrementAndGet(), closed)), clock, 8, false);
        AgentManager manager = new AgentManager(pool);
        AgentLease oldA = manager.acquire(scope("tenant-a", "session-a", "request-a", null)).join();
        AgentLease tenantB = manager.acquire(scope("tenant-b", "session-b", "request-b", null)).join();

        assertThat(manager.updateRevisions(new AgentManager.Revisions("c2", "m2", "s2", "r2")))
                .isEqualTo(2);
        AgentLease newA = manager.acquire(scope("tenant-a", "session-a2", "request-a2", null)).join();
        assertThat(newA.runtime()).isNotSameAs(oldA.runtime());
        assertThat(manager.drainTenant("tenant-a")).isEqualTo(1);
        assertThat(manager.activeLease("tenant-b", "session-b")).contains(tenantB);

        manager.complete(oldA);
        manager.complete(newA);
        manager.complete(tenantB);
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(closed).hasSize(3));
        manager.close();
    }

    @Test
    void idleEvictionUsesInjectedClockAndClosesExactlyOnce() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-04T00:00:00Z"));
        TestRuntime runtime = new TestRuntime("idle", new ArrayList<>());
        AgentWarmPool pool = pool(key -> CompletableFuture.completedFuture(runtime), clock, 2, false);
        AgentLease lease = pool.acquire(KEY, "session-1", "web", "request-1").join();
        lease.close();
        clock.advance(Duration.ofMinutes(2));

        assertThat(pool.evictExpiredNow()).isOne();
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(runtime.closeCalls).hasValue(1));
        pool.close();
        assertThat(runtime.closeCalls).hasValue(1);
    }

    @Test
    void failedStartupIsSharedThenNextAcquireCanRecover() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-04T00:00:00Z"));
        AtomicInteger attempts = new AtomicInteger();
        AgentWarmPool pool = pool(key -> attempts.incrementAndGet() == 1
                ? CompletableFuture.failedFuture(new IllegalStateException("broken startup"))
                : CompletableFuture.completedFuture(new TestRuntime("recovered", new ArrayList<>())),
                clock, 2, false);

        CompletableFuture<AgentLease> first = pool.acquire(KEY, "session-1", "web", "request-1");
        CompletableFuture<AgentLease> sameFlight = pool.acquire(KEY, "session-2", "web", "request-2");
        assertThatThrownBy(first::join).isInstanceOf(CompletionException.class)
                .hasRootCauseMessage("broken startup");
        assertThatThrownBy(sameFlight::join).isInstanceOf(CompletionException.class)
                .hasRootCauseMessage("broken startup");
        assertThat(attempts).hasValue(1);

        AgentLease recovered = pool.acquire(KEY, "session-3", "web", "request-3").join();
        assertThat(attempts).hasValue(2);
        recovered.close();
        pool.close();
    }

    @Test
    void missingCreationStageFailsFlightAndDoesNotPoisonNextAcquire() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-04T00:00:00Z"));
        AtomicInteger attempts = new AtomicInteger();
        AgentWarmPool pool = pool(key -> attempts.incrementAndGet() == 1
                ? null
                : CompletableFuture.completedFuture(new TestRuntime("recovered", new ArrayList<>())),
                clock, 2, false);

        assertThatThrownBy(() -> pool.acquire(KEY, "session-1", "web", "request-1").join())
                .isInstanceOf(CompletionException.class)
                .hasRootCauseMessage("Agent factory returned no creation stage");
        AgentLease recovered = pool.acquire(KEY, "session-2", "web", "request-2").join();

        assertThat(attempts).hasValue(2);
        recovered.close();
        pool.close();
    }

    @Test
    void prewarmRespectsOptInWarmCapacityReadinessAndPins() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-04T00:00:00Z"));
        AtomicInteger creates = new AtomicInteger();
        AgentWarmPool disabled = pool(key -> CompletableFuture.completedFuture(
                new TestRuntime("disabled", new ArrayList<>())), clock, 2, false);
        assertThat(disabled.prewarm(KEY).join()).isFalse();
        assertThat(creates).hasValue(0);
        disabled.close();

        AgentWarmPool enabled = pool(key -> {
            creates.incrementAndGet();
            return CompletableFuture.completedFuture(new TestRuntime(key.diagnosticId(), new ArrayList<>()));
        }, clock, 2, true);
        assertThat(enabled.prewarm(KEY).join()).isTrue();
        assertThat(enabled.prewarm(key("tenant-a", "second")).join()).isTrue();
        assertThat(enabled.prewarm(key("tenant-a", "third")).join()).isFalse();
        assertThat(enabled.pin(KEY)).isTrue();
        clock.advance(Duration.ofMinutes(2));
        assertThat(enabled.evictExpiredNow()).isEqualTo(1);
        assertThat(enabled.unpin(KEY)).isTrue();
        enabled.close();
    }

    @Test
    void shutdownDuringStartupClosesRuntimeWhenCreationEventuallyCompletes() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-04T00:00:00Z"));
        CompletableFuture<AgentRuntime> creation = new CompletableFuture<>();
        TestRuntime runtime = new TestRuntime("late", new ArrayList<>());
        AgentWarmPool pool = pool(key -> creation, clock, 2, false);
        CompletableFuture<AgentLease> acquisition = pool.acquire(KEY, "session-1", "web", "request-1");
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(pool.diagnostics().startups()).isOne());

        pool.close(Duration.ofMillis(1));
        creation.complete(runtime);

        assertThatThrownBy(acquisition::join).isInstanceOf(CompletionException.class)
                .hasRootCauseMessage("Agent pool is closed");
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(runtime.closeCalls).hasValue(1));
    }

    @Test
    void shutdownCancelsActiveWorkAndClosesInReverseCreationOrder() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-04T00:00:00Z"));
        List<String> closed = new CopyOnWriteArrayList<>();
        List<TestRuntime> runtimes = new ArrayList<>();
        AgentWarmPool pool = pool(key -> {
            TestRuntime runtime = new TestRuntime(key.projectId(), closed);
            runtimes.add(runtime);
            return CompletableFuture.completedFuture(runtime);
        }, clock, 4, false);
        AgentLease first = pool.acquire(key("tenant-a", "first"), "session-1", "web", "request-1").join();
        AgentLease second = pool.acquire(key("tenant-a", "second"), "session-2", "web", "request-2").join();

        pool.close(Duration.ofMillis(1));

        assertThat(closed).containsExactly("second", "first");
        assertThat(runtimes).allSatisfy(runtime -> {
            assertThat(runtime.cancelCalls).hasValue(1);
            assertThat(runtime.closeCalls).hasValue(1);
        });
        assertThat(pool.diagnostics().leases()).isZero();
        first.close();
        second.close();
        pool.close();
    }

    @Test
    void stateMachineRejectsIllegalTransition() {
        assertThat(AgentLifecycleState.NEW.transitionTo(AgentLifecycleState.STARTING))
                .isEqualTo(AgentLifecycleState.STARTING);
        assertThatThrownBy(() -> AgentLifecycleState.READY.transitionTo(AgentLifecycleState.CLOSED))
                .isInstanceOf(IllegalStateException.class);
    }

    private static AgentWarmPool pool(AgentWarmPool.Factory factory, MutableClock clock, int capacity,
            boolean prewarm) {
        return new AgentWarmPool(factory, capacity, Math.min(2, capacity), Duration.ofMinutes(1),
                Duration.ofHours(1), Duration.ofMillis(50), clock, prewarm);
    }

    private static AgentPoolKey key(String tenant, String project) {
        return new AgentPoolKey(tenant, "agent", "work", "", project, "", "web",
                "model-a", "model-rev-1", "c1", "m1", "s1", "r1");
    }

    private static AgentManager.RequestScope scope(String tenant, String session, String owner,
            AgentManager.Revisions revisions) {
        return new AgentManager.RequestScope(tenant, session, owner, "web", "agent", "work", "", "default", "",
                "model-a", "model-rev-1", revisions);
    }

    private static final class TestRuntime implements AgentRuntime {
        private final String id;
        private final List<String> closeOrder;
        private final AtomicInteger cancelCalls = new AtomicInteger();
        private final AtomicInteger closeCalls = new AtomicInteger();
        private volatile boolean ready;

        private TestRuntime(String id, List<String> closeOrder) {
            this.id = id;
            this.closeOrder = closeOrder;
        }

        @Override
        public CompletableFuture<Void> start() {
            ready = true;
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public boolean isReady() {
            return ready && closeCalls.get() == 0;
        }

        @Override
        public CompletableFuture<Void> cancel(String sessionId, String ownerId) {
            cancelCalls.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> close() {
            if (closeCalls.incrementAndGet() == 1) {
                closeOrder.add(id);
            }
            return CompletableFuture.completedFuture(null);
        }
    }
}
