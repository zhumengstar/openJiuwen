/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

import com.moaagent.agent.interaction.FrontendEventType;
import com.moaagent.agent.interaction.narration.NarrationPlan;
import com.moaagent.agent.interaction.narration.NarrationSettings;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.support.Json;
import com.moaagent.support.RailTestSupport;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Skill 业务展示的去重、隔离及恢复边界；不模拟远端等待。 */
class SkillNarrationTest {
    @Test
    void terminalResultDoesNotReplaySkillProgress() {
        var session = session("execution-terminal");
        var state = SkillSession.load(session).orElseThrow();
        state.setRevision(1);
        state.getResults().put("reserve", Map.of("success", true));
        state.getResultVersions().put("reserve", 1);
        state.save(session);
        var operation = new SkillOperation(SkillOperation.Type.SCRIPT, "预订场地", null, null, null, null,
                "processor.py", Map.of("type", "object", "additionalProperties", false),
                Map.of("type", "object", "additionalProperties", false), Map.of(), false, true, 2);
        assertThat(SkillNarrationContext.awaitingTerminalConfirmation(session, Map.of("reserve", operation)))
                .isTrue();
        try (var progress = new ProgressNarrationCoordinator(context -> {
            throw new AssertionError("终结操作确认轮不应再次播放 Skill 进度");
        }, settings(true))) {
            new SkillNarration(progress, com.moaagent.agent.interaction.narration.NarrationOutput.sessionStream(),
                    Map.of("reserve", operation)).model(session);
            assertThat(session.streams).isEmpty();
        }
    }

    @Test
    void contextContainsOnlyKnownBusinessProgress() {
        var session = session("execution-a");
        var state = SkillSession.load(session).orElseThrow();
        state.setQuery("私有输入与参与者标识");
        state.save(session);
        assertThat(SkillNarrationContext.model(session, Map.of()))
                .containsEntry("action", "prepare").doesNotContainKeys("query", "results", "metadata");
        state.setRevision(1);
        state.getResultVersions().put("recommend", 1);
        state.getResults().put("recommend", Map.of("private", "不展示"));
        state.save(session);
        var operation = operation();
        assertThat(SkillNarrationContext.model(session, Map.of("recommend", operation)))
                .containsEntry("action", "continue").containsEntry("last_operation", "recommend")
                .containsEntry("last_operation_name", "处理申请");
        assertThat(SkillNarrationContext.operation(session, "recommend", operation))
                .containsEntry("operation_display_name", "处理申请").doesNotContainKey("arguments");
    }

