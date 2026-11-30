/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction.narration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.moaagent.agent.interaction.ThinkingEventRail;
import com.moaagent.support.RailTestSupport;
import com.moaagent.support.RailTestSupport.RecordingSession;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 验证话术时间边界、幂等关闭、请求隔离及黑盒模型展示。
 *
 * @since 0.1.0
 */
class ProgressNarrationCoordinatorTest {
    @Test
    void leadOutWaitIsSilentByDefaultButAllowsBusinessOverride() {
        var context = new NarrationContext("request", "operation", "conversation", NarrationStage.SERVICE_LEAD_OUT,
                Map.of());
        assertThat(new DefaultProgressNarrationProvider(List.of()).resolve(context)).isEmpty();
        var provider = new DefaultProgressNarrationProvider(List.of(input -> Optional.of(plan(0))));
        assertThat(provider.resolve(context)).isPresent();
    }

    private static NarrationPlan plan(int priority) {
        return NarrationPlan.sentences(List.of("片段一。片段二。片段三。"), Duration.ofSeconds(2), priority);
    }

    private static ProgressNarrationCoordinator coordinator(ProgressNarrationProvider provider) {
        return new ProgressNarrationCoordinator(provider, new NarrationSettings(true, 16,
                Duration.ofSeconds(5)));
    }

    @Test
    void earlyCompletionFlushesAllTextBeforeReturning() {
        var session = new RecordingSession();
        try (var progress = coordinator(context -> Optional.of(plan(1)))) {
            synchronized (session) {
                assertThat(progress.call(session, NarrationStage.ROUTING_ANALYSIS, Map.of(), () -> "result"))
                        .isEqualTo("result");
                assertThat(RailTestSupport.eventNames(session)).containsExactly("think_chunk", "think_end");
                assertThat(RailTestSupport.payloadAt(session, 0).get("content"))
                        .isEqualTo("片段一。片段二。片段三。");
            }
            await().during(Duration.ofMillis(1100)).atMost(Duration.ofSeconds(3))
                    .untilAsserted(() -> assertThat(session.streams).hasSize(2));
        }
    }

