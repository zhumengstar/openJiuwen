/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.planning;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.interaction.ThinkingEventRail;
import com.moaagent.agent.interaction.narration.NarrationPlan;
import com.moaagent.agent.interaction.narration.NarrationSettings;
import com.moaagent.agent.interaction.narration.NarrationStage;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.interaction.narration.ProgressNarrationRail;
import com.moaagent.support.RailTestSupport;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 验证规划展示上下文只暴露安全的任务和能力名称。
 *
 * @since 0.1.0
 */
class PlanningNarrationContextTest {
    @Test
    void contextUsesOnlyCurrentTaskAndAssetNameWithoutQueryOrResults() {
        StagePlan plan = new StagePlan();
        plan.setPhase(StagePlan.Phase.BINDING);
        plan.setRevision(2);
        var first = todo("first", StagePlan.Status.BOUND);
        var next = todo("second", StagePlan.Status.DRAFT);
        next.setQuery("分配给李四，参与者标识member-0042，时长500分钟");
        next.setResult("PRIVATE_RESULT");
        plan.setTodos(List.of(first, next));
        var session = new StateSession();
        StagePlanningRail.save(session, plan);
        assertThat(PlanningNarrationContext.model(session))
                .containsEntry("todo_id", "second").containsEntry("task_index", "2")
                .containsEntry("task_count", "2").containsEntry("plan_revision", "2")
                .containsEntry("plan_phase", "BINDING").doesNotContainKey("task_display_name");
        assertThat(PlanningNarrationContext.model(session).toString())
                .doesNotContain("李四", "member-0042", "PRIVATE_RESULT");
        next.setCandidates(List.of(card("first-card", "服务一"), card("second-card", "服务二")));
        assertThat(PlanningNarrationContext.operation(plan, next, "select")).doesNotContainKey("candidate_name");
        next.setCandidates(List.of(card("first-card", "查询\n工作区\t容量")));
        assertThat(PlanningNarrationContext.operation(plan, next, "select"))
                .containsEntry("task_display_name", "查询 工作区 容量");
        next.setBinding(card("bound", "方案".repeat(40)));
        String name = PlanningNarrationContext.operation(plan, next, "start").get("task_display_name");
        assertThat(name.codePointCount(0, name.length())).isEqualTo(49);
        assertThat(name).endsWith("…");
    }

    @Test
    void modelWaitIsDeduplicatedPerTaskPhaseAndRequest() {
        var session = new StateSession();
        StagePlan plan = new StagePlan();
        plan.setPhase(StagePlan.Phase.BINDING);
        plan.setTodos(List.of(todo("first", StagePlan.Status.DRAFT), todo("second", StagePlan.Status.DRAFT)));
        StagePlanningRail.save(session, plan);
        try (var progress = new ProgressNarrationCoordinator(context -> Optional.of(NarrationPlan.sentences(
                List.of("等。"), Duration.ofSeconds(2), 1)),
                new NarrationSettings(true, 8, Duration.ofSeconds(5)))) {
            var rail = new ProgressNarrationRail(progress, NarrationStage.MODEL_MAIN, PlanningNarrationContext::model);
            var ctx = RailTestSupport.plainCtx(session);
            rail.beforeInvoke(ctx);
            rail.beforeModelCall(ctx);
            rail.afterModelCall(ctx);
            rail.beforeModelCall(ctx);
            rail.afterModelCall(ctx);
            assertThat(RailTestSupport.eventNames(session)).containsExactly("think_chunk", "think_end");
            plan.getTodos().get(0).setStatus(StagePlan.Status.BOUND);
            StagePlanningRail.save(session, plan);
            rail.beforeModelCall(ctx);
            rail.afterModelCall(ctx);
            assertThat(session.streams).hasSize(4);
            assertThat(RailTestSupport.payloadAt(session, 2))
                    .containsExactlyInAnyOrderEntriesOf(Map.of("event", "think_chunk", "content", "等。"));
            rail.afterInvoke(ctx);
            rail.beforeInvoke(ctx);
            rail.beforeModelCall(ctx);
            rail.afterModelCall(ctx);
            rail.afterInvoke(ctx);
            assertThat(session.streams).hasSize(6);
        }
    }

