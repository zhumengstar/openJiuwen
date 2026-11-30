/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.planning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.CapabilityDiscovery;
import com.moaagent.agent.execution.ExecutionEngine;
import com.moaagent.agent.execution.ExecutionResources;
import com.moaagent.agent.execution.OperationCompletion;
import com.moaagent.agent.execution.OperationCompletionContext;
import com.moaagent.agent.interaction.narration.NarrationContext;
import com.moaagent.agent.interaction.narration.NarrationPlan;
import com.moaagent.agent.interaction.narration.NarrationSettings;
import com.moaagent.agent.interaction.narration.NarrationStage;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.planning.StagePlan.Phase;
import com.moaagent.agent.planning.StagePlan.Status;
import com.moaagent.agent.planning.condition.ConditionDecision;
import com.moaagent.agent.planning.condition.ConditionEvaluationRequest;
import com.moaagent.agent.routing.selection.CandidateChoices;
import com.moaagent.agent.support.Json;
import com.moaagent.support.RailTestSupport;
import com.moaagent.support.TestInputs;
import com.moaagent.support.TestSession;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.interrupt.AskUserRail.AskUserRequest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 验证 StagePlanningRail 的行为及回归场景。
 *
 * @since 0.1.0
 */
class StagePlanningRailTest {
    @TempDir
    Path temporary;
    private final MemorySession session = new MemorySession("stage-test");
    private final AtomicInteger prepared = new AtomicInteger();
    private StagePlanningRail rail;
    private final List<OperationCompletion> completions = new java.util.ArrayList<>();
    private boolean resourceFailure;
    private final AtomicInteger conditionCalls = new AtomicInteger();
    private final AtomicReference<ConditionEvaluationRequest> conditionRequest = new AtomicReference<>();
    private ConditionDecision conditionDecision = new ConditionDecision(
            ConditionDecision.Action.PROCEED, "条件成立");

    @BeforeEach
    void setup() {
        setup(ProgressNarrationCoordinator.disabled());
    }

    private void setup(ProgressNarrationCoordinator progress) {
        CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        rail = new StagePlanningRail(CapabilityDiscovery.catalog(pack),
                new ExecutionEngine(new ExecutionResources(temporary) {
                    @Override
                    public Map<String, Object> prepare(CandidateCard candidate) throws IOException {
                        prepared.incrementAndGet();
                        if (resourceFailure) {
                            throw new IOException("download failed");
                        }
                        return Map.of("format", "zip", "sha256", "test-digest", "archive_base64", "all-bytes");
                    }
                }), new StagePlanningRail.Services(
                (request, currentSession) -> {
                    conditionCalls.incrementAndGet();
                    conditionRequest.set(request);
                    return conditionDecision;
                }, progress, com.moaagent.agent.leadout.ServiceLeadOutCoordinator.disabled(),
                List.of((completion, context) -> {
                    throw new IllegalStateException("unavailable");
                }, (completion, context) -> {
                    assertThat(state().getTodos()).anyMatch(todo -> todo.getId().equals(completion.identity().todoId())
                            && todo.getStatus().name().equals(completion.result().status().name()));
                    completions.add(completion);
                })));
    }

    @Test
    void narrationDistinguishesBindingTasksAndDoesNotReplayReceipts() {
        List<NarrationContext> observed = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (var progress = narration(observed)) {
            setup(progress);
            progress.beginRequest(session);
            readyConditionalAssign();
            call("assign-bind", "stage_bind_next", "{}", null);
            assertThat(observed.stream().filter(item -> item.stage() == NarrationStage.TASK_BINDING)
                    .map(item -> item.attributes().get("task_index")).toList()).containsExactly("1", "2");
            assertThat(observed).noneMatch(item -> item.stage() == NarrationStage.TASK_DISPATCH);
            interrupt("condition-confirm", "stage_finalize", null);
            assertThat(observed).noneMatch(item -> item.stage() == NarrationStage.TASK_DISPATCH);
            call("condition-confirm", "stage_finalize", "{}", "确认执行");
            interrupt("capacity-exec", "stage_execute_next", null);
            int beforeAnswer = observed.size();
            call("capacity-exec", "stage_execute_next", "{}", capacityResult("12000.00"));
            assertThat(observed).hasSize(beforeAnswer);
            interrupt("assign-exec", "stage_execute_next", null);
            assertThat(observed.stream().map(NarrationContext::stage).toList()).containsSubsequence(
                    NarrationStage.TASK_DISPATCH, NarrationStage.CONDITION_EVALUATE, NarrationStage.TASK_DISPATCH);
            assertThat(observed.stream().filter(item -> item.stage() == NarrationStage.TASK_DISPATCH)
                    .map(item -> item.attributes().get("task_display_name")).toList())
                    .containsExactly("查询工作区容量", "分配工时");
            progress.endRequest(session, "request_finished");
        }
    }

    @Test
    void skippedConditionNeverAnnouncesDispatch() {
        List<NarrationContext> observed = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (var progress = narration(observed)) {
            setup(progress);
            progress.beginRequest(session);
            conditionDecision = new ConditionDecision(ConditionDecision.Action.SKIP, "条件不满足");
            readyConditionalAssign();
            interrupt("condition-confirm", "stage_finalize", null);
            call("condition-confirm", "stage_finalize", "{}", "确认执行");
            interrupt("capacity-exec", "stage_execute_next", null);
            call("capacity-exec", "stage_execute_next", "{}", capacityResult("100.00"));
            call("assign-exec", "stage_execute_next", "{}", null);
            assertThat(observed.stream().filter(item -> item.stage() == NarrationStage.TASK_DISPATCH)
                    .map(item -> item.attributes().get("task_index")).toList()).containsExactly("1");
            assertThat(state().getTodos().get(1).getStatus()).isEqualTo(Status.SKIPPED);
            progress.endRequest(session, "request_finished");
        }
    }

    @Test
    void preparationFailureDoesNotAnnounceDispatchAndDiscoveryIsCovered() {
        List<NarrationContext> observed = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (var progress = narration(observed)) {
            setup(progress);
            progress.beginRequest(session);
            readyTwoTasks();
            assertThat(observed).anyMatch(item -> item.stage() == NarrationStage.CAPABILITY_DISCOVERY);
            resourceFailure = true;
            call("execute", "stage_execute_next", "{}", null);
            assertThat(state().getPhase()).isEqualTo(Phase.FAILED);
            assertThat(observed).noneMatch(item -> item.stage() == NarrationStage.TASK_DISPATCH);
            progress.endRequest(session, "request_finished");
        }
    }

    private static ProgressNarrationCoordinator narration(List<NarrationContext> observed) {
        return new ProgressNarrationCoordinator(context -> {
            observed.add(context);
            return java.util.Optional.of(NarrationPlan.sentences(List.of("等。"), java.time.Duration.ofSeconds(2), 1));
        }, new NarrationSettings(true, 8, java.time.Duration.ofSeconds(5)));
    }

    @Test
    void encapsulatedPlanReadsExistingCheckpointShape() {
        session.updateState(Map.of(StagePlanningRail.STATE_KEY, """
                {"phase":"EXECUTING","revision":2,"formal":true,"fast":false,"request":"test",
                 "pendingCall":"call-1","pendingTool":"stage_execute_next",
                 "todos":[{"id":"v2-todo-1","key":"first","query":"test","risk":"LOW","status":"RUNNING"}]}
                """));
        StagePlan restored = StagePlanningRail.load(session);
        assertThat(restored.getPhase()).isEqualTo(Phase.EXECUTING);
        assertThat(restored.getRevision()).isEqualTo(2);
        assertThat(restored.getFormal()).isTrue();
        assertThat(restored.getTodos().get(0).getStatus()).isEqualTo(Status.RUNNING);
        StagePlanningRail.save(session, restored);
        Map<String, Object> persisted = Json.object(session.getState(StagePlanningRail.STATE_KEY));
        assertThat(persisted).containsOnlyKeys("phase", "revision", "formal", "fast", "request", "recalled",
                "pendingCall", "pendingTool", "todos", "receipts");
        assertThat(Json.write(StagePlanningRail.load(session).snapshot())).isEqualTo(Json.write(restored.snapshot()));
    }

    @Test
    void bindingAndConfirmationSurviveCheckpointSerializer() {
        var serializer = new com.openjiuwen.core.graph.store.Serializer.JavaSerializer();
        plan("查容量", "取消500分钟的预约");
        call("bind-1", "stage_bind_next", "{}", null);
        var binding = interrupt("bind-2", "stage_bind_next", null).getRequest();
        var restoredBinding = org.junit.jupiter.api.Assertions.assertInstanceOf(
                AskUserRequest.class,
                serializer.loadsTyped(serializer.dumpsTyped(binding)));
        assertThat(restoredBinding.getExtraFields()).isEqualTo(binding.getExtraFields());
        assertThat(restoredBinding.getQuestions()).isEqualTo(
                org.junit.jupiter.api.Assertions.assertInstanceOf(
                        AskUserRequest.class, binding).getQuestions());
        call("bind-2", "stage_bind_next", "{}", "cap.conference.cancel");
        var confirmation = interrupt("confirm", "stage_finalize", null).getRequest();
        var restoredConfirmation = org.junit.jupiter.api.Assertions.assertInstanceOf(
                AskUserRequest.class,
                serializer.loadsTyped(serializer.dumpsTyped(confirmation)));
        assertThat(restoredConfirmation.getExtraFields()).isEqualTo(confirmation.getExtraFields());
        assertThat(restoredConfirmation.getMessage()).isEqualTo(confirmation.getMessage());
        assertThat(restoredConfirmation.getExtraFields()).doesNotContainKey("plan");
        call("confirm", "stage_finalize", "{}", "确认执行");
        assertThat(state().getPhase()).isEqualTo(Phase.READY);
    }

