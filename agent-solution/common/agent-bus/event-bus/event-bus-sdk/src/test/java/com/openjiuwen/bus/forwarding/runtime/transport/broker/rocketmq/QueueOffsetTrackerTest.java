/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.runtime.transport.broker.rocketmq;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.rocketmq.common.message.MessageQueue;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link RocketMqBrokerForwardingConsumer.QueueOffsetTracker} — the F1 fix
 * (precise per-queue ack). The commit run is anchored at the delivery-window BASE and stops
 * at the first hole (a rejected offset): the broker's committed offset stays at/below the
 * hole so the message is redelivered — it is never swept past (the no-arg
 * {@code commitSync()} behaviour this tracker replaces). Commit values use RocketMQ's
 * next-consume semantics (value V ⇒ offsets &lt; V are consumed).
 */
class QueueOffsetTrackerTest {
    private static final MessageQueue Q0 = new MessageQueue("t", "b", 0);
    private static final MessageQueue Q1 = new MessageQueue("t", "b", 1);

    @Test
    void contiguous_acks_commit_a_single_advancing_offset() {
        RocketMqBrokerForwardingConsumer.QueueOffsetTracker t =
                new RocketMqBrokerForwardingConsumer.QueueOffsetTracker();
        t.onDelivered(Q0, 100);

        assertThat(t.onAcked(Q0, 100)).hasValue(101L);
        t.onDelivered(Q0, 101);
        assertThat(t.onAcked(Q0, 101)).hasValue(102L);
        t.onDelivered(Q0, 102);
        assertThat(t.onAcked(Q0, 102)).hasValue(103L);
    }

    @Test
    void rejected_offset_hole_stops_the_commit_run() {
        RocketMqBrokerForwardingConsumer.QueueOffsetTracker t =
                new RocketMqBrokerForwardingConsumer.QueueOffsetTracker();
        t.onDelivered(Q0, 100);
        t.onDelivered(Q0, 101);
        t.onDelivered(Q0, 102);
        t.onDelivered(Q0, 103);

        assertThat(t.onAcked(Q0, 100)).hasValue(101L);   // in-order ack advances one
        assertThat(t.onAcked(Q0, 101)).hasValue(102L);   // commit 102 ⇒ only 100-101 consumed
        t.onRejected(Q0, 102);                           // hole at 102 (produce failure → reject)
        assertThat(t.onAcked(Q0, 103)).isEmpty();        // acking past the hole must NOT sweep it
        t.onDelivered(Q0, 104);
        assertThat(t.onAcked(Q0, 104)).isEmpty();        // broker committed stays at 102 → redelivers 102+
    }

    @Test
    void redelivered_hole_is_re_acked_and_the_run_advances_past_it() {
        RocketMqBrokerForwardingConsumer.QueueOffsetTracker t =
                new RocketMqBrokerForwardingConsumer.QueueOffsetTracker();
        t.onDelivered(Q0, 100);
        t.onDelivered(Q0, 101);
        t.onDelivered(Q0, 102);
        assertThat(t.onAcked(Q0, 100)).hasValue(101L);
        assertThat(t.onAcked(Q0, 101)).hasValue(102L);
        t.onRejected(Q0, 102);

        // broker redelivers 102 (rebalance / re-poll from the committed offset) — the delivery
        // regresses → the window resets and the re-ack re-opens the run past the old hole
        t.onDelivered(Q0, 102);
        assertThat(t.onAcked(Q0, 102)).hasValue(103L);
    }

    @Test
    void first_delivery_rejected_hole_is_never_swept() {
        RocketMqBrokerForwardingConsumer.QueueOffsetTracker t =
                new RocketMqBrokerForwardingConsumer.QueueOffsetTracker();
        // the window's FIRST message is the rejected one (worst case for an acked-first anchor)
        t.onDelivered(Q0, 100);
        t.onRejected(Q0, 100);
        t.onDelivered(Q0, 101);

        // the run is anchored at the window base (100), stops at the hole → commit 100, NOT 102
        assertThat(t.onAcked(Q0, 101)).hasValue(100L);
    }

    @Test
    void delivery_reset_clears_uncommitted_acks_so_they_are_re_acked() {
        RocketMqBrokerForwardingConsumer.QueueOffsetTracker t =
                new RocketMqBrokerForwardingConsumer.QueueOffsetTracker();
        t.onDelivered(Q0, 200);
        t.onDelivered(Q0, 201);
        t.onDelivered(Q0, 202);
        t.onDelivered(Q0, 203);
        assertThat(t.onAcked(Q0, 200)).hasValue(201L);
        t.onRejected(Q0, 202);
        assertThat(t.onAcked(Q0, 203)).isEmpty();        // run blocked at the 202 hole

        // operator offset reset (resetOffsetByTime) → broker redelivers from 201: the delivery
        // regresses → the ack window restarts, and re-acks advance from the reset base
        t.onDelivered(Q0, 201);
        assertThat(t.onAcked(Q0, 201)).hasValue(202L);
    }

    @Test
    void multiple_holes_each_stop_the_run_below_themselves() {
        RocketMqBrokerForwardingConsumer.QueueOffsetTracker t =
                new RocketMqBrokerForwardingConsumer.QueueOffsetTracker();
        t.onDelivered(Q0, 100);
        t.onDelivered(Q0, 101);
        t.onDelivered(Q0, 102);
        t.onRejected(Q0, 101);

        assertThat(t.onAcked(Q0, 100)).hasValue(101L);   // run stops at the 101 hole
        assertThat(t.onAcked(Q0, 102)).isEmpty();        // 101 still leads — never swept
    }

    @Test
    void first_commit_bases_on_the_delivery_window_base() {
        RocketMqBrokerForwardingConsumer.QueueOffsetTracker t =
                new RocketMqBrokerForwardingConsumer.QueueOffsetTracker();
        // a fresh consumer resumes at the broker's committed offset — say 50
        t.onDelivered(Q0, 50);
        t.onDelivered(Q0, 51);
        t.onDelivered(Q0, 52);

        assertThat(t.onAcked(Q0, 50)).hasValue(51L);
        assertThat(t.onAcked(Q0, 51)).hasValue(52L);
        assertThat(t.onAcked(Q0, 52)).hasValue(53L);
    }

    @Test
    void queues_track_independently() {
        RocketMqBrokerForwardingConsumer.QueueOffsetTracker t =
                new RocketMqBrokerForwardingConsumer.QueueOffsetTracker();
        t.onDelivered(Q0, 10);
        t.onDelivered(Q1, 900);
        t.onDelivered(Q0, 11);

        assertThat(t.onAcked(Q1, 900)).hasValue(901L);
        assertThat(t.onAcked(Q0, 10)).hasValue(11L);
        assertThat(t.onAcked(Q0, 11)).hasValue(12L);
    }

    @Test
    void duplicate_delivery_recommits_the_same_value() {
        RocketMqBrokerForwardingConsumer.QueueOffsetTracker t =
                new RocketMqBrokerForwardingConsumer.QueueOffsetTracker();
        t.onDelivered(Q0, 300);
        assertThat(t.onAcked(Q0, 300)).hasValue(301L);

        // a duplicate delivery regresses → the window resets; the re-ack re-commits the same
        // value (idempotent at the broker — no regression past consumed messages)
        t.onDelivered(Q0, 300);
        assertThat(t.onAcked(Q0, 300)).hasValue(301L);
    }
}