    @Test
    void forcedCompletionDoesNotStartModelNarrationOrConsumeResult() {
        var session = new StateSession();
        var result = Map.<String, Object>of("result_type", "answer", "output", "已办理完成");
        try (var progress = new ProgressNarrationCoordinator(context -> {
            throw new AssertionError("强制结束后不应解析模型等待话术");
        }, new NarrationSettings(true, 8, Duration.ofSeconds(5)))) {
            var rail = new ProgressNarrationRail(progress, NarrationStage.MODEL_MAIN, scope -> {
                throw new AssertionError("强制结束后不应读取展示上下文");
            });
            var ctx = RailTestSupport.plainCtx(session);
            rail.beforeInvoke(ctx);
            ctx.requestForceFinish(result);
            rail.beforeModelCall(ctx);
            rail.afterModelCall(ctx);
            rail.afterInvoke(ctx);
            assertThat(session.streams).isEmpty();
            assertThat(ctx.consumeForceFinish().getResult()).isEqualTo(result);
        }
    }

    @Test
    void completedSlowPlanStillNarratesRealSummaryModelCall() {
        var session = new StateSession();
        var plan = new StagePlan();
        plan.setPhase(StagePlan.Phase.COMPLETED);
        StagePlanningRail.save(session, plan);
        try (var progress = new ProgressNarrationCoordinator(context -> Optional.of(NarrationPlan.sentences(
                List.of("正在整理本次处理情况。"), Duration.ofSeconds(2), 1)),
                new NarrationSettings(true, 8, Duration.ofSeconds(5)))) {
            var rail = new ProgressNarrationRail(progress, NarrationStage.MODEL_MAIN, PlanningNarrationContext::model);
            var ctx = RailTestSupport.plainCtx(session);
            rail.beforeInvoke(ctx);
            synchronized (session) {
                rail.beforeModelCall(ctx);
                rail.afterModelCall(ctx);
            }
            rail.afterInvoke(ctx);
            assertThat(RailTestSupport.eventNames(session)).containsExactly("think_chunk", "think_end");
            assertThat(RailTestSupport.payloadAt(session, 0).get("content")).isEqualTo("正在整理本次处理情况。");
            assertThat(ctx.hasForceFinishRequest()).isFalse();
        }
    }

    @Test
    void disabledModeDoesNotReadPlanningContext() {
        try (var progress = ProgressNarrationCoordinator.disabled()) {
            new ProgressNarrationRail(progress, NarrationStage.MODEL_MAIN, session -> {
                throw new AssertionError("disabled narration must not read context");
            }).beforeModelCall(RailTestSupport.plainCtx(new StateSession()));
        }
    }

    @Test
    void enabledModeNeverReplaysLegacyToolProgress() {
        var session = new StateSession();
        for (String tool : StagePlanningRail.TOOLS) {
            var message = new AssistantMessage("PRIVATE_CONTENT");
            message.setReasoningContent("PRIVATE_REASONING");
            message.setFinishReason("tool_calls");
            message.setToolCalls(List.of(ToolCall.builder().id(tool).name(tool).arguments("{}").build()));
            new ThinkingEventRail(true).afterModelCall(RailTestSupport.modelCallCtx(session, message));
        }
        assertThat(session.streams).isEmpty();
    }

    private static StagePlan.Todo todo(String id, StagePlan.Status status) {
        var todo = new StagePlan.Todo();
        todo.setId(id);
        todo.setStatus(status);
        return todo;
    }

    private static CandidateCard card(String id, String name) {
        return new CandidateCard(id, name, "", List.of(), List.of(), "adapter", "intent", CandidateCard.Risk.LOW, null);
    }

    private static final class StateSession extends RailTestSupport.RecordingSession {
        private final Map<String, Object> state = new ConcurrentHashMap<>();

        @Override
        public Object getState(String key) {
            return state.get(key);
        }

        @Override
        public void updateState(Map<String, Object> values) {
            state.putAll(values);
        }
    }
}