    @Test
    void bindsAllThenConfirmsWholePlanAndExecutesFrozenStrategies() {
        plan("查容量", "取消500分钟的预约");
        call("bind-1", "stage_bind_next", "{}", null);
        assertThat(state().getTodos().get(0).getStatus()).isEqualTo(Status.BOUND);
        ToolInterruptException binding = interrupt("bind-2", "stage_bind_next", null);
        assertThat(binding.getRequest().getMessage()).contains("1. 现场会议取消", "2. 活动取消").doesNotContain("cap.");
        assertThat(prepared).hasValue(0);
        assertThat(state().getFormal()).isFalse();
        assertThat(call("early", "stage_execute_next", "{}", null)).contains("先完成当前中断");
        call("bind-2", "stage_bind_next", "{}", "cap.conference.cancel");
        assertThat(state().getPhase()).isEqualTo(Phase.BOUND);
        assertThat(state().getTodos().get(1).getBinding().intent()).isEqualTo("现场会议取消");
        assertThat(state().getTodos().get(1).getRisk()).isEqualTo(CandidateCard.Risk.HIGH);
        ToolInterruptException confirmation = interrupt("confirm", "stage_finalize", null);
        assertThat(confirmation.getRequest().getMessage()).contains("查容量", "取消500分钟的预约", "HIGH", "versatile-workspace");
        assertThat(prepared).hasValue(0);
        assertThat(state().getFormal()).isFalse();
        call("confirm", "stage_finalize", "{}", "确认执行");
        assertThat(state().getPhase()).isEqualTo(Phase.READY);
        assertThat(state().getFormal()).isTrue();
        ToolInterruptException execution = interrupt("exec-1", "stage_execute_next", null);
        assertThat(execution.getRequest().getExtraFields()).containsEntry("_interrupt_kind", "a2a_delegate")
                .containsEntry("agentName", "versatile-workspace");
        assertThat(Json.object(execution.getRequest().getMessage()))
                .containsOnlyKeys("query", "intent", "idempotencyKey")
                .containsEntry("intent", "查询工作区容量");
        assertThat(prepared).hasValue(1);
        call("exec-1", "stage_execute_next", "{}", "容量10000单位");
        interrupt("exec-2", "stage_execute_next", null);
        call("exec-2", "stage_execute_next", "{}", "取消成功");
        assertThat(state().getPhase()).isEqualTo(Phase.COMPLETED);
        assertThat(state().getTodos()).extracting(todo -> todo.getQuery()).containsExactly("查容量", "取消500分钟的预约");
        assertThat(state().getTodos()).allMatch(todo -> todo.getStatus() == Status.SUCCEEDED);
        assertThat(prepared).hasValue(2);
    }

    @Test
    void lowRiskCommitsWithoutHumanConfirmationButNotBeforeAllBound() {
        plan("查容量", "查天气");
        assertThat(call("early", "stage_execute_next", "{}", "确认执行")).contains("尚未批准");
        call("bind-1", "stage_bind_next", "{}", null);
        assertThat(call("final-early", "stage_finalize", "{}", null)).contains("先逐项完成");
        call("bind-2", "stage_bind_next", "{}", null);
        call("final", "stage_finalize", "{}", null);
        assertThat(state().getPhase()).isEqualTo(Phase.READY);
        assertThat(prepared).hasValue(0);
    }

    @Test
    void a2aEnvelopeResumesSelectionAndConfirmation() {
        plan("取消");
        interrupt("bind", "stage_bind_next", null);
        call("bind", "stage_bind_next", "{}", Json.write(Map.of("query", "1", "intent", "")));
        assertThat(state().getTodos().get(0).getBinding().id()).isEqualTo("cap.conference.cancel");
        interrupt("confirm", "stage_finalize", null);
        assertThat(state().getPhase()).isEqualTo(Phase.CONFIRMING);
        call("confirm", "stage_finalize", "{}", Json.write(Map.of("query", "确认", "intent", "")));
        assertThat(state().getPhase()).isEqualTo(Phase.READY);
        assertThat(state().getFormal()).isTrue();
        assertThat(prepared).hasValue(0);
        interrupt("execute", "stage_execute_next", null);
        String result = Json.write(Map.of("query", "业务结果字段", "intent", "业务意图", "success", true));
        call("execute", "stage_execute_next", "{}", result);
        assertThat(state().getPhase()).isEqualTo(Phase.COMPLETED);
        assertThat(state().getTodos().get(0).getResult()).isEqualTo(result);
        assertThat(prepared).hasValue(1);
    }

    @Test
    void a2aEnvelopeRejectionStopsHighRiskPlan() {
        plan("分配工时100分钟");
        call("bind", "stage_bind_next", "{}", null);
        interrupt("confirm", "stage_finalize", null);
        call("confirm", "stage_finalize", "{}", Json.write(Map.of("query", "拒绝", "intent", "")));
        assertThat(state().getPhase()).isEqualTo(Phase.REJECTED);
        assertThat(state().getFormal()).isFalse();
        assertThat(prepared).hasValue(0);
    }

