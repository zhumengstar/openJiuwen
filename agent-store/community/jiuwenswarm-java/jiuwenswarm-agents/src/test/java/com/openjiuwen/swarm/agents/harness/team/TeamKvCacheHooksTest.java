/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

class TeamKvCacheHooksTest {

    @AfterEach
    void resetState() {
        TeamKvCacheGate.setEnabledSupplier(() -> false);
        TeamKvCacheHooks.setMemberDispatcher(null);
    }

    @Test
    void dispatchMemberSignalForwardsWhenGateIsLive() {
        TeamKvCacheGate.setEnabledSupplier(() -> true);
        List<String> forwarded = new ArrayList<>();
        AtomicBoolean called = new AtomicBoolean();
        TeamKvCacheHooks.setMemberDispatcher((action, sessionId, teamName, memberId) -> {
            called.set(true);
            forwarded.add(action + ":" + sessionId + ":" + teamName + ":" + memberId);
            return CompletableFuture.completedFuture(true);
        });

        CompletableFuture<Boolean> result = TeamKvCacheHooks.dispatchMemberSignal(
                TeamKvCacheHooks.MemberKvcSignal.PREFETCH, "sess-1", "TeamA", "worker");

        assertThat(result).isCompletedWithValue(true);
        assertThat(called).isTrue();
        assertThat(forwarded).containsExactly("PREFETCH:sess-1:TeamA:worker");
    }

    @Test
    void dispatchMemberSignalSkipsWhenGateIsOff() {
        TeamKvCacheGate.setEnabledSupplier(() -> false);
        AtomicBoolean called = new AtomicBoolean();
        TeamKvCacheHooks.setMemberDispatcher((action, sessionId, teamName, memberId) -> {
            called.set(true);
            return CompletableFuture.completedFuture(true);
        });

        CompletableFuture<Boolean> result = TeamKvCacheHooks.dispatchMemberSignal(
                TeamKvCacheHooks.MemberKvcSignal.OFFLOAD, "sess-1", "TeamA", "worker");

        assertThat(result).isCompletedWithValue(false);
        assertThat(called).isFalse();
    }

    @Test
    void dispatchMemberSignalFailsOpenWhenChannelMissing() {
        TeamKvCacheGate.setEnabledSupplier(() -> true);

        CompletableFuture<Boolean> result = TeamKvCacheHooks.dispatchMemberSignal(
                TeamKvCacheHooks.MemberKvcSignal.EVICT, "sess-1", "TeamA", "worker");

        assertThat(result).isCompletedWithValue(false);
    }

    @Test
    void dispatchMemberSignalFailsOpenWhenChannelThrows() {
        TeamKvCacheGate.setEnabledSupplier(() -> true);
        TeamKvCacheHooks.setMemberDispatcher((action, sessionId, teamName, memberId) -> {
            throw new IllegalStateException("channel failure");
        });

        CompletableFuture<Boolean> result = TeamKvCacheHooks.dispatchMemberSignal(
                TeamKvCacheHooks.MemberKvcSignal.PREFETCH, "sess-1", "TeamA", "worker");

        assertThat(result).isCompletedWithValue(false);
    }

    @Test
    void dispatchMemberSignalSkipsBlankMemberId() {
        TeamKvCacheGate.setEnabledSupplier(() -> true);
        AtomicBoolean called = new AtomicBoolean();
        TeamKvCacheHooks.setMemberDispatcher((action, sessionId, teamName, memberId) -> {
            called.set(true);
            return CompletableFuture.completedFuture(true);
        });

        CompletableFuture<Boolean> result = TeamKvCacheHooks.dispatchMemberSignal(
                TeamKvCacheHooks.MemberKvcSignal.PREFETCH, "sess-1", "TeamA", "");

        assertThat(result).isCompletedWithValue(false);
        assertThat(called).isFalse();
    }
}
