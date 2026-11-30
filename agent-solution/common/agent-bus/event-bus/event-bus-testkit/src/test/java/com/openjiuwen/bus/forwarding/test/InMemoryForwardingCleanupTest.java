/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.bus.forwarding.spi.AgentBusEventType;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.CleanupPolicy;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.PurgeResult;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.PurgeResult.StopReason;
import com.openjiuwen.bus.forwarding.spi.ForwardingEnvelope;
import com.openjiuwen.bus.forwarding.spi.ForwardingFailureCode;
import com.openjiuwen.bus.forwarding.spi.ForwardingMessageId;
import com.openjiuwen.bus.forwarding.spi.ForwardingRouteHandle;
import com.openjiuwen.bus.forwarding.spi.ForwardingStatus;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Contract test for {@link InMemoryForwardingCleanup} against the paired in-memory
 * doubles: only terminal rows past their retention horizon are deleted (DLQ /
 * REJECTED keep the longer window), the budget stops between batches, the simulated
 * advisory lock yields {@code NO_LOCK} for a concurrent sweep on the same instance,
 * and the lock is always released (a later run proceeds).
 *
 * <p>Row ageing is driven by the double's controllable clock rather than by
 * back-dating: the doubles stamp {@code updatedAt} at the real current instant, so a
 * clock returning "now + 20 days" puts those stamps past the 7d ordinary retention
 * while staying inside the 30d DLQ window.
 */
class InMemoryForwardingCleanupTest {
    /** Real "now" — the doubles stamp updatedAt at approximately this instant. */
    private final long realNow = System.currentTimeMillis();