    @Test
    void narrationStaysAcrossInternalTurnsButEndsBeforeInteraction() {
        var session = session("execution-a");
        var calls = new AtomicInteger();
        try (var progress = new ProgressNarrationCoordinator(context -> {
            calls.incrementAndGet();
            return Optional.of(NarrationPlan.sentences(List.of("正在为您准备办理。"), Duration.ofSeconds(3), 0));
        }, settings(true))) {
            var narration = new SkillNarration(progress,
                    com.moaagent.agent.interaction.narration.NarrationOutput.sessionStream(), Map.of());
            var rail = new SkillNarrationRail(narration);
            rail.beforeInvoke(AgentCallbackContext.builder().session(session).build());
            rail.beforeToolCall(RailTestSupport.toolCallCtx(session, "read_file", Map.of()));
            rail.beforeModelCall(AgentCallbackContext.builder().session(session).build());
            rail.beforeToolCall(RailTestSupport.toolCallCtx(session, "skill_results", Map.of()));
            rail.beforeModelCall(AgentCallbackContext.builder().session(session).build());
            assertThat(calls.get()).isEqualTo(1);
            rail.beforeToolCall(RailTestSupport.toolCallCtx(session, "ask_user", Map.of()));
            assertThat(RailTestSupport.eventNames(session)).endsWith("think_end");
            int count = session.streams.size();
            await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2))
                    .untilAsserted(() -> assertThat(session.streams).hasSize(count));
            rail.afterInvoke(AgentCallbackContext.builder().session(session).build());
        }
    }

    @Test
    void pendingResumeDoesNotAnnounceNewBusinessBeforeCallback() {
        var session = session("execution-a");
        var state = SkillSession.load(session).orElseThrow();
        state.getPending().put("call", Map.of("operation", "recommend"));
        state.save(session);
        var calls = new AtomicInteger();
        try (var progress = new ProgressNarrationCoordinator(context -> {
            calls.incrementAndGet();
            return Optional.empty();
        }, settings(true))) {
            var narration = new SkillNarration(progress,
                    com.moaagent.agent.interaction.narration.NarrationOutput.sessionStream(), Map.of());
            narration.begin(session);
            assertThat(calls.get()).isZero();
            assertThat(session.streams).isEmpty();
            state.getPending().clear();
            state.save(session);
            session.updateState(Map.of(InterruptConstants.INTERRUPTION_KEY, "pending-question"));
            narration.begin(session);
            assertThat(calls.get()).isZero();
        }
    }

    @Test
    void terminalStateDoesNotRestartModelProgress() {
        var session = session("execution-a");
        var state = SkillSession.load(session).orElseThrow();
        state.setState("CANCELLED");
        state.save(session);
        try (var progress = new ProgressNarrationCoordinator(context -> {
            throw new AssertionError("终态不能再次请求话术");
        }, settings(true))) {
            var narration = new SkillNarration(progress,
                    com.moaagent.agent.interaction.narration.NarrationOutput.sessionStream(), Map.of());
            narration.begin(session);
            narration.model(session);
            assertThat(session.streams).isEmpty();
        }
    }

    @Test
    void disabledProgressDoesNotRestoreOldTextOrSuppressBusinessMessages() {
        var session = session("execution-a");
        try (var progress = new ProgressNarrationCoordinator(context -> {
            throw new AssertionError("关闭后不解析话术");
        }, settings(false))) {
            var narration = new SkillNarration(progress,
                    com.moaagent.agent.interaction.narration.NarrationOutput.sessionStream(), Map.of());
            narration.begin(session);
            narration.model(session);
            narration.operation(session, "read", operation());
            assertThat(session.streams).isEmpty();
            new SkillEvents().emit(AgentCallbackContext.builder().session(session).build(),
                    FrontendEventType.FINAL_ANSWER_CHUNK, Map.of("content", "已收到办理结果。"));
            assertThat(RailTestSupport.eventNames(session)).containsExactly("final_answer_chunk");
        }
    }

    @Test
    void outputFailureDoesNotEscapeIntoBusinessExecution() {
        var session = session("execution-a");
        var events = new SkillEvents((scope, event, payload) -> {
            throw new IllegalStateException("closed");
        });
        assertThatCode(() -> events.emit(AgentCallbackContext.builder().session(session).build(),
                FrontendEventType.FINAL_ANSWER_CHUNK, Map.of("content", "已收到办理结果。")))
                .doesNotThrowAnyException();
    }

    @Test
    void sameConversationSessionsHaveIndependentOutputsAndClosure() {
        var first = session("execution-a");
        var second = session("execution-b");
        try (var progress = new ProgressNarrationCoordinator(context -> Optional.of(NarrationPlan.sentences(
                List.of("正在准备办理。"), Duration.ofSeconds(3), 0)), settings(true))) {
            var output = com.moaagent.agent.interaction.narration.NarrationOutput.sessionStream();
            var a = new SkillNarration(progress, output, Map.of());
            var b = new SkillNarration(progress, output, Map.of());
            a.begin(first);
            b.begin(second);
            a.end(first, "cancelled");
            b.stop(second, "completed");
            assertThat(second.streams).isNotEmpty().allSatisfy(event ->
                    assertThat(Json.object(event.getPayload())).containsOnlyKeys("event", "content"));
            assertThat(first.streams).allSatisfy(event ->
                    assertThat(Json.object(event.getPayload())).containsOnlyKeys("event", "content"));
            b.end(second, "request_finished");
        }
    }

    private static SkillOperation operation() {
        return new SkillOperation(SkillOperation.Type.SCRIPT, "处理申请", null, null, null, null,
                "processor.py", Map.of("type", "object", "additionalProperties", false),
                Map.of("type", "object", "additionalProperties", false), Map.of(), false, false, 2);
    }

    private static NarrationSettings settings(boolean enabled) {
        return new NarrationSettings(enabled, 16, Duration.ofSeconds(10));
    }

    private static RailTestSupport.RecordingSession session(String execution) {
        var session = new RailTestSupport.RecordingSession() {
            private final Map<String, Object> state = new ConcurrentHashMap<>();
            @Override
            public Object getState(String key) {
                return state.get(key);
            }
            @Override
            public void updateState(Map<String, Object> values) {
                state.putAll(values);
            }
        };
        var state = new SkillSession();
        state.setExecutionId(execution);
        state.setParentId("todo");
        state.setTaskDisplayName("场地筛选预订");
        state.setQuery("原请求");
        state.save(session);
        return session;
    }
}