    @Test
    void partialTextFlushesBeforeRequestEndsAndCannotLeakIntoNextStage() {
        var session = new RecordingSession();
        var plan = NarrationPlan.sentences(List.of("正在核对请求。"), Duration.ofSeconds(4), 1);
        try (var progress = coordinator(context -> Optional.of(plan))) {
            progress.beginRequest(session);
            var scope = progress.start(session, NarrationStage.MODEL_MAIN, Map.of());
            await().pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(2))
                    .until(() -> !session.streams.isEmpty());
            synchronized (session) {
                assertThat(session.streams).hasSize(1);
                scope.close();
                progress.stop(session, "tool_handoff");
                progress.endRequest(session, "request_finished");
                scope.close();
                assertThat(RailTestSupport.eventNames(session))
                        .containsExactly("think_chunk", "think_chunk", "think_end");
                assertThat(RailTestSupport.payloadAt(session, 0).get("content")).isEqualTo("正在");
                assertThat(RailTestSupport.payloadAt(session, 1).get("content")).isEqualTo("核对请求。");
                assertThat(RailTestSupport.payloadAt(session, 2))
                        .containsExactlyInAnyOrderEntriesOf(Map.of("event", "think_end", "content", ""));
            }
            await().during(Duration.ofMillis(1100)).atMost(Duration.ofSeconds(3))
                    .untilAsserted(() -> assertThat(session.streams).hasSize(3));
        }
    }

    @Test
    void completionAndAbortHaveDifferentFlushes() {
        for (String outcome : List.of("completed", "request_finished", "tool_handoff", "budget_exhausted",
                "failed", "cancelled", "superseded", "interrupted_or_failed", "shutdown", "request_expired")) {
            assertOutcomeFlush(outcome);
        }
    }

    private void assertOutcomeFlush(String outcome) {
        var session = new RecordingSession();
        try (var progress = coordinator(context -> Optional.of(plan(1)))) {
            synchronized (session) {
                progress.beginRequest(session);
                var scope = progress.start(session, NarrationStage.MODEL_MAIN, Map.of());
                progress.endRequest(session, outcome);
                scope.close();
                assertFlushForOutcome(session, outcome);
            }
        }
    }

    private void assertFlushForOutcome(RecordingSession session, String outcome) {
        if (List.of("completed", "request_finished", "tool_handoff", "budget_exhausted").contains(outcome)) {
            assertThat(RailTestSupport.eventNames(session)).containsExactly("think_chunk", "think_end");
            assertThat(RailTestSupport.payloadAt(session, 0).get("content")).isEqualTo("片段一。片段二。片段三。");
            return;
        }
        assertThat(session.streams).isEmpty();
    }

    @Test
    void emitsIncrementallyAndClosesBeforeBusinessOutput() {
        var session = new RecordingSession();
        try (var progress = coordinator(context -> Optional.of(plan(1)))) {
            var scope = progress.start(session, NarrationStage.MODEL_MAIN, Map.of("candidate_id", "safe-id"));
            await().atMost(Duration.ofSeconds(2)).until(() -> session.streams.size() >= 2);
            scope.close();
            scope.close();
            assertThat(session.streams.size()).isGreaterThanOrEqualTo(4);
            List<String> names = RailTestSupport.eventNames(session);
            assertThat(names).endsWith("think_end");
            assertThat(names.stream().filter("think_end"::equals)).hasSize(1);
            int size = session.streams.size();
            assertThat(session.streams).allSatisfy(event ->
                    assertThat(RailTestSupport.payloadAt(session, session.streams.indexOf(event)))
                            .containsOnlyKeys("event", "content"));
            await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2))
                    .untilAsserted(() -> assertThat(session.streams).hasSize(size));
        }
    }

    @Test
    void sessionsWithSameConversationRemainIsolated() {
        var first = new RecordingSession();
        var second = new RecordingSession();
        try (var progress = coordinator(context -> Optional.of(plan(1)))) {
            progress.beginRequest(first);
            progress.beginRequest(second);
            progress.start(first, NarrationStage.MODEL_MAIN, Map.of());
            progress.start(second, NarrationStage.MODEL_MAIN, Map.of());
            await().atMost(Duration.ofSeconds(2)).until(() -> !first.streams.isEmpty() && !second.streams.isEmpty());
            progress.endRequest(first, "cancelled");
            assertThat(RailTestSupport.eventNames(first)).endsWith("think_end");
            int firstSize = first.streams.size();
            await().atMost(Duration.ofSeconds(2)).until(() -> second.streams.size() >= 3);
            assertThat(first.streams).hasSize(firstSize);
            assertThat(RailTestSupport.eventNames(second)).doesNotContain("think_end");
            assertThat(RailTestSupport.payloadAt(first, 0).keySet())
                    .containsExactlyInAnyOrder("event", "content");
            assertThat(RailTestSupport.payloadAt(second, 0).keySet())
                    .containsExactlyInAnyOrder("event", "content");
        }
    }

    @Test
    void preemptionDoesNotAllowOldHandleToCloseNewOperation() {
        var session = new RecordingSession();
        try (var progress = coordinator(context -> Optional.of(plan(
                context.stage() == NarrationStage.ROUTING_ANALYSIS ? 1 : 2)))) {
            var old = progress.start(session, NarrationStage.ROUTING_ANALYSIS, Map.of());
            await().atMost(Duration.ofSeconds(2)).until(() -> !session.streams.isEmpty());
            var current = progress.start(session, NarrationStage.ROUTING_ARBITRATION, Map.of());
            old.close();
            await().atMost(Duration.ofSeconds(2)).until(() -> RailTestSupport.eventNames(session).size() >= 3);
            progress.start(session, NarrationStage.ROUTING_ANALYSIS, Map.of()).close();
            current.close();
            assertThat(RailTestSupport.eventNames(session).stream().filter("think_end"::equals)).hasSize(2);
            assertThat(session.streams).allSatisfy(event ->
                    assertThat(RailTestSupport.payloadAt(session, session.streams.indexOf(event)))
                            .containsOnlyKeys("event", "content"));
        }
    }

    @Test
    void budgetEndsExhaustedTextWithoutRepeatingIt() {
        var session = new RecordingSession();
        var plan = NarrationPlan.sentences(List.of("等。"), Duration.ofMillis(150), 1);
        try (var progress = coordinator(context -> Optional.of(plan))) {
            progress.start(session, NarrationStage.SCRIPT_RESULT, Map.of("execution_id", "execution"));
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                    assertThat(RailTestSupport.eventNames(session)).containsExactly("think_chunk", "think_end"));
            assertThat(session.streams).allSatisfy(event ->
                    assertThat(RailTestSupport.payloadAt(session, session.streams.indexOf(event)))
                            .containsOnlyKeys("event", "content"));
        }
    }

    @Test
    void budgetExpiryFlushesPendingTextBeforeEnd() {
        var session = new RecordingSession();
        var plan = NarrationPlan.sentences(List.of("正在核对请求。"), Duration.ofMillis(150), 1);
        try (var progress = coordinator(context -> Optional.of(plan))) {
            progress.start(session, NarrationStage.MODEL_MAIN, Map.of());
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                    assertThat(RailTestSupport.eventNames(session)).endsWith("think_end"));
            assertThat(session.streams.stream().map(event ->
                    String.valueOf(RailTestSupport.mapValue(event.getPayload()).get("content"))))
                    .containsExactly("正在", "核对请求。", "");
            assertThat(RailTestSupport.payloadAt(session, 2))
                    .containsExactlyInAnyOrderEntriesOf(Map.of("event", "think_end", "content", ""));
        }
    }

    @Test
    void providerAndOutputFailuresCannotFailBusiness() {
        List<ProgressNarrationProvider> failures = List.of(context -> {
            throw new IllegalArgumentException("PRIVATE");
        }, context -> {
            throw new UnsupportedOperationException("PRIVATE");
        }, context -> null, context -> Optional.empty());
        for (var provider : failures) {
            try (var progress = coordinator(provider)) {
                assertThat(progress.call(new RecordingSession(), NarrationStage.MODEL_MAIN, Map.of(), () -> "ok"))
                        .isEqualTo("ok");
            }
        }
        AtomicInteger writes = new AtomicInteger();
        var broken = new RecordingSession() {
            @Override
            public void writeStream(Object event) {
                writes.incrementAndGet();
                throw new UnsupportedOperationException("PRIVATE");
            }
        };
        try (var progress = coordinator(context -> Optional.of(plan(1)))) {
            var scope = progress.start(broken, NarrationStage.MODEL_MAIN, Map.of());
            await().atMost(Duration.ofSeconds(2)).until(() -> writes.get() > 0);
            scope.close();
            assertThat(progress.call(broken, NarrationStage.MODEL_MAIN, Map.of(), () -> "ok")).isEqualTo("ok");
        }
    }

    @Test
    void failureClosesStartedNarrationAndPreservesOriginalException() {
        var session = new RecordingSession();
        var failure = new IllegalStateException("business");
        try (var progress = coordinator(context -> Optional.of(plan(1)))) {
            assertThatThrownBy(() -> progress.call(session, NarrationStage.CONDITION_EVALUATE, Map.of(), () -> {
                await().atMost(Duration.ofSeconds(2)).until(() -> !session.streams.isEmpty());
                throw failure;
            })).isSameAs(failure);
            assertThat(RailTestSupport.eventNames(session)).endsWith("think_end");
            var last = RailTestSupport.payloadAt(session, session.streams.size() - 1);
            assertThat(last).containsExactlyInAnyOrderEntriesOf(Map.of("event", "think_end", "content", ""));
        }
    }

    @Test
    void requestCapacityAndExpiryAreBounded() {
        var first = new RecordingSession();
        var second = new RecordingSession();
        AtomicInteger resolved = new AtomicInteger();
        try (var progress = new ProgressNarrationCoordinator(context -> {
            resolved.incrementAndGet();
            return Optional.of(plan(1));
        }, new NarrationSettings(true, 1, Duration.ofMillis(250)))) {
            progress.beginRequest(first);
            progress.start(first, NarrationStage.MODEL_MAIN, Map.of());
            progress.start(second, NarrationStage.MODEL_MAIN, Map.of());
            assertThat(resolved).hasValue(1);
            await().atMost(Duration.ofSeconds(2)).until(() -> RailTestSupport.eventNames(first).contains("think_end"));
            progress.start(second, NarrationStage.MODEL_MAIN, Map.of());
            assertThat(resolved).hasValue(2);
        }
    }

    @Test
    void railsCloseBeforeToolsAndNeverReplayInternalReasoning() {
        var session = new RecordingSession();
        try (var progress = coordinator(context -> Optional.of(plan(1)))) {
            var rail = new ProgressNarrationRail(progress, NarrationStage.MODEL_MAIN);
            rail.beforeInvoke(RailTestSupport.plainCtx(session));
            rail.beforeModelCall(RailTestSupport.plainCtx(session));
            await().atMost(Duration.ofSeconds(2)).until(() -> !session.streams.isEmpty());
            rail.beforeToolCall(RailTestSupport.plainCtx(session));
            rail.onToolException(RailTestSupport.plainCtx(session));
            rail.afterInvoke(RailTestSupport.plainCtx(session));
            assertThat(RailTestSupport.eventNames(session)).endsWith("think_end");
            var message = new AssistantMessage("公开答案");
            message.setReasoningContent("PRIVATE_REASONING");
            message.setFinishReason("stop");
            new ThinkingEventRail(true).afterModelCall(RailTestSupport.modelCallCtx(session, message));
            assertThat(RailTestSupport.eventNames(session)).endsWith("think_end", "final_answer_chunk");
            assertThat(session.streams.stream().map(event -> event.getPayload()).toList().toString())
                    .doesNotContain("PRIVATE_REASONING");
        }
    }

    @Test
    void disabledModeDoesNotCallProvider() {
        try (var progress = new ProgressNarrationCoordinator(context -> {
            throw new AssertionError("disabled");
        }, new NarrationSettings(false, 1, Duration.ofSeconds(1)))) {
            assertThat(progress.call(new RecordingSession(), NarrationStage.MODEL_MAIN, Map.of(), () -> "ok"))
                    .isEqualTo("ok");
        }
    }
}
