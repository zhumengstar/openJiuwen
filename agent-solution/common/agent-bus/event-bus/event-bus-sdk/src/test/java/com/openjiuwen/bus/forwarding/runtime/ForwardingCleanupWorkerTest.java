/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.CleanupPolicy;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.PurgeResult;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.PurgeResult.StopReason;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Unit test for {@link ForwardingCleanupWorker}: the tick invokes both purges with the
 * bound policies, and a purge ending in {@link StopReason#ERROR} (or a port that
 * throws) never propagates — the worker must never kill the scheduler's
 * {@code scheduleWithFixedDelay} future.
 */
class ForwardingCleanupWorkerTest {
    @Test
    void run_once_purges_both_tables_with_the_bound_policies() {
        List<CleanupPolicy> seen = new ArrayList<>();
        AtomicLong clock = new AtomicLong(1_000L);
        ForwardingCleanupPort port = new ForwardingCleanupPort() {
            @Override
            public PurgeResult purgeOutboxTerminal(CleanupPolicy policy) {
                seen.add(policy);
                return new PurgeResult(3, StopReason.COMPLETED, null);
            }

            @Override
            public PurgeResult purgeInboxTerminal(CleanupPolicy policy) {
                seen.add(policy);
                return new PurgeResult(1, StopReason.COMPLETED, null);
            }
        };
        CleanupPolicy outboxPolicy = policy(Duration.ofDays(7), Duration.ofDays(30));
        CleanupPolicy inboxPolicy = policy(Duration.ofDays(5), Duration.ofDays(20));

        new ForwardingCleanupWorker(port, outboxPolicy, inboxPolicy, clock::incrementAndGet, "i-test")
                .runOnce();

        assertThat(seen).containsExactly(outboxPolicy, inboxPolicy);
    }

    @Test
    void error_results_never_throw() {
        ForwardingCleanupPort port = new ForwardingCleanupPort() {
            @Override
            public PurgeResult purgeOutboxTerminal(CleanupPolicy policy) {
                return new PurgeResult(2, StopReason.ERROR, new RuntimeException("outbox boom"));
            }

            @Override
            public PurgeResult purgeInboxTerminal(CleanupPolicy policy) {
                return new PurgeResult(0, StopReason.NO_LOCK, null);
            }
        };
        AtomicLong clock = new AtomicLong(1_000L);

        // must not throw — the WARN log path is the worker's whole fault containment
        new ForwardingCleanupWorker(port, policy(Duration.ofDays(7), Duration.ofDays(30)),
                policy(Duration.ofDays(7), Duration.ofDays(30)), clock::incrementAndGet, "i-test").runOnce();
    }

    @Test
    void unexpected_port_exception_propagates_to_scheduler_isolation() {
        ForwardingCleanupPort port = new ForwardingCleanupPort() {
            @Override
            public PurgeResult purgeOutboxTerminal(CleanupPolicy policy) {
                throw new IllegalStateException("unexpected");
            }

            @Override
            public PurgeResult purgeInboxTerminal(CleanupPolicy policy) {
                throw new IllegalStateException("unexpected");
            }
        };
        AtomicLong clock = new AtomicLong(1_000L);
        ForwardingCleanupWorker worker = new ForwardingCleanupWorker(port,
                policy(Duration.ofDays(7), Duration.ofDays(30)),
                policy(Duration.ofDays(7), Duration.ofDays(30)), clock::incrementAndGet, "i-test");

        // the worker does not swallow unexpected exceptions from its own code path —
        // ForwardingCleanupScheduler.driveCleanup is the isolation layer that must.
        assertThatThrownBy(worker::runOnce).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void constructor_rejects_nulls() {
        ForwardingCleanupPort port = new NoopPort();
        CleanupPolicy policy = policy(Duration.ofDays(7), Duration.ofDays(30));
        EpochClock clock = () -> 0L;
        assertThatThrownBy(() -> new ForwardingCleanupWorker(null, policy, policy, clock, "i-test"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ForwardingCleanupWorker(port, null, policy, clock, "i-test"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ForwardingCleanupWorker(port, policy, null, clock, "i-test"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ForwardingCleanupWorker(port, policy, policy, null, "i-test"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ForwardingCleanupWorker(port, policy, policy, clock, null))
                .isInstanceOf(NullPointerException.class);
    }

    private static CleanupPolicy policy(Duration retention, Duration dlqRetention) {
        return new CleanupPolicy(retention, dlqRetention, 500, 50_000, 30_000, true);
    }

    /** Purge-nothing stand-in for null-check fixtures. */
    private static final class NoopPort implements ForwardingCleanupPort {
        @Override
        public PurgeResult purgeOutboxTerminal(CleanupPolicy policy) {
            return new PurgeResult(0, StopReason.COMPLETED, null);
        }

        @Override
        public PurgeResult purgeInboxTerminal(CleanupPolicy policy) {
            return new PurgeResult(0, StopReason.COMPLETED, null);
        }
    }
}
