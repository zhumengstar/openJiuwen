/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout.followup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.moaagent.agent.leadout.ServiceLeadOut;
import com.moaagent.agent.leadout.ServiceLeadOutItem;
import com.moaagent.agent.routing.context.IntentHandoff;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.session.AgentSessionApi;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 验证 ServiceLeadOutFollowUpCoordinator 的行为与回归场景。
 *
 * @since 0.1.0
 */
class ServiceLeadOutFollowUpCoordinatorTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-10T10:00:00Z"), ZoneOffset.UTC);

    private final Map<String, Object> state = new ConcurrentHashMap<>();
    private final AgentSessionApi session = session();
    private final ServiceLeadOutFollowUpCoordinator coordinator = coordinator(CLOCK);

    @Test
    void transportContextPreservesMetadataWhileModelProjectionFiltersIt() {
        offer();
        var snapshot = coordinator.snapshot(session).orElseThrow();
        assertThat(Json.write(coordinator.context(snapshot, "好的")))
                .contains("cap.capacity", "好的", "最新容量", "private-decline");
        assertThat(Json.write(IntentHandoff.modelProjection(
                coordinator.context(snapshot, "好的")))).doesNotContain("private-decline");
        assertThat(coordinator.consume(session, snapshot)).isTrue();
        assertThat(coordinator.consume(session, snapshot)).isFalse();
        assertThat(coordinator.snapshot(session)).isEmpty();
    }

    @Test
    void expirationRemovesContextWithoutClassifyingUserReply() {
        offer();
        assertThat(coordinator(Clock.offset(CLOCK, Duration.ofMinutes(5))).snapshot(session)).isEmpty();
        assertThat(state.get(ServiceLeadOutFollowUpCoordinator.STATE_KEY)).isEqualTo("");
    }

    @Test
    void replacementCannotBeConsumedByStaleRecognition() {
        offer();
        var snapshot = coordinator.snapshot(session).orElseThrow();
        coordinator.register(session, "new-task", display(), "new display");
        assertThat(coordinator.consume(session, snapshot)).isFalse();
        assertThat(coordinator.snapshot(session).orElseThrow().sourceTask()).isEqualTo("new-task");
    }

    @Test
    void concurrentConsumersSucceedOnlyOnce() throws Exception {
        offer();
        var snapshot = coordinator.snapshot(session).orElseThrow();
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var results = executor.<Boolean>invokeAll(List.of(() -> coordinator.consume(session, snapshot),
                    () -> coordinator.consume(session, snapshot)));
            assertThat(List.of(results.get(0).get(), results.get(1).get())).containsExactlyInAnyOrder(true, false);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void clearAndDisabledDoNotExposeContext() {
        offer();
        assertThat(ServiceLeadOutFollowUpCoordinator.disabled().snapshot(session)).isEmpty();
        coordinator.clear(session);
        assertThat(coordinator.snapshot(session)).isEmpty();
        ServiceLeadOutFollowUpCoordinator.disabled().register(session, "disabled", display());
        assertThat(coordinator.snapshot(session)).isEmpty();
    }

    @Test
    void malformedOrOversizedStateFailsClosed() {
        state.put(ServiceLeadOutFollowUpCoordinator.STATE_KEY, "{bad}");
        assertThatThrownBy(() -> coordinator.snapshot(session)).isInstanceOf(IllegalArgumentException.class);
        state.put(ServiceLeadOutFollowUpCoordinator.STATE_KEY, "a".repeat(65537));
        assertThatThrownBy(() -> coordinator.snapshot(session)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> coordinator.register(session, "task", display(), "a".repeat(4097)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private void offer() {
        coordinator.register(session, "source-task", display(), "需要查最新容量吗？");
    }

    private ServiceLeadOut display() {
        return new ServiceLeadOut(null, "L2", null, List.of(new ServiceLeadOutItem("cap.capacity", "容量",
                "最新容量", "BUTTON", "LOW", "private-decline", "")));
    }

    private ServiceLeadOutFollowUpCoordinator coordinator(Clock clock) {
        return new ServiceLeadOutFollowUpCoordinator(
                new ServiceLeadOutFollowUpCoordinator.Settings(true, Duration.ofMinutes(5)), clock);
    }

    private AgentSessionApi session() {
        AgentSessionApi value = mock(AgentSessionApi.class);
        when(value.getSessionId()).thenReturn("conversation");
        when(value.getState(anyString())).thenAnswer(call -> state.get(call.getArgument(0)));
        doAnswer(call -> {
            state.putAll(call.getArgument(0));
            return null;
        }).when(value).updateState(anyMap());
        return value;
    }
}