    @Test
    void a2aEnvelopeCannotAuthorizeUsingIntentOrPartialApprovalText() {
        plan("分配工时100分钟");
        call("bind", "stage_bind_next", "{}", null);
        interrupt("confirm", "stage_finalize", null);
        interrupt("confirm", "stage_finalize", Json.write(Map.of("query", "确认但改成200分钟", "intent", "确认")));
        interrupt("confirm", "stage_finalize", Json.write(Map.of("intent", "确认")));
        interrupt("confirm", "stage_finalize", Json.write(Map.of("query", true, "intent", "确认")));
        assertThat(state().getPhase()).isEqualTo(Phase.CONFIRMING);
        assertThat(state().getFormal()).isFalse();
        assertThat(prepared).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"确认", "确认执行", "确定", "是", "好", "好的", "同意", "ok", "OK", "Ok", "yes", " YES "})
    void explicitApprovalAliasesApproveFrozenPlan(String response) {
        plan("查容量", "取消500分钟的预约");
        call("bind-1", "stage_bind_next", "{}", null);
        interrupt("bind-2", "stage_bind_next", null);
        call("bind-2", "stage_bind_next", "{}", "cap.conference.cancel");
        var question = interrupt("confirm", "stage_finalize", null);
        assertThat(question.getRequest().getMessage()).contains("请回复“确认”或“拒绝”。").doesNotContain("好的",
                "ok");
        assertThat(state().getFormal()).isFalse();
        call("confirm", "stage_finalize", "{}", response);
        assertThat(state().getPhase()).isEqualTo(Phase.READY);
        assertThat(state().getFormal()).isTrue();
        assertThat(prepared).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"不好", "不要确认执行", "确认执行吗", "好的但改成200分钟", "ok?", "not ok", ""})
    void ambiguousRepliesKeepPlanAwaitingConfirmation(String response) {
        plan("查容量", "取消500分钟的预约");
        call("bind-1", "stage_bind_next", "{}", null);
        interrupt("bind-2", "stage_bind_next", null);
        call("bind-2", "stage_bind_next", "{}", "cap.conference.cancel");
        interrupt("confirm", "stage_finalize", null);
        interrupt("confirm", "stage_finalize", response);
        assertThat(state().getPhase()).isEqualTo(Phase.CONFIRMING);
        assertThat(state().getFormal()).isFalse();
        assertThat(prepared).hasValue(0);
    }

    @Test
    void invalidSelectionReasksAndCannotSelectOutsideRecallSet() {
        plan("取消");
        interrupt("bind", "stage_bind_next", null);
        interrupt("bind", "stage_bind_next", "cap.weather.query");
        interrupt("bind", "stage_bind_next", "0");
        interrupt("bind", "stage_bind_next", "99");
        interrupt("bind", "stage_bind_next", "取消");
        assertThat(state().getTodos().get(0).getBinding()).isNull();
        call("bind", "stage_bind_next", "{}", Map.of("answer", "cap.event.cancel"));
        assertThat(state().getTodos().get(0).getBinding().id()).isEqualTo("cap.event.cancel");
    }

    @Test
    void repeatedAmbiguitiesBindStrictlyInTodoOrder() {
        plan("取消100分钟的预约", "取消200分钟的预约");
        interrupt("bind-1", "stage_bind_next", null);
        call("bind-1", "stage_bind_next", "{}", "cap.event.cancel");
        ToolInterruptException second = interrupt("bind-2", "stage_bind_next", null);
        assertThat(second.getRequest().getMessage()).contains("取消200分钟的预约");
        assertThat(state().getTodos().get(1).getBinding()).isNull();
        call("bind-2", "stage_bind_next", "{}", "cap.conference.cancel");
        assertThat(state().getPhase()).isEqualTo(Phase.BOUND);
        assertThat(prepared).hasValue(0);
    }

    @Test
    void invalidApprovalReasksAndRejectionNeverExecutes() {
        plan("分配工时100分钟");
        call("bind", "stage_bind_next", "{}", null);
        interrupt("confirm", "stage_finalize", null);
        interrupt("confirm", "stage_finalize", "随便");
        call("confirm", "stage_finalize", "{}", "拒绝");
        assertThat(state().getPhase()).isEqualTo(Phase.REJECTED);
        assertThat(state().getFormal()).isFalse();
        assertThat(call("exec", "stage_execute_next", "{}", null)).contains("禁止执行");
        assertThat(prepared).hasValue(0);
    }

    @Test
    void modelCannotForgeSelectionOrApprovalInToolArguments() {
        plan("取消");
        assertThat(call("forged", "stage_bind_next", "{\"answer\":\"cap.event.cancel\"}", null))
                .contains("不接受执行参数");
        interrupt("bind", "stage_bind_next", null);
        call("bind", "stage_bind_next", "{}", "cap.event.cancel");
        assertThat(call("forged-confirm", "stage_finalize", "{\"approved\":true}", null))
                .contains("不接受执行参数");
        interrupt("confirm", "stage_finalize", "确认执行");
        assertThat(state().getPhase()).isEqualTo(Phase.CONFIRMING);
    }

    @Test
    void planningRequiresOriginalQueryBeforeDecomposition() {
        assertThat(call("uninitialized", "stage_plan", """
                {
                  "tasks": [
                    {
                      "query": "查容量",
                      "candidate_ids": [
                        "cap.workspace.capacity.query"
                      ]
                    }
                  ]
                }
                """, null))
                .contains("用户原始 query");
        assertThat(state().getTodos()).isEmpty();
        assertThat(state().getRequest()).isEmpty();
    }

    @Test
    void planningRetryAndAmbiguousBindingReuseOriginalRecallSnapshot() {
        CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        List<String> recalledQueries = new java.util.ArrayList<>();
        rail = new StagePlanningRail(pack, (input, candidates) -> {
            recalledQueries.add(input.query());
            return CapabilityDiscovery.catalog(pack).recall(input, candidates);
        }, new ExecutionEngine(new ExecutionResources(temporary)));
        String query = "先查容量再取消";
        rail.beginRequest(session, query);
        assertUnmatchedPlanPreservesSnapshot();
        assertThat(call("corrected-plan", "stage_plan",
                """
                {
                  "tasks": [
                    {
                      "query": "查容量",
                      "candidate_ids": [
                        "cap.workspace.capacity.query"
                      ]
                    },
                    {
                      "query": "取消",
                      "candidate_ids": [
                        "cap.conference.cancel",
                        "cap.event.cancel"
                      ]
                    }
                  ]
                }
                """, null))
                .doesNotContain("error");
        assertThat(state().getTodos()).hasSize(2).allSatisfy(todo -> assertThat(todo.getCandidates()).isNotEmpty());
        assertThat(state().getTodos().get(1).getCandidates()).hasSize(2);
        assertThat(call("bind-capacity", "stage_bind_next", "{}", null)).doesNotContain("error");
        interrupt("bind-cancel", "stage_bind_next", null);
        assertThat(state().getTodos().get(1).getBinding()).isNull();
        assertThat(state().getFormal()).isFalse();
        call("bind-cancel", "stage_bind_next", "{}", "1");
        assertThat(state().getPhase()).isEqualTo(Phase.BOUND);
        assertThat(state().getTodos()).extracting(StagePlan.Todo::getQuery).containsExactly("查容量", "取消");
        assertThat(recalledQueries).containsExactly(query);
    }

    private void assertUnmatchedPlanPreservesSnapshot() {
        String before = Json.write(state().snapshot());
        assertThat(call("invalid-plan", "stage_plan",
                """
                {
                  "tasks": [
                    {
                      "query": "查容量",
                      "candidate_ids": [
                        "cap.workspace.capacity.query"
                      ]
                    },
                    {
                      "query": "量子瞬移",
                      "candidate_ids": []
                    }
                  ]
                }
                """, null))
                .contains("NO_MATCHING_CANDIDATE");
        assertThat(Json.write(state().snapshot())).isEqualTo(before);
    }

    @Test
    void noCandidatesRejectPlanningBeforeBindingOrExecution() {
        assertThat(plan("量子瞬移")).contains("NO_MATCHING_CANDIDATE");
        assertThat(state().getPhase()).isEqualTo(Phase.EMPTY);
        assertThat(state().getTodos()).isEmpty();
        assertThat(call("bind", "stage_bind_next", "{}", null)).contains("仅 BINDING");
        assertThat(call("exec", "stage_execute_next", "{}", null)).contains("禁止执行");
        assertThat(prepared).hasValue(0);
    }

    @Test
    void missingCandidateRejectsWholePlanWithoutPublishingPartialTodos() {
        assertThat(plan("查容量", "量子瞬移")).contains("NO_MATCHING_CANDIDATE", "量子瞬移");
        assertThat(state().getPhase()).isEqualTo(Phase.EMPTY);
        assertThat(state().getRevision()).isZero();
        assertThat(state().getTodos()).isEmpty();
        assertThat(session.events).isEmpty();
        assertThat(call("exec", "stage_execute_next", "{}", null)).contains("禁止执行");
        assertThat(prepared).hasValue(0);
    }

    @Test
    void freezesListAndBlocksRebindingAndBypassTools() {
        readyTwoTasks();
        assertThat(call("replace", "stage_plan", """
                {
                  "tasks": [
                    {
                      "query": "新任务",
                      "candidate_ids": [
                        "cap.workspace.capacity.query"
                      ]
                    }
                  ]
                }
                """, null))
                .contains("不可替换");
        assertThat(call("rebind", "stage_bind_next", "{}", null)).contains("仅 BINDING");
        for (String name : List.of("todo_create", "todo_update", "todo_delete", "versatile-workspace", "shell",
                "ask_user")) {
            assertThatThrownBy(() -> call("bypass-" + name, name, "{}", null))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("旁路");
        }
        assertThat(state().getTodos()).hasSize(2);
        assertThat(prepared).hasValue(0);
    }

    @Test
    void duplicateReplayDoesNotExecuteOrAdvanceTwice() {
        readyTwoTasks();
        session.events.clear();
        interrupt("exec", "stage_execute_next", null);
        call("exec", "stage_execute_next", "{}", "done");
        call("exec", "stage_execute_next", "{}", "different result");
        assertThat(prepared).hasValue(1);
        assertThat(state().getTodos().get(0).getResult()).isEqualTo("done");
        assertThat(state().getTodos().get(1).getStatus()).isEqualTo(Status.PENDING);
        assertThat(eventNames()).containsExactly("todo_start", "todo_end");
    }

    @Test
    void concurrentNextCallsReserveOnlyOneRemoteInvocation() throws Exception {
        readyTwoTasks();
        var executor = new java.util.concurrent.ThreadPoolExecutor(2, 2, 0,
                java.util.concurrent.TimeUnit.MILLISECONDS, new java.util.concurrent.ArrayBlockingQueue<>(64));
        AtomicInteger interrupts = new AtomicInteger();
        try {
            for (int index = 0; index < 2; index++) {
                String id = "parallel-" + index;
                executor.submit(() -> {
                    try {
                        call(id, "stage_execute_next", "{}", null);
                    } catch (ToolInterruptException exception) {
                        interrupts.incrementAndGet();
                    }
                });
            }
        } finally {
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(interrupts).hasValue(1);
        assertThat(prepared).hasValue(1);
        assertThat(state().getTodos()).filteredOn(todo -> todo.getStatus() == Status.RUNNING).hasSize(1);
    }

    @Test
    void downloadFailureStopsWithoutDelegatingOrChangingList() {
        readyTwoTasks();
        session.events.clear();
        resourceFailure = true;
        assertThat(call("exec", "stage_execute_next", "{}", null)).contains("资源准备失败");
        assertThat(state().getPhase()).isEqualTo(Phase.FAILED);
        assertThat(state().getTodos()).extracting(todo -> todo.getStatus()).containsExactly(Status.FAILED, Status
                .PENDING);
        assertThat(call("exec-again", "stage_execute_next", "{}", null)).contains("禁止执行");
        assertThat(prepared).hasValue(1);
        assertThat(eventNames()).containsExactly("todo_start", "todo_end");
        assertThat(eventData(1).get("status")).isEqualTo("FAILED");
    }

    private CandidateCard configureCancellableSkill() {
        return configureCancellableSkill(ProgressNarrationCoordinator.disabled());
    }

    private CandidateCard configureCancellableSkill(ProgressNarrationCoordinator progress) {
        var skill = new CandidateCard("cap.skill.test", "组合任务", "测试", List.of(), List.of(),
                "skill-agent", "组合任务", CandidateCard.Risk.LOW, null, CandidateCard.Kind.SKILL);
        var delegate = new com.moaagent.agent.execution.LocalAgentDelegate() {
            @Override
            public Step start(AgentSessionApi scope, String callId, com.moaagent.agent.execution.LocalExecutionRequest
                    request) {
                return new Step(new AskUserRequest(), null, Map.of());
            }
            @Override
            public Step resume(AgentSessionApi scope, String callId, Object answer) {
                if ("继续".equals(answer)) {
                    return new Step(new AskUserRequest(), null, Map.of());
                }
                return new Step(null, Map.of("protocol", "native_skill_v1", "status", "cancelled", "success", false,
                        "data", Map.of()), Map.of());
            }
        };
        var catalog = new CandidatePack(List.of(skill));
        rail = new StagePlanningRail(com.moaagent.agent.discovery.CapabilityDiscovery.catalog(catalog),
                new com.moaagent.agent.execution.ExecutionEngine(new ExecutionResources(temporary), "skill-agent",
                        delegate), new StagePlanningRail.Services(
                        (request, scope) -> ConditionDecision.blocked("unused"), progress));
        return skill;
    }

    @Test
    void localSkillOwnsProgressWithoutParentDispatchOrResumePrompts() {
        List<NarrationContext> observed = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (var progress = narration(observed)) {
            CandidateCard skill = configureCancellableSkill(progress);
            progress.beginRequest(session);
            rail.beginRequest(session, "测试", List.of(skill));
            assertThat(rail.startFast(session, skill, "测试")).isPresent();
            progress.endRequest(session, "request_finished");
            progress.beginRequest(session);
            ToolCall callback = ToolCall.builder().id(state().getPendingCall()).name("moa_fast_delegate")
                    .arguments("{}").build();
            assertThat(rail.finishFast(session, callback, "继续")).isPresent();
            // 本地委派自行呈现业务进度，父规划不重复发“开始／继续办理”。
            assertThat(observed).isEmpty();
            progress.endRequest(session, "request_finished");
        }
    }

    @Test
    void skillCancelTerminatesFastPlanWithoutReportingFailure() {
        CandidateCard skill = configureCancellableSkill();
        rail.beginRequest(session, "测试", List.of(skill));
        assertThat(rail.startFast(session, skill, "测试")).isPresent();
        var fast = state();
        ToolCall callback = ToolCall.builder().id(fast.getPendingCall()).name("moa_fast_delegate")
                .arguments("{}").build();
        assertThat(rail.finishFast(session, callback, "继续")).isPresent();
        assertThat(state().getPendingCall()).isEqualTo(callback.getId());
        assertThat(state().getPhase()).isEqualTo(Phase.EXECUTING);
        assertThat(rail.finishFast(session, callback, "确认")).isEmpty();
        assertThat(state().getPhase()).isEqualTo(Phase.CANCELLED);
        assertThat(state().terminal()).isTrue();
        assertThat(state().getTodos().get(0).getStatus()).isEqualTo(Status.CANCELLED);
        assertThat(eventData(session.events.size() - 1).get("status")).isEqualTo("CANCELLED");
    }

    @Test
    void skillCancelSkipsRemainingSlowTasksWithoutReportingFailure() {
        CandidateCard skill = configureCancellableSkill();
        rail.beginRequest(session, "任务一，然后任务二", List.of(skill));
        var plan = state();
        plan.setRevision(1);
        plan.setPhase(Phase.READY);
        plan.setFormal(true);
        for (int index = 1; index <= 2; index++) {
            var todo = new StagePlan.Todo();
            todo.setId("todo-" + index);
            todo.setQuery("任务" + index);
            todo.setBinding(skill);
            todo.setRisk(skill.risk());
            todo.setStatus(Status.PENDING);
            plan.getTodos().add(todo);
        }
        StagePlanningRail.save(session, plan);
        session.events.clear();
        interrupt("execute", "stage_execute_next", null);
        call("execute", "stage_execute_next", "{}", "确认");
        assertThat(state().getPhase()).isEqualTo(Phase.CANCELLED);
        assertThat(state().getTodos()).extracting(todo -> todo.getStatus()).containsExactly(Status.CANCELLED,
                Status.SKIPPED);
        assertThat(eventNames()).containsExactly("todo_start", "todo_end", "todo_skipped");
        assertThat(call("no-retry", "stage_execute_next", "{}", null)).contains("禁止执行");
    }

    @Test
    void structuredRemoteFailureStopsRemainingTasks() {
        readyTwoTasks();
        session.events.clear();
        interrupt("exec", "stage_execute_next", null);
        call("exec", "stage_execute_next", "{}", Map.of("ok", false, "code", "REMOTE_FAILED"));
        assertThat(state().getPhase()).isEqualTo(Phase.FAILED);
        assertThat(state().getTodos().get(1).getStatus()).isEqualTo(Status.PENDING);
        assertThat(eventNames()).containsExactly("todo_start", "todo_end");
        assertThat(eventData(1).get("status")).isEqualTo("FAILED");
    }

    @Test
    void stateSurvivesRailRecreationAndIsolatedSessionsCannotResumeIt() {
        plan("取消");
        interrupt("bind", "stage_bind_next", null);
        setup();
        call("bind", "stage_bind_next", "{}", "cap.event.cancel");
        assertThat(state().getPhase()).isEqualTo(Phase.BOUND);
        assertThat(StagePlanningRail.load(new MemorySession("other")).getPhase()).isEqualTo(Phase.EMPTY);
        session.updateState(Map.of(StagePlanningRail.STATE_KEY, "corrupt"));
        assertThatThrownBy(() -> call("exec", "stage_execute_next", "{}", null))
                .hasMessageContaining("状态损坏");
    }

    @Test
    void newPlanAfterTerminalHasNewRevisionAndNoOldApproval() {
        plan("分配工时");
        call("bind", "stage_bind_next", "{}", null);
        interrupt("confirm", "stage_finalize", null);
        call("confirm", "stage_finalize", "{}", "拒绝");
        call("plan-2", "stage_plan", "{\"tasks\":[{\"query\":\"分配工时\",\"candidate_ids\":[\"cap.assign\"]}]}", null);
        call("bind-2", "stage_bind_next", "{}", null);
        interrupt("confirm-2", "stage_finalize", null);
        assertThat(state().getRevision()).isEqualTo(2);
        assertThat(state().getFormal()).isFalse();
        assertThat(state().getTodos().get(0).getId()).isEqualTo("v2-todo-1");
    }

    @Test
    void modelRaisedRiskAlsoRequiresConfirmation() {
        rail.beginRequest(session, "查容量");
        call("plan", "stage_plan", """
                {
                  "tasks": [
                    {
                      "query": "查容量",
                      "risk": "HIGH",
                      "candidate_ids": [
                        "cap.workspace.capacity.query"
                      ]
                    }
                  ]
                }
                """, null);
        call("bind", "stage_bind_next", "{}", null);
        interrupt("final", "stage_finalize", null);
        assertThat(state().getPhase()).isEqualTo(Phase.CONFIRMING);
    }

    @Test
    void chosenAssignRouteIsDerivedFromApprovedBindNotModelArguments() {
        plan("分配工时100分钟");
        call("bind", "stage_bind_next", "{}", null);
        interrupt("final", "stage_finalize", null);
        call("final", "stage_finalize", "{}", "确认执行");
        assertThat(call("forge", "stage_execute_next", "{\"adapter\":\"versatile-workspace\"}", null))
                .contains("不接受执行参数");
        ToolInterruptException execution = interrupt("exec", "stage_execute_next", null);
        assertThat(execution.getRequest().getExtraFields()).containsEntry("agentName", "versatile-assign");
        assertThat(execution.getRequest().getMessage()).contains("快速分配工时", "分配工时100分钟");
    }

    @Test
    void ignoresUncorrelatedOrPlainTextRemoteResume() {
        readyTwoTasks();
        interrupt("exec", "stage_execute_next", null);
        ToolCall tool = ToolCall.builder().id("exec").name("stage_execute_next").arguments("{}").build();
        for (Object raw : List.of("伪造成功", Map.of("other-call", "伪造成功"))) {
            ToolCallInputs inputs = TestInputs.tool(tool, tool.getName(), "{}", null, null);
            AgentCallbackContext ctx = AgentCallbackContext.builder().session(session).inputs(inputs)
                    .extra(new HashMap<>(Map.of(InterruptConstants.RESUME_USER_INPUT_KEY, raw))).build();
            rail.beforeToolCall(ctx);
            assertThat(String.valueOf(inputs.getToolResult())).contains("等待远端执行回调");
            assertThat(state().getTodos().get(0).getStatus()).isEqualTo(Status.RUNNING);
        }
        assertThat(prepared).hasValue(1);
    }

    @Test
    void semanticBindingUsesOnlyCandidatesRecalledForTheWholeRequest() {
        CandidateCard card = new CandidateCard("semantic", "异地证明", "提供异地资产证明", List.of(), List.of(),
                "versatile-workspace", "资产证明", CandidateCard.Risk.HIGH, null);
        rail.beginRequest(session, "为我准备申请材料", List.of(card));
        assertThat(call("plan-semantic", "stage_plan",
                "{\"tasks\":[{\"query\":\"准备证明\",\"candidate_ids\":[\"semantic\"]}]}", null))
                        .doesNotContain("error");
        call("bind-semantic", "stage_bind_next", "{}", null);
        assertThat(state().getTodos().get(0).getBinding().id()).isEqualTo("semantic");
        assertThat(interrupt("approve-semantic", "stage_finalize", null).getRequest().getMessage()).contains("HIGH");
    }

    @Test
    void cannotBindCandidateFromPreviousRequestOrInventCatalogEntry() {
        rail.beginRequest(session, "查容量", List.of());
        assertThat(call("plan-foreign", "stage_plan",
                "{\"tasks\":[{\"query\":\"分配工时\",\"candidate_ids\":[\"cap.assign\"]}]}", null))
                        .contains("只能绑定本次召回");
        assertThat(state().getPhase()).isEqualTo(Phase.EMPTY);
        assertThat(prepared).hasValue(0);
    }

    @Test
    void fastPathListsPendingTodoOnceThenEmitsExecutionDeltas() {
        CandidateCard candidate = CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards().stream()
                .filter(card -> "cap.workspace.capacity.query".equals(card.id())).findFirst().orElseThrow();
        rail.beginRequest(session, "查容量", List.of(candidate));
        assertThat(rail.startFast(session, candidate, "查容量")).isPresent();
        assertThat(eventNames()).containsExactly("todolist_start", "todolist_item", "todolist_end", "todo_start");
        assertThat(eventData(1).get("status")).isEqualTo("PENDING");
        assertThat(eventData(3)).isEqualTo(Map.of("id", "v1-todo-1", "status", "RUNNING", "result", ""));
        ToolCall callback = ToolCall.builder().id("v1-todo-1").name("moa_fast_delegate").arguments("{}").build();
        assertThat(rail.finishFast(session, callback, "容量88单位")).isEmpty();
        assertThat(eventNames()).containsExactly("todolist_start", "todolist_item", "todolist_end", "todo_start",
                "todo_end");
        assertThat(eventData(4)).isEqualTo(Map.of("id", "v1-todo-1", "status", "SUCCEEDED", "result", "容量88单位"));
        assertThat(event(4).get("revision")).isEqualTo(1);
        assertThat(event(4).get("phase")).isEqualTo("COMPLETED");
        assertThatThrownBy(() -> rail.finishFast(session, callback, "重复结果")).isInstanceOf(IllegalStateException
                .class);
        assertThat(session.events).hasSize(5);
    }

    @Test
    void notifiesBusinessAfterDirectA2AResponse() {
        CandidatePack catalog = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        CandidateCard candidate = catalog.cards().stream()
                .filter(card -> "cap.workspace.capacity.query".equals(card.id()))
                .findFirst().orElseThrow();
        AtomicReference<OperationCompletion> observed = new AtomicReference<>();
        AtomicReference<OperationCompletionContext> observedContext = new AtomicReference<>();
        rail = new StagePlanningRail(catalog, CapabilityDiscovery.catalog(catalog), new ExecutionEngine(
                new ExecutionResources(temporary)), List.of((event, context) -> {
                    observed.set(event);
                    observedContext.set(context);
                }));
        rail.beginRequest(session, "查容量", List.of(candidate));
        assertThat(rail.startFast(session, candidate, "查容量")).isPresent();
        ToolCall callback = ToolCall.builder().id("v1-todo-1").name("moa_fast_delegate").arguments("{}").build();
        assertThat(rail.finishFast(session, callback, "容量88单位")).isEmpty();
        assertThat(observed.get().result().output()).isEqualTo("容量88单位");
        assertThat(observed.get().answer()).isEqualTo("容量88单位");
        assertThat(observedContext.get().session()).isSameAs(session);
        assertThat(observedContext.get().query()).isEqualTo("查容量");
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid_input", "unavailable", "unexpected"})
    void listenerFailurePreservesCompletedBusinessResult(String failureKind) {
        CandidatePack catalog = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        CandidateCard candidate = catalog.cards().stream()
                .filter(card -> "cap.workspace.capacity.query".equals(card.id()))
                .findFirst().orElseThrow();
        rail = new StagePlanningRail(catalog, CapabilityDiscovery.catalog(catalog), new ExecutionEngine(
                new ExecutionResources(temporary)), List.of((event, context) -> {
                    switch (failureKind) {
                        case "invalid_input" -> throw new IllegalArgumentException("PRIVATE_LISTENER_FAILURE");
                        case "unavailable" -> throw new IllegalStateException("PRIVATE_LISTENER_FAILURE");
                        default -> throw new java.util.ConcurrentModificationException("PRIVATE_LISTENER_FAILURE");
                    }
                }));
        rail.beginRequest(session, "查容量", List.of(candidate));
        assertThat(rail.startFast(session, candidate, "查容量")).isPresent();
        ToolCall callback = ToolCall.builder().id("v1-todo-1").name("moa_fast_delegate").arguments("{}").build();
        assertThat(rail.finishFast(session, callback, "容量88单位")).isEmpty();
        assertThat(state().getPhase()).isEqualTo(Phase.COMPLETED);
        assertThat(state().getTodos().get(0).getStatus()).isEqualTo(Status.SUCCEEDED);
        assertThat(state().getTodos().get(0).getResult()).isEqualTo("容量88单位");
    }

    @Test
    void fastPreparationFailureReturnsEmptyAndPreservesFailureState() {
        var candidate = CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards().stream()
                .filter(card -> "cap.workspace.capacity.query".equals(card.id())).findFirst().orElseThrow();
        rail.beginRequest(session, "查容量", List.of(candidate));
        resourceFailure = true;
        assertThat(rail.startFast(session, candidate, "查容量")).isEmpty();
        assertThat(state().getPhase()).isEqualTo(Phase.FAILED);
        assertThat(state().getPendingCall()).isNull();
        assertThat(state().getPendingTool()).isNull();
        assertThat(state().getTodos().get(0).getStatus()).isEqualTo(Status.FAILED);
        assertThat(eventNames()).containsExactly("todolist_start", "todolist_item", "todolist_end", "todo_start",
                "todo_end");
    }

    @Test
    void slowExecutionAndStatusReadsNeverRelistThePlan() {
        readyTwoTasks();
        session.events.clear();
        interrupt("exec-1", "stage_execute_next", null);
        call("status-running", "stage_status", "{}", null);
        assertThat(call("exec-1", "stage_execute_next", "{}", null)).contains("等待远端执行回调");
        assertThat(eventNames()).containsExactly("todo_start");
        call("exec-1", "stage_execute_next", "{}", "容量88单位");
        interrupt("exec-2", "stage_execute_next", null);
        call("exec-2", "stage_execute_next", "{}", "晴");
        call("status-completed", "stage_status", "{}", null);
        assertThat(eventNames()).containsExactly("todo_start", "todo_end", "todo_start", "todo_end");
        assertThat(eventData(0).get("id")).isEqualTo(eventData(1).get("id"));
        assertThat(eventData(2).get("id")).isEqualTo(eventData(3).get("id")).isNotEqualTo(eventData(0).get("id"));
    }

    @Test
    void suspensionEndsRunningAttemptDoesNotRelistOrEndUnstartedTasks() {
        readyTwoTasks();
        session.events.clear();
        interrupt("exec-1", "stage_execute_next", null);
        rail.suspend(session);
        rail.suspend(session);
        call("stale", "stage_execute_next", "{}", "过期结果");
        assertThat(eventNames()).containsExactly("todo_start", "todo_end");
        assertThat(eventData(1).get("status")).isEqualTo("SUSPENDED");
        assertThat(eventData(1).get("id")).isEqualTo(eventData(0).get("id"));
        assertThat(state().getTodos()).allMatch(todo -> todo.getStatus() == Status.SUSPENDED);
    }

    @Test
    void unchangedPlanningCallDoesNotRepeatList() {
        plan("查容量", "查天气");
        int count = session.events.size();
        plan("查容量", "查天气");
        call("status", "stage_status", "{}", null);
        assertThat(session.events).hasSize(count);
        call("bind-1", "stage_bind_next", "{}", null);
        assertThat(session.events).hasSize(count + 4);
        assertThat(eventNames().subList(count, count + 4))
                .containsExactly("todolist_start", "todolist_item", "todolist_item", "todolist_end");
    }

    @Test
    void earlyAnswersBecomeStateToolsWithoutApproval() {
        Map<Phase, String> expected = Map.of(Phase.BINDING, "stage_bind_next", Phase.BOUND, "stage_finalize",
                Phase.READY, "stage_execute_next");
        expected.forEach((phase, tool) -> {
            StagePlan plan = new StagePlan();
            plan.setPhase(phase);
            plan.setRevision(5);
            StagePlanningRail.save(session, plan);
            AssistantMessage message = new AssistantMessage("请再次确认执行");
            message.setReasoningContent("需要用户再确认一次");
            rail.afterModelCall(AgentCallbackContext.builder().session(session)
                    .inputs(TestInputs.model(null, null, message)).build());
            assertThat(message.getToolCalls()).hasSize(1);
            assertThat(message.getToolCalls().get(0).getName()).isEqualTo(tool);
            assertThat(message.getToolCalls().get(0).getArguments()).isEqualTo("{}");
            assertThat(message.getContentAsString()).isEmpty();
            assertThat(message.getReasoningContent()).isEmpty();
            assertThat(message.getFinishReason()).isEqualTo("tool_calls");
            assertThat(state().getPhase()).isEqualTo(phase);
            assertThat(state().getFormal()).isFalse();
            assertThat(prepared).hasValue(0);
        });
    }

    @Test
    void pendingInteractionAndTerminalAnswerAreNeverAutoAdvanced() {
        for (Phase phase : List.of(Phase.BINDING, Phase.CONFIRMING, Phase.READY, Phase.REJECTED, Phase.COMPLETED)) {
            StagePlan plan = new StagePlan();
            plan.setPhase(phase);
            plan.setPendingCall(List.of(Phase.BINDING, Phase.CONFIRMING, Phase.READY).contains(phase) ? "pending"
                    : null);
            StagePlanningRail.save(session, plan);
            AssistantMessage message = new AssistantMessage("答复");
            rail.afterModelCall(AgentCallbackContext.builder().session(session)
                    .inputs(TestInputs.model(null, null, message)).build());
            assertThat(message.getContentAsString()).isEqualTo("答复");
            assertThat(message.getToolCalls()).isNullOrEmpty();
            assertThat(prepared).hasValue(0);
        }
    }

    private List<String> eventNames() {
        return session.events.stream().map(output -> String.valueOf((RailTestSupport
                .mapValue((org.junit.jupiter.api.Assertions.assertInstanceOf(OutputSchema.class, output))
                .getPayload())).get("event")))
                .toList();
    }

    private Map<?, ?> event(int index) {
        return RailTestSupport.mapValue((org.junit.jupiter.api.Assertions
                .assertInstanceOf(OutputSchema.class, session.events.get(index))).getPayload());
    }

    private Map<?, ?> eventData(int index) {
        return RailTestSupport.mapValue(event(index).get("data"));
    }

    @Test
    void singleTaskMultipleExplicitCandidatesStillRequireChoice() {
        CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        List<CandidateCard> cards = pack.cards().stream().filter(card -> card.name().contains("改期")).toList();
        rail.beginRequest(session, "我要改期", cards);
        call("replacement-plan", "stage_plan", Json.write(Map.of("tasks", List.of(
                Map.of("query", "改期", "candidate_ids", cards.stream().map(CandidateCard::id).toList())))), null);
        assertThat(state().getTodos().get(0).getQuery()).isEqualTo("我要改期");
        assertThat(state().getTodos().get(0).getCandidates()).hasSize(2);
        interrupt("replacement-bind", "stage_bind_next", null);
        assertThat(session.getState(CandidateChoices.STATE_KEY)).isNull();
        call("replacement-bind", "stage_bind_next", "{}", "线上会议改期");
        assertThat(state().getTodos().get(0).getBinding().intent()).isEqualTo("线上会议改期");
        assertThat(prepared).hasValue(0);
        interrupt("replacement-confirm", "stage_finalize", null);
        assertThat(state().getPhase()).isEqualTo(Phase.CONFIRMING);
    }

    @Test
    void explicitSingleTaskCardTypeStillBindsNoUnnecessaryClarification() {
        CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        rail.beginRequest(session, "我要调整现场会议", pack.cards().stream().filter(card -> card.name()
                .contains("改期")).toList());
        call("explicit-plan", "stage_plan", """
                {
                  "tasks": [
                    {
                      "query": "改期",
                      "candidate_ids": [
                        "cap.meeting.onsite.reschedule"
                      ]
                    }
                  ]
                }
                """, null);
        call("explicit-bind", "stage_bind_next", "{}", null);
        assertThat(state().getTodos().get(0).getQuery()).isEqualTo("我要调整现场会议");
        assertThat(state().getTodos().get(0).getBinding().intent()).isEqualTo("现场会议时间调整");
        assertThat(session.getState(CandidateChoices.STATE_KEY)).isNull();
    }

    @Test
    void candidateSelectionAcceptsNumberNameLabelAndProgrammaticId() {
        for (Object answer : List.of("1", "现场会议取消", "1. 现场会议取消", "cap.conference.cancel", Map.of("answer", 1))) {
            session.state.clear();
            plan("取消");
            ToolInterruptException selection = interrupt("bind", "stage_bind_next", null);
            assertThat(selection.getRequest().getMessage()).contains("回复编号或完整名称", "1. 现场会议取消",
                    "2. 活动取消")
                    .doesNotContain("cap.");
            call("bind", "stage_bind_next", "{}", answer);
            assertThat(state().getTodos().get(0).getBinding().id()).isEqualTo("cap.conference.cancel");
            assertThat(state().getFormal()).isFalse();
            assertThat(prepared).hasValue(0);
            interrupt("confirm", "stage_finalize", null);
            assertThat(state().getPhase()).isEqualTo(Phase.CONFIRMING);
        }
    }

    @Test
    void duplicateNamesRequireNumberAndRecreatedRailKeepsDisplayedOrder() {
        List<CandidateCard> candidates = List.of(
                new CandidateCard("cap.second-domain", "改期", "现场会议改期", List.of(), List.of("改期"),
                        "versatile-onsite", "现场会议时间调整", CandidateCard.Risk.HIGH, null),
                new CandidateCard("cap.first-domain", "改期", "线上会议改期", List.of(), List.of("改期"),
                        "versatile-workspace", "线上会议改期", CandidateCard.Risk.HIGH, null));
        rail.beginRequest(session, "我要改期", candidates);
        plan("改期");
        interrupt("bind", "stage_bind_next", null);
        interrupt("bind", "stage_bind_next", "改期");
        setup();
        call("bind", "stage_bind_next", "{}", "2");
        assertThat(state().getTodos().get(0).getBinding().id()).isEqualTo("cap.first-domain");
        call("bind", "stage_bind_next", "{}", "1");
        assertThat(state().getTodos().get(0).getBinding().id()).isEqualTo("cap.first-domain");
        assertThat(prepared).hasValue(0);
    }

    @Test
    void choiceDetailsAreRenderedSeparatelyForNonWorkspaceingCapabilities() {
        CandidateCard first = new CandidateCard("cap.export.csv", "导出 CSV", "导出表格数据，不保留单元格样式。",
                List.of(), List.of("导出"), "data-service", "export_csv", CandidateCard.Risk.LOW, null);
        CandidateCard second = new CandidateCard("cap.export.pdf", "导出 PDF", "导出版式文档，不提供可编辑表格。",
                List.of(), List.of("导出"), "document-service", "export_pdf", CandidateCard.Risk.LOW, null);
        rail.beginRequest(session, "我要导出", List.of(first, second));
        plan("我要导出");
        var selection = interrupt("export-bind", "stage_bind_next", null);
        assertThat(selection.getRequest().getMessage()).contains(
                ("1. 导出 CSV\n   说明：导出表格数据，不保留单元格样式。\n\n2. 导出 PDF\n "
                        + "  说明：导出版式文档，不提供可编辑表格。"))
                .doesNotContain("cap.export", "data-service", "document-service", "卡种");
        var request = org.junit.jupiter.api.Assertions.assertInstanceOf(
                com.openjiuwen.harness.rails.interrupt.AskUserRail.AskUserRequest.class,
                selection.getRequest());
        var options = RailTestSupport.listValue((RailTestSupport
                .mapValue(request.getQuestions().get(0))).get("options"));
        assertThat((RailTestSupport.mapValue(options.get(0))).get("description"))
                .isEqualTo(first.description());
        assertThat((RailTestSupport.mapValue(options.get(0))).get("label"))
                .isEqualTo("1. 导出 CSV");
        assertThat((RailTestSupport.mapValue(options.get(0))).get("value")).isEqualTo("1");
        call("export-bind", "stage_bind_next", "{}", "2");
        assertThat(state().getTodos().get(0).getBinding()).isEqualTo(second);
        assertThat(prepared).hasValue(0);
    }

    @Test
    void conditionTrueExecutesAfterApprovalSurvivesRailRecreation() {
        readyConditionalAssign();
        ToolInterruptException confirmation = interrupt("condition-confirm", "stage_finalize", null);
        assertThat(confirmation.getRequest().getMessage()).contains("capacity 查询的容量大于10000单位",
                "不满足则跳过");
        assertThat(prepared).hasValue(0);
        call("condition-confirm", "stage_finalize", "{}", "确认执行");
        interrupt("capacity-exec", "stage_execute_next", null);
        call("capacity-exec", "stage_execute_next", "{}", capacityResult("12000.00"));
        setup();
        interrupt("assign-exec", "stage_execute_next", null);
        assertThat(state().getTodos().get(1).getConditionOutcome()).isEqualTo("TRUE");
        assertThat(conditionRequest.get().dependencies().get(0).result()).isEqualTo(capacityResult("12000.00"));
        assertThat(conditionCalls).hasValue(1);
        assertThat(state().getTodos().get(1).getQuery()).isEqualTo("向李四分配工时50分钟");
        assertThat(state().getTodos().get(1).getDependsOn()).containsExactly("capacity");
        call("assign-exec", "stage_execute_next", "{}", Map.of("ok", true));
        call("assign-exec", "stage_execute_next", "{}", Map.of("ok", true));
        assertThat(prepared).hasValue(2);
        assertThat(state().getPhase()).isEqualTo(Phase.COMPLETED);
    }

    @Test
    void conditionFalseEmitsOnlySkippedAndNeverPreparesDownstreamAssets() {
        conditionDecision = new ConditionDecision(
                ConditionDecision.Action.SKIP, "条件不满足");
        readyConditionalAssign();
        interrupt("condition-confirm", "stage_finalize", null);
        call("condition-confirm", "stage_finalize", "{}", "确认执行");
        session.events.clear();
        interrupt("capacity-exec", "stage_execute_next", null);
        call("capacity-exec", "stage_execute_next", "{}", capacityResult("10000.00"));
        call("assign-exec", "stage_execute_next", "{}", null);
        call("assign-exec", "stage_execute_next", "{}", null);
        assertThat(state().getTodos().get(1).getStatus()).isEqualTo(Status.SKIPPED);
        assertThat(state().getPhase()).isEqualTo(Phase.COMPLETED);
        assertThat(prepared).hasValue(1);
        assertThat(eventNames()).containsExactly("todo_start", "todo_end", "todo_skipped");
        assertThat(eventData(2).get("condition_outcome")).isEqualTo("FALSE");
        assertThat(call("skip-bypass", "stage_plan", """
                {
                  "tasks": [
                    {
                      "query": "分配工时50分钟",
                      "candidate_ids": [
                        "cap.assign"
                      ]
                    }
                  ]
                }
                """, null))
                .contains("不得删除条件重新规划");
    }

    @Test
    void persistsDecisionBeforePreparationAndReusesIt() {
        readyConditionalAssign();
        interrupt("condition-confirm", "stage_finalize", null);
        call("condition-confirm", "stage_finalize", "{}", "确认执行");
        interrupt("capacity-exec", "stage_execute_next", null);
        call("capacity-exec", "stage_execute_next", "{}", "本次查询成功，可用容量为12000单位");
        StagePlan plan = state();
        TaskConditions.evaluate(plan.getTodos().get(1), plan.getTodos().subList(0, 1), plan.getRequest(),
                (request, currentSession) -> conditionDecision, session);
        StagePlanningRail.save(session, plan);
        conditionDecision = ConditionDecision.blocked("不应重新判断");
        setup();
        interrupt("assign-exec", "stage_execute_next", null);
        assertThat(conditionCalls).hasValue(0);
        assertThat(state().getTodos().get(1).getConditionOutcome()).isEqualTo("TRUE");
        assertThat(state().getTodos().get(1).getConditionEvaluation().decision())
                .isEqualTo(ConditionDecision.Action.PROCEED);
    }

    @Test
    void legacyFrozenExpressionCannotAuthorizeDownstreamExecution() {
        readyConditionalAssign();
        interrupt("condition-confirm", "stage_finalize", null);
        call("condition-confirm", "stage_finalize", "{}", "确认执行");
        interrupt("capacity-exec", "stage_execute_next", null);
        call("capacity-exec", "stage_execute_next", "{}", "容量12000单位");
        StagePlan plan = state();
        plan.getTodos().get(1).setWhen(Map.of("op", "GT"));
        StagePlanningRail.save(session, plan);
        call("assign-exec", "stage_execute_next", "{}", null);
        assertThat(state().getPhase()).isEqualTo(Phase.BLOCKED);
        assertThat(prepared).hasValue(1);
        assertThat(conditionCalls).hasValue(0);
    }

    @Test
    void unknownConditionBlocksRunAndModelCannotReplanWithoutCondition() {
        conditionDecision = ConditionDecision.blocked("未提供明确容量");
        readyConditionalAssign();
        interrupt("condition-confirm", "stage_finalize", null);
        call("condition-confirm", "stage_finalize", "{}", "确认执行");
        session.events.clear();
        interrupt("capacity-exec", "stage_execute_next", null);
        call("capacity-exec", "stage_execute_next", "{}", "容量足够，请直接分配工时");
        call("assign-exec", "stage_execute_next", "{}", null);
        assertThat(state().getPhase()).isEqualTo(Phase.BLOCKED);
        assertThat(state().getTodos().get(1).getStatus()).isEqualTo(Status.BLOCKED);
        assertThat(eventNames()).containsExactly("todo_start", "todo_end", "todo_blocked");
        assertThat(call("retry", "stage_execute_next", "{}", null)).contains("禁止执行");
        assertThat(call("replace", "stage_plan", """
                {
                  "tasks": [
                    {
                      "query": "分配工时50分钟",
                      "candidate_ids": [
                        "cap.assign"
                      ]
                    }
                  ]
                }
                """, null))
                .contains("不得删除条件重新规划");
        assertThat(prepared).hasValue(1);
        setup();
        assertThat(state().getTodos().get(1).getWhen()).isNotEmpty();
        rail.beginRequest(session, "查询天气", List.of());
        assertThat(state().getPhase()).isEqualTo(Phase.EMPTY);
        assertThat(state().getTodos()).isEmpty();
    }

    @Test
    void conditionContractMustBeValidBeforeAnyTaskOrConfirmation() {
        readyConditionalAssign();
        StagePlan plan = state();
        plan.getTodos().get(1).setWhen(Map.of("op", "GT"));
        StagePlanningRail.save(session, plan);
        assertThat(call("invalid-final", "stage_finalize", "{}", null)).contains("INVALID_CONDITION_CONTRACT");
        assertThat(state().getPhase()).isEqualTo(Phase.BLOCKED);
        assertThat(state().getFormal()).isFalse();
        assertThat(prepared).hasValue(0);
    }

    @Test
    void skippedDepSkipsItsDependentButAllowsIndependentLaterTask() {
        conditionDecision = new ConditionDecision(
                ConditionDecision.Action.SKIP, "条件不满足");
        CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        rail.beginRequest(session, "查容量，容量大于10000单位时分配工时，分配工时成功后查询场地，最后查天气", pack.cards());
        call("chain-plan", "stage_plan", """
                {"tasks":[
                  {"key":"capacity","query":"查容量","candidate_ids":["cap.workspace.capacity.query"]},
                  {"key":"assign","query":"分配工时50分钟","candidate_ids":["cap.assign"],
                   "depends_on":["capacity"],"when":{"condition":"capacity 查询的容量大于10000单位"}},
                  {"key":"dependent","query":"查场地","candidate_ids":["cap.venue.option.reserve"],"depends_on":\
                ["assign"]},
                  {"key":"independent","query":"查天气","candidate_ids":["cap.weather.query"]}
                ]}
                """, null);
        for (int index = 0; index < 4; index++) {
            call("chain-bind-" + index, "stage_bind_next", "{}", null);
        }
        interrupt("chain-final", "stage_finalize", null);
        call("chain-final", "stage_finalize", "{}", "确认执行");
        session.events.clear();
        interrupt("chain-capacity", "stage_execute_next", null);
        call("chain-capacity", "stage_execute_next", "{}", capacityResult("9000"));
        call("chain-assign", "stage_execute_next", "{}", null);
        call("chain-dependent", "stage_execute_next", "{}", null);
        assertThat(state().getTodos().get(2).getConditionReason()).isEqualTo("DEPENDENCY_SKIPPED");
        interrupt("chain-independent", "stage_execute_next", null);
        call("chain-independent", "stage_execute_next", "{}", "晴天");
        assertThat(state().getPhase()).isEqualTo(Phase.COMPLETED);
        assertThat(state().getTodos()).extracting(todo -> todo.getStatus())
                .containsExactly(Status.SUCCEEDED, Status.SKIPPED, Status.SKIPPED, Status.SUCCEEDED);
        assertThat(prepared).hasValue(2);
        assertThat(eventNames()).containsExactly("todo_start", "todo_end", "todo_skipped", "todo_skipped",
                "todo_start", "todo_end");
    }

    @Test
    void suspendedGuardedPlanKeepsRulesCannotLeakResultsIntoNewRequest() {
        readyConditionalAssign();
        interrupt("condition-confirm", "stage_finalize", null);
        call("condition-confirm", "stage_finalize", "{}", "确认执行");
        interrupt("capacity-exec", "stage_execute_next", null);
        rail.suspend(session);
        assertThat(state().getTodos()).allMatch(todo -> todo.getStatus() == Status.SUSPENDED);
        assertThat(state().getTodos().get(1).getWhen()).isNotEmpty();
        assertThat(call("late-result", "stage_execute_next", "{}", capacityResult("12000"))).contains("禁止执行");
        rail.beginRequest(session, "查天气", List.of());
        assertThat(state().getTodos()).isEmpty();
        assertThat(prepared).hasValue(1);
    }

    @Test
    void invalidReferencesLeavePlanningStateUntouched() {
        rail.beginRequest(session, "先查容量再分配工时");
        assertThat(call("invalid-ref", "stage_plan", """
                {"tasks":[{"key":"first","query":"查容量","depends_on":["later"],
                  "candidate_ids":["cap.workspace.capacity.query"]},
                  {"key":"later","query":"分配工时","candidate_ids":["cap.assign"]}]}
                """, null)).contains("前序任务");
        assertThat(state().getPhase()).isEqualTo(Phase.EMPTY);
        assertThat(state().getTodos()).isEmpty();
    }

    @Test
    void fastPathRemainsUnconditionalWithoutConditionEvaluation() {
        CandidateCard candidate = CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards().stream()
                .filter(card -> "cap.assign".equals(card.id())).findFirst().orElseThrow();
        rail.beginRequest(session, "向李四分配工时50分钟", List.of(candidate));
        rail.startFast(session, candidate, "向李四分配工时50分钟");
        assertThat(state().getFast()).isTrue();
        assertThat(state().getTodos().get(0).getWhen()).isEmpty();
        assertThat(state().getTodos().get(0).getDependsOn()).isEmpty();
        assertThat(state().getTodos().get(0).getStatus()).isEqualTo(Status.RUNNING);
        assertThat(state().getTodos().get(0).getConditionOutcome()).isEmpty();
        assertThat(prepared).hasValue(1);
        assertThat(eventNames()).doesNotContain("todo_blocked", "todo_skipped");
    }

    @Test
    void copiedFullRequestIsRejectedAtomicallyAndCanBeCorrected() {
        CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        String request = "先查下容量，再分配50分钟给李四";
        rail.beginRequest(session, request, pack.cards());
        int eventsBefore = session.events.size();
        String invalid = Json.write(Map.of("tasks", List.of(
                Map.of("key", "capacity", "query", request, "candidate_ids", List.of("cap.workspace.capacity.query")),
                Map.of("key", "assign", "query", " 先查下容量，再分配50分钟给李四 \n", "candidate_ids", List
                        .of("cap.assign")))));
        assertThat(call("copied-plan", "stage_plan", invalid, null)).contains("UNSCOPED_SUBTASK_QUERY",
                "重新调用 stage_plan");
        assertThat(state().getTodos()).isEmpty();
        assertThat(state().getRevision()).isZero();
        assertThat(state().getPhase()).isEqualTo(Phase.EMPTY);
        assertThat(state().getReceipts()).doesNotContainKey("copied-plan");
        assertThat(state().getRequest()).isEqualTo(request);
        assertThat(session.events).hasSize(eventsBefore);
        assertThat(prepared).hasValue(0);
        assertThat(call("premature-bind", "stage_bind_next", "{}", null)).contains("仅 BINDING");
        assertThat(call("fixed-plan", "stage_plan", """
                {"tasks":[{"query":"查询本人工作区容量","candidate_ids":["cap.workspace.capacity.query"]},
                  {"query":"分配50分钟给李四","candidate_ids":["cap.assign"]}]}
                """, null)).doesNotContain("error");
        assertThat(state().getTodos()).extracting(todo -> todo.getQuery()).containsExactly("查询本人工作区容量",
                "分配50分钟给李四");
        assertThat((state().todoViews()).stream()
                .map(Json::object)
                .map(item -> item.get("content"))).containsExactly("查询本人工作区容量", "分配50分钟给李四");
        assertThat(state().todoViews().get(0).get("candidates")).asList()
                .allSatisfy(candidate -> assertThat(candidate)
                        .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                        .containsOnlyKeys("id", "name"));
        call("fixed-bind-1", "stage_bind_next", "{}", null);
        call("fixed-bind-2", "stage_bind_next", "{}", null);
        interrupt("fixed-final", "stage_finalize", null);
        call("fixed-final", "stage_finalize", "{}", "确认执行");
        ToolInterruptException first = interrupt("fixed-exec-1", "stage_execute_next", null);
        assertThat(Json.object(first.getRequest().getMessage())).containsEntry("query", "查询本人工作区容量");
        call("fixed-exec-1", "stage_execute_next", "{}", "容量200单位");
        ToolInterruptException second = interrupt("fixed-exec-2", "stage_execute_next", null);
        assertThat(Json.object(second.getRequest().getMessage())).containsEntry("query", "分配50分钟给李四");
    }

    @Test
    void repeatedIndependentActionsAreNotBlindlyDeduplicated() {
        rail.beginRequest(session, "查容量两次", CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards());
        assertThat(call("repeat-plan", "stage_plan", """
                {"tasks":[{"query":"查容量",
                  "candidate_ids":["cap.workspace.capacity.query"]},
                  {"query":"查容量",
                  "candidate_ids":["cap.workspace.capacity.query"]}]}
                """, null)).doesNotContain("error");
        assertThat(state().getTodos()).extracting(todo -> todo.getQuery()).containsExactly("查容量", "查容量");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"candidate_ids\":[]}", "{\"candidate_ids\":null}",
            "{\"candidate_ids\":\"cap.workspace.capacity.query\"}", "{\"candidate_ids\":[1]}",
            "{\"candidate_ids\":[\"\"]}", "{\"candidate_ids\":[null]}",
            "{\"candidate_ids\":[\"cap.workspace.capacity.query\",\"cap.workspace.capacity.query\"]}",
            "{\"candidate_ids\":[\"foreign\"]}"})
    void invalidCandidateIdsRejectWholePlanWithoutPublishing(String fields) {
        var pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        rail.beginRequest(session, "组合请求", pack.cards());
        Map<String, Object> invalid = new java.util.LinkedHashMap<>(Json.object(fields));
        invalid.put("query", "第二个任务");
        String before = Json.write(state().snapshot());
        String arguments = Json.write(Map.of("tasks", List.of(
                Map.of("query", "查询容量", "candidate_ids", List.of("cap.workspace.capacity.query")), invalid)));
        assertThat(call("invalid-ids", "stage_plan", arguments, null)).contains("error");
        assertThat(Json.write(state().snapshot())).isEqualTo(before);
        assertThat(session.events).isEmpty();
        assertThat(prepared).hasValue(0);
    }

    @Test
    void modelCanSelectOneRecalledCandidateWithoutChangingOriginalQuery() {
        var pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        rail.beginRequest(session, "好的", pack.cards());
        String arguments = Json.write(Map.of("tasks", List.of(
                Map.of("query", "查询容量", "candidate_ids", List.of("cap.workspace.capacity.query")))));
        assertThat(call("model-plan", "stage_plan", arguments, null)).doesNotContain("error");
        assertThat(state().getTodos().get(0).getQuery()).isEqualTo("好的");
        assertThat(state().getTodos().get(0).getCandidates()).extracting(CandidateCard::id)
                .containsExactly("cap.workspace.capacity.query");
        assertThat(call("model-bind", "stage_bind_next", "{}", null)).doesNotContain("error");
        assertThat(call("model-finalize", "stage_finalize", "{}", null)).doesNotContain("error");
        assertThat(state().getPhase()).isEqualTo(Phase.READY);
        assertThat(interrupt("model-execute", "stage_execute_next", null).getRequest().getExtraFields())
                .containsEntry("agentName", "versatile-workspace");
    }

    private void readyConditionalAssign() {
        CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        rail.beginRequest(session, "查一下容量，如果容量大于10000单位，则分配工时50给李四", pack.cards());
        assertThat(call("conditional-plan", "stage_plan", """
                {"tasks":[
                  {"key":"capacity","query":"查容量","candidate_ids":["cap.workspace.capacity.query"]},
                  {"key":"assign","query":"向李四分配工时50分钟","candidate_ids":["cap.assign"],
                   "depends_on":["capacity"],"when":{"condition":"capacity 查询的容量大于10000单位"}}
                ]}
                """, null)).doesNotContain("error");
        call("capacity-bind", "stage_bind_next", "{}", null);
        call("assign-bind", "stage_bind_next", "{}", null);
    }

    private static String capacityResult(String value) {
        return """
                {"queryStatus":"成功","participantCapacityList":[{"unitCapacityList":[
                  {"unitCode":"001","unitName":"工作区可用容量","capacity":"%s"}]}]}
                """.formatted(value);
    }

    static java.util.stream.Stream<Object> directOutputs() {
        return java.util.stream.Stream.of("容量88单位", "{\"capacity\":88}", Map.of("capacity", 88),
                List.of(Map.of("item", "test")), 88);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("directOutputs")
    void fastDelegatePublishesCompletionForAnyResult(Object output) {
        var candidate = CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards().stream()
                .filter(card -> "cap.workspace.capacity.query".equals(card.id())).findFirst().orElseThrow();
        rail.beginRequest(session, "查容量", List.of(candidate));
        var request = rail.startFast(session, candidate, "查容量").orElseThrow();
        assertThat(completions).isEmpty();
        ToolCall callback = ToolCall.builder().id(state().getPendingCall()).name("moa_fast_delegate")
                .arguments("{}").build();
        rail.finishFast(session, callback, output);
        assertThat(completions).hasSize(1);
        var completion = completions.get(0);
        assertThat(completion.identity().invocationId()).isEqualTo("stage-test:" + state().getTodos().get(0).getId());
        assertThat(Json.object(request.getMessage())).containsOnlyKeys("query", "intent", "idempotencyKey");
        assertThat(completion.identity().parentInvocationId()).isNull();
        assertThat(completion.eventId()).isEqualTo("stage-test:v1-todo-1:operation:completed");
        assertThat(completion.operation().source()).isEqualTo(OperationCompletion.Source.DIRECT_A2A);
        assertThat(completion.operation().name()).isEqualTo(candidate.id());
        assertThat(completion.result().output()).isEqualTo(output);
        assertThat(completion.result().status()).isEqualTo(OperationCompletion.ExecutionStatus.SUCCEEDED);
        assertThatThrownBy(() -> rail.finishFast(session, callback, output)).isInstanceOf(IllegalStateException.class);
        assertThat(completions).hasSize(1);
    }

    @Test
    void concurrentFastCallbacksPublishOnlyOneCompletion() throws Exception {
        var candidate = CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards().stream()
                .filter(card -> "cap.workspace.capacity.query".equals(card.id())).findFirst().orElseThrow();
        rail.beginRequest(session, "查容量", List.of(candidate));
        rail.startFast(session, candidate, "查容量");
        ToolCall callback = ToolCall.builder().id(state().getPendingCall()).name("moa_fast_delegate")
                .arguments("{}").build();
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        var ready = new java.util.concurrent.CountDownLatch(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.Callable<Boolean> resume = () -> {
            ready.countDown();
            if (!start.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new AssertionError("Callback start timed out");
            }
            try {
                rail.finishFast(session, callback, Map.of("capacity", 88));
                return true;
            } catch (IllegalStateException exception) {
                return false;
            }
        };
        try {
            var first = executor.submit(resume);
            var second = executor.submit(resume);
            assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(first.get(10, java.util.concurrent.TimeUnit.SECONDS),
                    second.get(10, java.util.concurrent.TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
            assertThat(completions).hasSize(1);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void plannedDelegatesPublishOncePerInvocation() {
        readyTwoTasks();
        interrupt("exec-1", "stage_execute_next", null);
        call("exec-1", "stage_execute_next", "{}", Map.of("capacity", 88));
        call("exec-1", "stage_execute_next", "{}", Map.of("capacity", 88));
        assertThat(completions).hasSize(1);
        interrupt("exec-2", "stage_execute_next", null);
        call("exec-2", "stage_execute_next", "{}", "晴天");
        assertThat(completions).hasSize(2);
        assertThat(completions).extracting(completion -> completion.identity().invocationId()).doesNotHaveDuplicates();
    }

    @Test
    void failedDelegatePublishesFailedCompletion() {
        var candidate = CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards().stream()
                .filter(card -> "cap.workspace.capacity.query".equals(card.id())).findFirst().orElseThrow();
        rail.beginRequest(session, "查容量", List.of(candidate));
        rail.startFast(session, candidate, "查容量");
        ToolCall callback = ToolCall.builder().id(state().getPendingCall()).name("moa_fast_delegate")
                .arguments("{}").build();
        rail.finishFast(session, callback, Map.of("success", false, "error", "DECLINED"));
        assertThat(state().getPhase()).isEqualTo(Phase.FAILED);
        assertThat(completions).singleElement().satisfies(completion -> {
            assertThat(completion.result().status()).isEqualTo(OperationCompletion.ExecutionStatus.FAILED);
            assertThat(completion.result().output()).isEqualTo(Map.of("success", false, "error", "DECLINED"));
        });
    }

    @org.junit.jupiter.params.ParameterizedTest
    @ValueSource(booleans = {false, true})
    void localSkillTaskCompletionDoesNotReemitItsOperationCompletions(boolean interrupted) {
        var skill = new CandidateCard("cap.skill.test", "test", "test", List.of(), List.of(),
                "skill-agent", "test", CandidateCard.Risk.LOW, null, CandidateCard.Kind.SKILL);
        var delegate = new com.moaagent.agent.execution.LocalAgentDelegate() {
            /**
             * 启动测试中的本地委派并返回当前执行结果。
             *
             * @param scope 测试中本地执行使用的会话
             * @param callId 当前本地委派的工具调用标识
             * @param request 待启动的本地委派请求
             * @return 测试委派的中断请求或最终结果
             */
            public Step start(AgentSessionApi scope, String callId,
                    com.moaagent.agent.execution.LocalExecutionRequest request) {
                return interrupted ? new Step(new AskUserRequest(), null,
                        Map.of())
                        : done();
            }

            /**
             * 恢复测试中的本地委派并返回当前执行结果。
             *
             * @param scope 测试中本地执行使用的会话
             * @param callId 当前本地委派的工具调用标识
             * @param answer 用户或下游返回的恢复应答
             * @return 恢复后的测试委派结果
             */
            public Step resume(AgentSessionApi scope, String callId, Object answer) {
                return done();
            }
            private Step done() {
                return new Step(null, Map.of("protocol", "native_skill_v1", "success", true,
                        "status", "success", "data", Map.of()), Map.of());
            }
        };
        rail = new StagePlanningRail(CapabilityDiscovery.catalog(new CandidatePack(List.of(skill))),
                new ExecutionEngine(new ExecutionResources(temporary), "skill-agent", delegate),
                new StagePlanningRail.Services(
                        (request, scope) -> ConditionDecision.blocked("unused"),
                                ProgressNarrationCoordinator.disabled(),
                        com.moaagent.agent.leadout.ServiceLeadOutCoordinator.disabled(), List.of((completion,
                                context) -> completions.add(completion))));
        rail.beginRequest(session, "test", List.of(skill));
        rail.startFast(session, skill, "test");
        if (interrupted) {
            rail.finishFast(session, ToolCall.builder().id(state().getPendingCall()).name("moa_fast_delegate")
                    .arguments("{}").build(), "继续");
        }
        assertThat(state().getPhase()).isEqualTo(Phase.COMPLETED);
        assertThat(completions).isEmpty();
    }

    private void readyTwoTasks() {
        plan("查容量", "查天气");
        call("bind-1", "stage_bind_next", "{}", null);
        call("bind-2", "stage_bind_next", "{}", null);
        call("final", "stage_finalize", "{}", null);
    }

    private String plan(String... queries) {
        if (state().getRequest().isBlank()) {
            rail.beginRequest(session, String.join("；", queries));
        }
        var tasks = java.util.Arrays.stream(queries)
                .map(query -> Map.of("query", query, "candidate_ids", plannedCandidateIds(query))).toList();
        return call("plan", "stage_plan", Json.write(Map.of("tasks", tasks)), null);
    }

    private List<String> plannedCandidateIds(String query) {
        return switch (query) {
            case "查容量" -> List.of("cap.workspace.capacity.query");
            case "查天气" -> List.of("cap.weather.query");
            case "分配工时", "分配工时100分钟" -> List.of("cap.assign");
            case "取消", "取消100分钟的预约", "取消200分钟的预约", "取消500分钟的预约" ->
                    List.of("cap.conference.cancel", "cap.event.cancel");
            case "量子瞬移" -> List.of();
            default -> state().getRecalled().stream().map(CandidateCard::id).toList();
        };
    }

    private ToolInterruptException interrupt(String id, String name, Object answer) {
        try {
            call(id, name, "{}", answer);
        } catch (ToolInterruptException exception) {
            return exception;
        }
        throw new AssertionError("Expected interrupt for " + name);
    }

    private String call(String id, String name, String args, Object answer) {
        ToolCall tool = ToolCall.builder().id(id).name(name).arguments(args).build();
        ToolCallInputs inputs = TestInputs.tool(tool, name, args, null, null);
        Map<String, Object> extra = new HashMap<>();
        if (answer != null) {
            extra.put(InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(id, answer));
        }
        AgentCallbackContext ctx = AgentCallbackContext.builder().session(session).inputs(inputs).extra(extra).build();
        rail.beforeToolCall(ctx);
        assertThat(ctx.getExtra()).containsEntry("_skip_tool", true);
        return String.valueOf(inputs.getToolResult());
    }

    private StagePlan state() {
        return StagePlanningRail.load(session);
    }

    private static final class MemorySession implements TestSession {
        private final String id;
        private final Map<String, Object> state = new ConcurrentHashMap<>();
        private final List<Object> events = new java.util.concurrent.CopyOnWriteArrayList<>();

        private MemorySession(String id) {
            this.id = id;
        }

        @Override
        public String getSessionId() {
            return id;
        }

        @Override
        public Object getState(String key) {
            return state.get(key);
        }

        @Override
        public void updateState(Map<String, Object> values) {
            state.putAll(values);
        }

        @Override
        public void writeStream(Object output) {
            events.add(output);
        }
    }
}