    @Test
    void purges_old_ordinary_terminal_but_keeps_dlq_window_and_inflight() {
        InMemoryForwardingOutbox outbox = new InMemoryForwardingOutbox();
        InMemoryForwardingInbox inbox = new InMemoryForwardingInbox();
        String t = "tenant-a";
        seedAcked(outbox, t, "ack-1");
        seedAcked(outbox, t, "ack-2");
        seedDlq(outbox, t, "dlq-1");
        seedPending(outbox, t, "pending-1");
        seedDispatching(outbox, t, "dispatching-1");
        seedRetryScheduled(outbox, t, "retry-1");
        seedConsumed(inbox, t, "con-1");
        seedRejected(inbox, t, "rej-1");
        seedReceived(inbox, t, "recv-1");

        // clock at now+20d: ordinary threshold (now+13d) is past the stamps, the DLQ
        // threshold (now-10d) is not — ordinary terminal purged, DLQ/REJECTED kept.
        InMemoryForwardingCleanup cleanup = new InMemoryForwardingCleanup(outbox, inbox,
                () -> realNow + Duration.ofDays(20).toMillis());

        PurgeResult outboxResult = cleanup.purgeOutboxTerminal(policy());
        PurgeResult inboxResult = cleanup.purgeInboxTerminal(policy());

        assertThat(outboxResult.stoppedReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(outboxResult.deletedRows()).isEqualTo(2);
        assertThatThrownBy(() -> outbox.statusOf(id("ack-1"), t))
                .as("purged ordinary terminal row is gone").isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> outbox.statusOf(id("ack-2"), t))
                .isInstanceOf(IllegalStateException.class);
        assertThat(outbox.statusOf(id("dlq-1"), t)).isEqualTo(ForwardingStatus.Outbox.DLQ);
        assertThat(outbox.statusOf(id("pending-1"), t)).isEqualTo(ForwardingStatus.Outbox.PENDING);
        assertThat(outbox.statusOf(id("dispatching-1"), t))
                .isEqualTo(ForwardingStatus.Outbox.DISPATCHING);
        assertThat(outbox.statusOf(id("retry-1"), t))
                .isEqualTo(ForwardingStatus.Outbox.RETRY_SCHEDULED);

        assertThat(inboxResult.stoppedReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(inboxResult.deletedRows()).isEqualTo(1);
        assertThatThrownBy(() -> inbox.statusOf(id("con-1"), t, "consumer-1"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(inbox.statusOf(id("rej-1"), t, "consumer-1")).isEqualTo(ForwardingStatus.Inbox.REJECTED);
        assertThat(inbox.statusOf(id("recv-1"), t, "consumer-1")).isEqualTo(ForwardingStatus.Inbox.RECEIVED);
    }

    @Test
    void purges_dlq_and_rejected_past_the_dlq_retention() {
        InMemoryForwardingOutbox outbox = new InMemoryForwardingOutbox();
        InMemoryForwardingInbox inbox = new InMemoryForwardingInbox();
        String t = "tenant-b";
        seedDlq(outbox, t, "dlq-1");
        seedRejected(inbox, t, "rej-1");

        // clock at now+40d: both the 7d and the 30d thresholds are past the stamps
        InMemoryForwardingCleanup cleanup = new InMemoryForwardingCleanup(outbox, inbox,
                () -> realNow + Duration.ofDays(40).toMillis());

        assertThat(cleanup.purgeOutboxTerminal(policy()).deletedRows()).isEqualTo(1);
        assertThat(cleanup.purgeInboxTerminal(policy()).deletedRows()).isEqualTo(1);
        assertThatThrownBy(() -> outbox.statusOf(id("dlq-1"), t))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> inbox.statusOf(id("rej-1"), t, "consumer-1"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void row_budget_stops_between_batches() {
        InMemoryForwardingOutbox outbox = new InMemoryForwardingOutbox();
        InMemoryForwardingInbox inbox = new InMemoryForwardingInbox();
        String t = "tenant-c";
        for (int i = 0; i < 5; i++) {
            seedAcked(outbox, t, "ack-" + i);
        }
        InMemoryForwardingCleanup cleanup = new InMemoryForwardingCleanup(outbox, inbox,
                () -> realNow + Duration.ofDays(20).toMillis());

        // batch 2, budget 3: check(0<3) → 2 deleted; check(2<3) → 2 more (4 total);
        // check(4>=3) stops. Soft between batches — an overshoot < batchSize is expected.
        PurgeResult result = cleanup.purgeOutboxTerminal(
                new CleanupPolicy(Duration.ofDays(7), Duration.ofDays(30), 2, 3, 60_000, true));

        assertThat(result.stoppedReason()).isEqualTo(StopReason.BUDGET_ROWS);
        assertThat(result.deletedRows()).isEqualTo(4);
        assertThat(outbox.entryCount()).isEqualTo(1);
    }

    @Test
    void second_run_deletes_nothing() {
        InMemoryForwardingOutbox outbox = new InMemoryForwardingOutbox();
        InMemoryForwardingInbox inbox = new InMemoryForwardingInbox();
        seedAcked(outbox, "tenant-d", "ack-1");
        InMemoryForwardingCleanup cleanup = new InMemoryForwardingCleanup(outbox, inbox,
                () -> realNow + Duration.ofDays(20).toMillis());

        assertThat(cleanup.purgeOutboxTerminal(policy()).deletedRows()).isEqualTo(1);
        PurgeResult second = cleanup.purgeOutboxTerminal(policy());
        assertThat(second.stoppedReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(second.deletedRows()).isZero();
    }

    @Test
    void concurrent_sweep_on_the_same_instance_yields_no_lock() throws Exception {
        InMemoryForwardingOutbox outbox = new InMemoryForwardingOutbox();
        InMemoryForwardingInbox inbox = new InMemoryForwardingInbox();
        seedAcked(outbox, "tenant-e", "ack-1");

        // Blocking clock: the FIRST caller (thread A) gets "now+20d" and every later
        // call from A blocks on the release latch — A parks inside the purge while
        // holding the simulated advisory lock. Calls from other threads return at once.
        long future = realNow + Duration.ofDays(20).toMillis();
        CountDownLatch purgeStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> clockOwner = new AtomicReference<>();
        LongSupplier blockingClock = () -> {
            Thread caller = Thread.currentThread();
            if (clockOwner.compareAndSet(null, caller)) {
                purgeStarted.countDown();
                return future;
            }
            if (caller == clockOwner.get()) {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    // cooperative exit (G.CON.10): no interrupt-flag restore — return at once
                    return future;
                }
            }
            return future;
        };
        InMemoryForwardingCleanup cleanup = new InMemoryForwardingCleanup(outbox, inbox, blockingClock);

        AtomicReference<PurgeResult> background = new AtomicReference<>();
        Thread threadA = Executors.defaultThreadFactory().newThread(
                () -> background.set(cleanup.purgeOutboxTerminal(policy())));
        threadA.setName("bus-cleanup-test-a");
        threadA.setUncaughtExceptionHandler((thread, ex) ->
                background.compareAndSet(null, new PurgeResult(0, StopReason.ERROR, ex)));
        threadA.start();
        assertThat(purgeStarted.await(5, TimeUnit.SECONDS))
                .as("thread A reached its first budget check holding the lock").isTrue();

        PurgeResult skipped = cleanup.purgeOutboxTerminal(policy());
        assertThat(skipped.stoppedReason()).isEqualTo(StopReason.NO_LOCK);
        assertThat(skipped.deletedRows()).isZero();

        release.countDown();
        threadA.join(5_000);
        assertThat(background.get().stoppedReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(background.get().deletedRows()).isEqualTo(1);

        // the lock was released in finally: a later run proceeds normally
        assertThat(cleanup.purgeOutboxTerminal(policy()).stoppedReason())
                .isEqualTo(StopReason.COMPLETED);
    }

    @Test
    void disabled_advisory_lock_runs_without_the_mutex() {
        InMemoryForwardingOutbox outbox = new InMemoryForwardingOutbox();
        InMemoryForwardingInbox inbox = new InMemoryForwardingInbox();
        seedAcked(outbox, "tenant-f", "ack-1");
        InMemoryForwardingCleanup cleanup = new InMemoryForwardingCleanup(outbox, inbox,
                () -> realNow + Duration.ofDays(20).toMillis());

        PurgeResult result = cleanup.purgeOutboxTerminal(
                new CleanupPolicy(Duration.ofDays(7), Duration.ofDays(30), 100, 1000, 60_000, false));

        assertThat(result.stoppedReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(result.deletedRows()).isEqualTo(1);
    }

    // ===== seeding (through the doubles' real write paths) =====

    private static void seedAcked(InMemoryForwardingOutbox outbox, String tenant, String messageId) {
        outbox.enqueue(envelope(tenant, messageId), "src", "tgt", 1_000L);
        outbox.claim(id(messageId), tenant, 1_000L, "owner", 61_000L);
        outbox.markAcked(id(messageId), tenant, "owner");
    }

    private static void seedDlq(InMemoryForwardingOutbox outbox, String tenant, String messageId) {
        outbox.enqueue(envelope(tenant, messageId), "src", "tgt", 1_000L);
        outbox.claim(id(messageId), tenant, 1_000L, "owner", 61_000L);
        outbox.moveToDlq(id(messageId), tenant, "owner", ForwardingFailureCode.TENANT_MISMATCH);
    }

    private static void seedPending(InMemoryForwardingOutbox outbox, String tenant, String messageId) {
        outbox.enqueue(envelope(tenant, messageId), "src", "tgt", 1_000L);
    }

    private static void seedDispatching(InMemoryForwardingOutbox outbox, String tenant, String messageId) {
        outbox.enqueue(envelope(tenant, messageId), "src", "tgt", 1_000L);
        outbox.claim(id(messageId), tenant, 1_000L, "owner", 61_000L);
    }

    private static void seedRetryScheduled(InMemoryForwardingOutbox outbox, String tenant, String messageId) {
        outbox.enqueue(envelope(tenant, messageId), "src", "tgt", 1_000L);
        outbox.claim(id(messageId), tenant, 1_000L, "owner", 61_000L);
        outbox.scheduleRetry(id(messageId), tenant, "owner",
                ForwardingFailureCode.DELIVERY_TIMEOUT, 3_600_000L);
    }

    private static void seedConsumed(InMemoryForwardingInbox inbox, String tenant, String messageId) {
        inbox.receive(envelope(tenant, messageId), "consumer-1", 1_000L);
        inbox.markConsumed(id(messageId), tenant, "consumer-1");
    }

    private static void seedRejected(InMemoryForwardingInbox inbox, String tenant, String messageId) {
        inbox.receive(envelope(tenant, messageId), "consumer-1", 1_000L);
        inbox.markRejected(id(messageId), tenant, "consumer-1",
                ForwardingFailureCode.TENANT_MISMATCH);
    }

    private static void seedReceived(InMemoryForwardingInbox inbox, String tenant, String messageId) {
        inbox.receive(envelope(tenant, messageId), "consumer-1", 1_000L);
    }

    private static CleanupPolicy policy() {
        return new CleanupPolicy(Duration.ofDays(7), Duration.ofDays(30), 100, 1000, 60_000, true);
    }

    private static ForwardingEnvelope envelope(String tenantId, String messageId) {
        return new ForwardingEnvelope(
                new ForwardingMessageId(messageId), AgentBusEventType.CLIENT_INVOCATION_REQUESTED,
                tenantId, "trace-" + messageId,
                "corr-" + messageId, "idem-" + messageId,
                new ForwardingRouteHandle("route-" + messageId, tenantId), "cap",
                "src-" + messageId, "tgt-" + messageId, Long.MAX_VALUE,
                ForwardingEnvelope.PayloadPolicy.CONTROL_ONLY, null);
    }

    private static ForwardingMessageId id(String value) {
        return new ForwardingMessageId(value);
    }
}
