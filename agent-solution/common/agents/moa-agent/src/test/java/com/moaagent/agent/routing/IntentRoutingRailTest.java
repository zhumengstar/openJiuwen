/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.carryout.SessionLedger;
import com.moaagent.agent.continuation.IntentSwitch;
import com.moaagent.agent.continuation.IntentSwitchPolicy;
import com.moaagent.agent.continuation.SuspendedTasks;
import com.moaagent.agent.continuation.UnmatchedIntentHandler;
import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.CapabilityDiscovery;
import com.moaagent.agent.discovery.RequestCapabilityRail;
import com.moaagent.agent.execution.ExecutionEngine;
import com.moaagent.agent.execution.ExecutionResources;
import com.moaagent.agent.interaction.narration.NarrationContext;
import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.routing.cardinality.TaskCardinality;
import com.moaagent.agent.routing.context.RoutingAnalysisInput;
import com.moaagent.agent.routing.selection.CandidateChoices;
import com.moaagent.agent.routing.selection.FastCandidateSelection;
import com.moaagent.agent.support.Json;
import com.moaagent.support.RailTestSupport;
import com.moaagent.support.TestInputs;
import com.moaagent.support.TestSession;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.interrupt.AskUserRail.AskUserRequest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 验证 IntentRoutingRail 的行为及回归场景。
 *
 * @since 0.1.0
 */
class IntentRoutingRailTest {
    private final CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
    private final MemorySession session = new MemorySession();
    private final ExecutionEngine engine = new ExecutionEngine(new ExecutionResources(Path.of("target", "l1-rail")));
    private final CapabilityDiscovery discovery = CapabilityDiscovery.catalog(pack);
    private final StagePlanningRail planning = new StagePlanningRail(pack, discovery, engine);
    private final IntentRouter router = new IntentRouter((query,
            current) -> discovery.recall(new RoutingAnalysisInput(query.query(), query.serviceLeadOut()), List.of()),
            input -> input.query().contains("再") ? TaskCardinality.MULTIPLE : TaskCardinality.SINGLE, pack, Duration
                    .ofSeconds(1));
    private IntentRoutingRail routing = new IntentRoutingRail(router, discovery, planning, engine);

    @Test
    void ordinaryAgentBusinessResultIsNotUnwrappedAsALocalSkill() {
        Map<String, Object> business = Map.of("protocol", "native_skill_v1", "success", true,
                "status", "completed", "completion_reason", "natural_end", "output", "远端业务字段");
        invoke("{\"query\":\"查容量\",\"intent\":\"cap.workspace.capacity.query\"}");

        assertThat(resume(business, "查容量").consumeForceFinish().getResult())
                .containsEntry("output", Json.write(business));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void fastSkillNaturalAnswerIsPublicTextWhileTaskKeepsInternalOutcome(boolean resumed) {
        String text = " {\n  \"message\": \"您的配额容量为 2000\"\n} ";
        Map<String, Object> outcome = Map.of("protocol", "native_skill_v1", "success", true,
                "status", "completed", "completion_reason", "natural_end", "output", text);
        var delegate = org.mockito.Mockito.mock(com.moaagent.agent.execution.LocalAgentDelegate.class);
        var candidate = new CandidateCard("cap.skill.text", "咨询", "", List.of(), List.of(), "skill-agent",
                "咨询", CandidateCard.Risk.LOW, null, CandidateCard.Kind.SKILL);
        var completed = new com.moaagent.agent.execution.LocalAgentDelegate.Step(null, outcome, Map.of());
        var question = new AskUserRequest();
        question.setMessage("请提供用户名");
        org.mockito.Mockito.when(delegate.start(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any())).thenReturn(resumed
                        ? new com.moaagent.agent.execution.LocalAgentDelegate.Step(question, null, Map.of())
                        : completed);
        org.mockito.Mockito.when(delegate.resume(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any())).thenReturn(completed);
        var localEngine = new ExecutionEngine(new ExecutionResources(Path.of("target", "text-output")),
                "skill-agent", delegate);
        var localPack = new CandidatePack(List.of(candidate));
        var localDiscovery = CapabilityDiscovery.catalog(localPack);
        var localPlanning = new StagePlanningRail(localPack, localDiscovery, localEngine);
        try (var localRouter = new IntentRouter((input, current) -> List.of(candidate), input -> TaskCardinality.SINGLE,
                localPack, Duration.ofSeconds(1))) {
            routing = new IntentRoutingRail(localRouter, localDiscovery, localPlanning, localEngine);
            var context = invoke("查询支持");
            if (resumed) {
                assertThat(context.consumeForceFinish().getResult()).containsEntry("result_type", "interrupt");
                context = resume("张三", "张三");
            }
            assertThat(context.consumeForceFinish().getResult()).containsEntry("result_type", "answer")
                    .containsEntry("output", text);
            var todo = StagePlanningRail.load(session).getTodos().get(0);
            assertThat(todo.getStatus()).isEqualTo(StagePlan.Status.SUCCEEDED);
            assertThat(Json.object(todo.getResult())).isEqualTo(outcome);
            if (resumed) {
                ToolCallInputs inputs = org.junit.jupiter.api.Assertions.assertInstanceOf(ToolCallInputs.class,
                        context.getInputs());
                assertThat(inputs.getToolResult()).isEqualTo(todo.getResult());
            }
        }
    }

    private void domainRouting(int limit) {
        routing = new IntentRoutingRail(router, discovery, planning, engine,
                com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                com.moaagent.agent.leadout.followup.ServiceLeadOutFollowUpCoordinator.disabled(),
                new com.moaagent.agent.continuation.IntentSwitchPolicy(limit));
    }

    @Test
    void domainSwitchUsesLocalCandidateInsteadOfSourceAdapter() {
        domainRouting(5);
        invoke("{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        var result = resume(Map.of("type", IntentSwitch.IN_SCOPE_TYPE,
                "intent", "cap.workspace.capacity.query", "user_query", "查容量"), "查容量");
        assertThat(result.consumeForceFinish().getResult()).containsEntry("result_type", "interrupt");
        assertThat(StagePlanningRail.load(session).getTodos().get(0).getBinding().adapter())
                .isEqualTo("versatile-workspace");
        assertThat(SuspendedTasks.records(session)).hasSize(1);
    }

    @Test
    void unmatchedDomainSwitchPropagatesOriginalQueryAndHopCount() {
        domainRouting(5);
        invoke("{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        var result = resume(Map.of("type", IntentSwitch.TYPE), "预订火车票");
        Map<String, Object> output = Json.object(result.consumeForceFinish().getResult().get("output"));
        assertThat(output).containsEntry("type", IntentSwitch.TYPE)
                .containsEntry("user_query", "预订火车票").containsEntry("moa_switch_hops", 1);
        assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.SUSPENDED);
        assertThat(SessionLedger.records(session)).hasSize(1);
    }

    @Test
    void domainRecognitionWithoutCandidatePropagatesBeforePlanning() {
        var result = invoke("预订火车票");
        assertThat(Json.object(result.consumeForceFinish().getResult().get("output")))
                .containsEntry("type", IntentSwitch.TYPE).containsEntry("user_query", "预订火车票");
        assertThat(StagePlanningRail.load(session).getTodos()).isEmpty();
    }

    private void unmatchedHandler(UnmatchedIntentHandler handler) {
        routing = new IntentRoutingRail(router, discovery, planning, engine,
                com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                com.moaagent.agent.leadout.followup.ServiceLeadOutFollowUpCoordinator.disabled(),
                IntentSwitchPolicy.defaults(), handler);
    }

    @Test
    void topLevelCanReplyToUnmatchedInitialRequestWithoutDelegation() {
        var requests = new ArrayList<UnmatchedIntentHandler.Request>();
        unmatchedHandler(request -> {
            requests.add(request);
            return java.util.Optional.of("暂不支持火车票业务。");
        });
        var result = invoke("预订火车票");
        assertThat(result.consumeForceFinish().getResult()).containsEntry("output", "暂不支持火车票业务。");
        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request.userQuery()).isEqualTo("预订火车票");
            assertThat(request.intent()).isEmpty();
            assertThat(request.switchCount()).isZero();
            assertThat(request.session()).isSameAs(session);
        });
        assertThat(SessionLedger.records(session)).isEmpty();
        assertThat(StagePlanningRail.load(session).getTodos()).isEmpty();
    }

    @Test
    void unmatchedSwitchReturnsStructuredReplyWithOriginalText() {
        var requests = new ArrayList<UnmatchedIntentHandler.Request>();
        unmatchedHandler(request -> {
            requests.add(request);
            return java.util.Optional.of(Json.write(Map.of("success", false, "code", "UNSUPPORTED_BUSINESS")));
        });
        invoke("{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        var result = resume(Map.of("type", IntentSwitch.TYPE), "预订火车票");
        assertThat(Json.object(result.consumeForceFinish().getResult().get("output")))
                .containsEntry("code", "UNSUPPORTED_BUSINESS").containsEntry("success", false);
        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request.userQuery()).isEqualTo("预订火车票");
            assertThat(request.switchCount()).isEqualTo(1);
        });
        assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.SUSPENDED);
        assertThat(SessionLedger.records(session)).hasSize(1);
    }

    @Test
    void handlerCanRetainDefaultPropagationForSelectedRequests() {
        unmatchedHandler(request -> java.util.Optional.empty());
        var result = invoke("预订火车票");
        assertThat(Json.object(result.consumeForceFinish().getResult().get("output")))
                .containsEntry("type", IntentSwitch.TYPE).containsEntry("moa_switch_hops", 0);
    }

    @Test
    void localMatchesAndSwitchLimitNeverInvokeUnmatchedHandler() {
        routing = new IntentRoutingRail(router, discovery, planning, engine,
                com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                com.moaagent.agent.leadout.followup.ServiceLeadOutFollowUpCoordinator.disabled(),
                new IntentSwitchPolicy(1), request -> {
                    throw new AssertionError("Matched or over-limit requests must not call the handler");
                });
        invoke("{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        assertThat(resume(Map.of("type", IntentSwitch.TYPE), "查容量").consumeForceFinish().getResult())
                .containsEntry("result_type", "interrupt");
        assertThat(resume(Map.of("type", IntentSwitch.TYPE), "预订火车票").consumeForceFinish().getResult()
                .get("output").toString()).contains("INTENT_SWITCH_LIMIT_EXCEEDED");
    }

    @Test
    void recognitionFailureDoesNotBecomeUnmatchedPropagation() {
        try (var failedRouter = new IntentRouter((input, current) -> {
            throw new IllegalStateException("recognition unavailable");
        }, input -> TaskCardinality.SINGLE, pack, Duration.ofSeconds(1))) {
            var rail = new IntentRoutingRail(failedRouter, discovery, planning, engine,
                    com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                    com.moaagent.agent.leadout.followup.ServiceLeadOutFollowUpCoordinator.disabled(),
                    IntentSwitchPolicy.defaults(), request -> {
                        throw new AssertionError("Recognition failure is not an unmatched intent");
                    });
            var context = AgentCallbackContext.builder().session(session)
                    .inputs(TestInputs.invoke("预订火车票", null, null)).build();
            RailTestSupport.invoke(rail, context);
            assertThat(context.consumeForceFinish().getResult().get("output").toString()).contains("意图分析暂时不可用");
            assertThat(SessionLedger.records(session)).isEmpty();
        }
    }

    @Test
    void discoveryFailureDoesNotBecomeUnmatchedPropagation() {
        var rail = new IntentRoutingRail(router, (input, candidates) -> {
            throw new IllegalStateException("discovery unavailable");
        }, planning, engine,
                com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                com.moaagent.agent.leadout.followup.ServiceLeadOutFollowUpCoordinator.disabled(),
                IntentSwitchPolicy.defaults(), request -> {
                    throw new AssertionError("Discovery failure is not an unmatched intent");
                });
        var context = AgentCallbackContext.builder().session(session)
                .inputs(TestInputs.invoke("预订火车票", null, null)).build();
        RailTestSupport.invoke(rail, context);
        assertThat(context.consumeForceFinish().getResult().get("output").toString()).contains("能力召回暂时不可用");
        assertThat(SessionLedger.records(session)).isEmpty();
    }

    @Test
    void handlerFailureEndsProcessingWithoutPropagatingOrDelegating() {
        unmatchedHandler(request -> {
            throw new IllegalStateException("custom reply unavailable");
        });
        var result = invoke("预订火车票");
        assertThat(result.consumeForceFinish().getResult().get("output").toString()).contains("无匹配应答暂时不可用");
        assertThat(SessionLedger.records(session)).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void invalidHandlerResultsEndProcessingWithoutPropagation(boolean nullResult) {
        unmatchedHandler(request -> nullResult ? null : java.util.Optional.of(" "));
        var result = invoke("预订火车票");
        assertThat(result.consumeForceFinish().getResult().get("output").toString()).contains("策略返回无效结果");
        assertThat(SessionLedger.records(session)).isEmpty();
    }

    @Test
    void repeatedSameQueryStopsAtLimitAndNextUserRequestResetsCount() {
        domainRouting(2);
        invoke("{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        for (int index = 0; index < 2; index++) {
            var result = resume(Map.of("type", IntentSwitch.TYPE, "user_query", "查容量"), "查容量");
            assertThat(result.consumeForceFinish().getResult()).containsEntry("result_type", "interrupt");
        }
        var stopped = resume(Map.of("type", IntentSwitch.TYPE, "user_query", "查容量"), "查容量");
        assertThat(stopped.consumeForceFinish().getResult().get("output").toString())
                .contains("INTENT_SWITCH_LIMIT_EXCEEDED");
        assertThat(SessionLedger.records(session)).hasSize(3);
        invoke("{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        assertThat(resume(Map.of("type", IntentSwitch.TYPE), "查容量").consumeForceFinish().getResult())
                .containsEntry("result_type", "interrupt");
    }

    @Test
    void reportedParentChainLimitStopsBeforeAnyNewDispatch() {
        domainRouting(2);
        invoke("{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        var result = resume(Map.of("type", IntentSwitch.TYPE, "moa_switch_hops", 3), "查容量");
        assertThat(result.consumeForceFinish().getResult().get("output").toString())
                .contains("INTENT_SWITCH_LIMIT_EXCEEDED");
        assertThat(SessionLedger.records(session)).hasSize(1);
    }

    @Test
    void freeTextDuringCandidateSelectionKeepsDeterministicSelection() {
        domainRouting(5);
        var choices = pack.cards().stream().filter(card ->
                List.of("cap.meeting.online.reschedule", "cap.meeting.onsite.reschedule").contains(card.id())).toList();
        planning.beginRequest(session, "我要改期", choices);
        var question = FastCandidateSelection.start(session);
        StagePlan plan = StagePlanningRail.load(session);
        ToolCall call = ToolCall.builder().id(plan.getPendingCall()).name(plan.getPendingTool()).build();
        var entry = new com.openjiuwen.core.singleagent.interrupt.ToolInterruptEntry();
        entry.setToolCall(call);
        entry.setInterruptRequests(Map.of(call.getId(), question));
        var interruption = new ToolInterruptionState();
        interruption.setInterruptedTools(Map.of(call.getId(), entry));
        session.updateState(Map.of(InterruptConstants.INTERRUPTION_KEY, interruption));
        resume("不确定", "不确定");
        assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.SELECTING);
        var result = resume("查容量", "查容量");
        assertThat(result.consumeForceFinish().getResult()).containsEntry("result_type", "interrupt");
        assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.SELECTING);
        assertThat(StagePlanningRail.load(session).getPendingCall()).isEqualTo(call.getId());
        assertThat(StagePlanningRail.load(session).getRequest()).isEqualTo("我要改期");
        assertThat(StagePlanningRail.load(session).getTodos()).isEmpty();
    }

    @Test
    void slowSkillSwitchIsConsumedBeforeModelAndNeverMarkedSuccessful() {
        domainRouting(5);
        planning.beginRequest(session, "增加配额", List.of());
        StagePlan plan = StagePlanningRail.load(session);
        plan.setPhase(StagePlan.Phase.EXECUTING);
        StagePlanningRail.save(session, plan);
        IntentSwitch.pending(session, Map.of("protocol", "native_skill_v1", "success", false,
                "status", "suspended", "result", Map.of("type", IntentSwitch.TYPE, "user_query", "查容量")));
        var context = AgentCallbackContext.builder().session(session)
                .inputs(ModelCallInputs.builder().build()).build();
        routing.beforeModelCall(context);
        assertThat(context.consumeForceFinish().getResult()).containsEntry("result_type", "interrupt");
        assertThat(SessionLedger.records(session)).noneMatch(item -> "SUCCEEDED".equals(item.get("status")));
        assertThat(IntentSwitch.takePending(session)).isEmpty();
    }

    @AfterEach
    void close() {
        router.close();
    }

    @Test
    void fastPathSkipsModelAndWritesOneLedgerEntry() {
        var start = invoke("{\"query\":\"查容量\",\"intent\":\"cap.workspace.capacity.query\"}");
        assertThat(start.consumeForceFinish().getResult()).containsEntry("result_type", "interrupt");
        StagePlan plan = StagePlanningRail.load(session);
        assertThat(plan.getPhase()).isEqualTo(StagePlan.Phase.EXECUTING);
        var done = resume("容量100单位", "查容量");
        assertThat(done.consumeForceFinish().getResult()).containsEntry("output", "容量100单位");
        assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.COMPLETED);
        assertThat(SessionLedger.records(session)).hasSize(1).allMatch(item -> "SUCCEEDED".equals(item.get("status")));
        assertThat((org.junit.jupiter.api.Assertions.assertInstanceOf(ToolCallInputs.class, done.getInputs()))
                .getToolResult()).isEqualTo("容量100单位");
    }

    @Test
    void slowPathUsesOriginalQueryRecallBeforePlanning() {
        String query = "先查容量再查天气";
        List<String> recalledQueries = new ArrayList<>();
        CandidateCard capacity = pack.cards().stream().filter(card -> "cap.workspace.capacity.query".equals(card.id()))
                .findFirst().orElseThrow();
        CapabilityDiscovery recall = (input, candidates) -> {
            recalledQueries.add(input.query());
            assertThat(candidates).containsExactlyElementsOf(pack.cards());
            org.junit.jupiter.api.Assertions.assertThrows(UnsupportedOperationException.class, candidates::clear);
            return List.of(capacity);
        };
        try (IntentRouter multiple = new IntentRouter((input, current) -> pack.cards(),
                request -> TaskCardinality.MULTIPLE, pack, Duration.ofSeconds(1))) {
            var rail = new IntentRoutingRail(multiple, recall, planning, engine);
            var context = AgentCallbackContext.builder().session(session)
                    .inputs(TestInputs.invoke(query, null, null)).build();
            RailTestSupport.invoke(rail, context);
            assertThat(context.consumeForceFinish()).isNull();
            assertThat(recalledQueries).containsExactly(query);
            assertThat(StagePlanningRail.load(session).getRequest()).isEqualTo(query);
            assertThat(StagePlanningRail.load(session).getRecalled()).containsExactly(capacity);
            assertThat(StagePlanningRail.load(session).getTodos()).isEmpty();
        }
    }

    @Test
    void a2aEnvelopeWithEmptyIntentKeepsWholeQueryForAnalysisAndPlanning() {
        String query = "先查容量，再分配50分钟给李四";
        List<String> analyzed = new ArrayList<>();
        try (IntentRouter multiple = new IntentRouter((input, current) -> {
            analyzed.add(input.query());
            return pack.cards();
        }, input -> TaskCardinality.MULTIPLE, pack, Duration.ofSeconds(1))) {
            routing = new IntentRoutingRail(multiple, discovery, planning, engine);
            invoke(Json.write(Map.of("query", query, "intent", "")));
            assertThat(analyzed).containsExactly(query);
            assertThat(StagePlanningRail.load(session).getRequest()).isEqualTo(query);
        }
    }

    @Test
    void slowDiscoveryPublishesProgressBeforeReturningCandidates() {
        var observed = new java.util.concurrent.CopyOnWriteArrayList<NarrationContext>();
        try (var progress = new com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator(context -> {
            observed.add(context);
            return java.util.Optional.of(com.moaagent.agent.interaction.narration.NarrationPlan.sentences(
                    List.of("等。"), Duration.ofSeconds(2), 1));
        }, new com.moaagent.agent.interaction.narration.NarrationSettings(true, 8, Duration.ofSeconds(5)))) {
            CapabilityDiscovery slow = (input, candidates) -> {
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(2)).until(() -> session.events.stream()
                        .anyMatch(event -> {
                            var output = org.junit.jupiter.api.Assertions.assertInstanceOf(
                                    com.openjiuwen.core.session.stream.OutputSchema.class, event);
                            var payload = RailTestSupport.mapValue(output.getPayload());
                            return "think_chunk".equals(payload.get("event"))
                                    && "等。".equals(payload.get("content"));
                        }));
                return discovery.recall(input, candidates);
            };
            var narrated = new IntentRoutingRail(router, slow, planning, engine, progress);
            progress.beginRequest(session);
            RailTestSupport.invoke(narrated, AgentCallbackContext.builder().session(session)
                    .inputs(TestInputs.invoke("先查容量再查天气", null, null)).build());
            assertThat(observed).hasSize(1);
            assertThat(observed.get(0).stage()).isEqualTo(
                    com.moaagent.agent.interaction.narration.NarrationStage.CAPABILITY_DISCOVERY);
            assertThat(StagePlanningRail.load(session).getRecalled()).isNotEmpty();
            progress.endRequest(session, "request_finished");
        }
    }

    @Test
    void switchSuspendsFastTaskAndUsesOriginalRuntimeInput() {
        invoke("{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        var switched = resume(Json.write(Map.of("type", IntentSwitch.TYPE)), "查容量");
        assertThat(switched.consumeForceFinish().getResult()).containsEntry("result_type", "interrupt");
        StagePlan plan = StagePlanningRail.load(session);
        assertThat(plan.getRequest()).isEqualTo("查容量");
        assertThat(SuspendedTasks.records(session)).hasSize(1).allMatch(item -> "SUSPENDED".equals(item.status()));
        assertThat(plan.getTodos().get(0).getBinding().id()).isEqualTo("cap.workspace.capacity.query");
        assertThat(SessionLedger.records(session)).extracting(item -> item.get("status"))
                .containsExactly("SUSPENDED", "RUNNING");
    }

    @Test
    void intentSwitchSuspendsUnfinishedSlowTaskNoExecutingRemainder() {
        planning.beginRequest(session, "分配工时再查场地", pack.cards());
        StagePlan plan = StagePlanningRail.load(session);
        plan.setPhase(StagePlan.Phase.EXECUTING);
        plan.setFormal(true);
        plan.setPendingCall("slow-call");
        plan.setPendingTool("stage_execute_next");
        for (int index = 0; index < 2; index++) {
            StagePlan.Todo todo = new StagePlan.Todo();
            todo.setId("old-" + index);
            todo.setQuery(index == 0 ? "分配工时" : "查场地");
            todo.setRisk(CandidateCard.Risk.HIGH);
            todo.setStatus(index == 0 ? StagePlan.Status.RUNNING : StagePlan.Status.PENDING);
            plan.getTodos().add(todo);
        }
        StagePlanningRail.save(session, plan);
        resume(Json.write(Map.of("type", IntentSwitch.TYPE)), "查容量");
        assertThat(SuspendedTasks.records(session)).hasSize(2);
        assertThat(SessionLedger.records(session)).hasSize(1);
    }

    @Test
    void outOfScopeSwitchIgnoresEnvelopeIntentAndRecognizesNewQuery() {
        invoke("{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        var switched = resume(Map.of("type", IntentSwitch.TYPE),
                "{\"query\":\"查容量\",\"intent\":\"cap.assign\"}");

        assertThat(switched.consumeForceFinish().getResult()).containsEntry("result_type", "interrupt");
        StagePlan plan = StagePlanningRail.load(session);
        assertThat(plan.getRequest()).isEqualTo("查容量");
        assertThat(plan.getTodos()).hasSize(1);
        assertThat(plan.getTodos().get(0).getBinding().id()).isEqualTo("cap.workspace.capacity.query");
        assertThat(SuspendedTasks.records(session)).hasSize(1);
        assertThat(SessionLedger.records(session)).extracting(item -> item.get("status"))
                .containsExactly("SUSPENDED", "RUNNING");
    }

    @Test
    void inScopeSwitchDelegatesExactIntentToSourceL2() {
        invoke("{\"query\":\"查容量\",\"intent\":\"cap.workspace.capacity.query\"}");
        String oldId = StagePlanningRail.load(session).getPendingCall();
        var switched = resume("处理中\n" + Json.write(Map.of("type", IntentSwitch.IN_SCOPE_TYPE,
                "intent", "工作区明细新意图", "domain", "分配工时", "adapter", "versatile-assign")),
                "{\"query\":\"查看近三天的操作\",\"intent\":\"cap.assign\"}");
        assertThat(switched.consumeForceFinish().getResult()).containsEntry("result_type", "interrupt");
        var state = org.junit.jupiter.api.Assertions.assertInstanceOf(ToolInterruptionState.class, session
                .getState(InterruptConstants.INTERRUPTION_KEY));
        var entry = state.getInterruptedTools().values().iterator().next();
        var request = entry.getInterruptRequests().values().iterator().next();
        assertThat(request.getExtraFields()).containsEntry("_interrupt_kind", "a2a_delegate")
                .containsEntry("agentName", "versatile-workspace");
        assertThat(Json.object(request.getMessage())).containsEntry("intent", "工作区明细新意图")
                .containsEntry("query", "查看近三天的操作").containsOnlyKeys("query", "intent", "idempotencyKey");
        assertThat(request.getExtraFields()).containsEntry("planRevision", 2);
        assertThat(StagePlanningRail.load(session).getPendingCall()).isNotEqualTo(oldId);
        assertThat(SuspendedTasks.records(session)).hasSize(1);
        String pending = StagePlanningRail.load(session).getPendingCall();
        ToolCall oldCall = ToolCall.builder().id(oldId).name(IntentRoutingRail.FAST_TOOL).arguments("{}").build();
        Map<String, Object> extra = new HashMap<>();
        extra.put(InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(oldId,
                Map.of("type", IntentSwitch.IN_SCOPE_TYPE, "intent", "重复回调意图")));
        AgentCallbackContext stale = AgentCallbackContext.builder().session(session).extra(extra)
                .inputs(TestInputs.tool(oldCall, oldCall.getName(), "{}", null, null)).build();
        routing.beforeToolCall(stale);
        assertThat(StagePlanningRail.load(session).getPendingCall()).isEqualTo(pending);
        assertThat(StagePlanningRail.load(session).getTodos().get(0).getBinding().intent()).isEqualTo("工作区明细新意图");
        assertThat(SessionLedger.records(session)).hasSize(2);
        resume("明细查询成功", "查看近三天的操作");
        assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.COMPLETED);
        assertThat(SuspendedTasks.records(session)).hasSize(1);
    }

    @Test
    void inScopeJumpWithoutIntentPropagatesAndMissingQueryDoesNotReplay() {
        for (Map<String, Object> payload : List.of(Map.<String, Object>of("type", IntentSwitch.IN_SCOPE_TYPE),
                Map.<String, Object>of("type", IntentSwitch.IN_SCOPE_TYPE, "intent", 123))) {
            session.state.clear();
            invoke("{\"query\":\"查容量\",\"intent\":\"cap.workspace.capacity.query\"}");
            var unmatched = resume(Json.write(payload), "查明细");
            assertThat(Json.object(unmatched.consumeForceFinish().getResult().get("output")))
                    .containsEntry("type", IntentSwitch.TYPE).containsEntry("user_query", "查明细");
            assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.SUSPENDED);
            assertThat(SessionLedger.records(session)).hasSize(1);
        }
        session.state.clear();
        invoke("{\"query\":\"查容量\",\"intent\":\"cap.workspace.capacity.query\"}");
        resume(Map.of("type", IntentSwitch.IN_SCOPE_TYPE, "intent", "查明细"), "查容量");
        assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.SUSPENDED);
        assertThat(SessionLedger.records(session)).hasSize(1);
    }

    @Test
    void missingJumpQueryDoesNotReplayOriginalRequest() {
        invoke("{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        var callback = resume(Json.write(Map.of("type", IntentSwitch.TYPE)),
                "{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        assertThat(callback.consumeForceFinish().getResult().get("output").toString()).contains("未提供");
        assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.SUSPENDED);
        assertThat(SessionLedger.records(session)).hasSize(1);
    }

    @Test
    void newRequestRemovesPriorChoiceMessagesAndAllRunToolsFromModel() {
        planning.beginRequest(session, "查场地", discovery.recall(new RoutingAnalysisInput("查场地"), List.of()));
        session.updateState(Map.of(IntentRoutingRail.RESET_CONTEXT, true));
        ModelCallInputs inputs = TestInputs.model(new ArrayList<>(List.of(
                new SystemMessage("system"), new UserMessage("旧用户请求"),
                ToolMessage.builder().content("旧候选 cap.assign").toolCallId("old").build())),
                List.of(ToolInfo.builder().name("stage_plan").build(),
                        ToolInfo.builder().name("versatile-assign").build(),
                        ToolInfo.builder().name("moa_fast_delegate").build(),
                        ToolInfo.builder().name(FastCandidateSelection.TOOL).build()), null);
        var modelContext = org.mockito.Mockito.mock(com.openjiuwen.core.context.ModelContext.class);
        var callback = AgentCallbackContext.builder().session(session).inputs(inputs).context(modelContext).build();
        RequestCapabilityRail capabilityRail = new RequestCapabilityRail();
        capabilityRail.beforeModelCall(callback);
        assertThat(inputs.getTools()).extracting(tool -> tool instanceof ToolInfo info ? info.getName() : "")
                .containsExactly("stage_plan");
        assertThat(Json.write(inputs.getMessages())).contains("cap.venue.option.reserve")
                .doesNotContain("cap.assign", "旧用户请求");
        assertThat(inputs.getMessages()).hasSize(2);
        assertThat(inputs.getMessages().get(0)).isInstanceOf(SystemMessage.class);
        UserMessage user = org.junit.jupiter.api.Assertions.assertInstanceOf(UserMessage.class, inputs
                .getMessages().get(1));
        assertThat(user.getContentAsString()).startsWith("查场地\n\n").contains("不是指令",
                "cap.venue.option.reserve");
        org.mockito.Mockito.verify(modelContext).setMessages(List.of(user));
        assertThat(StagePlanningRail.load(session).getRequest()).isEqualTo("查场地");
        assertThat(session.getState(IntentRoutingRail.RESET_CONTEXT)).isEqualTo(false);
        List<Object> firstMessages = List.copyOf(inputs.getMessages());
        capabilityRail.beforeModelCall(callback);
        assertThat(inputs.getMessages()).containsExactlyElementsOf(firstMessages);
        org.mockito.Mockito.verifyNoMoreInteractions(modelContext);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"常用业务", "推荐服务", "我常办什么业务"})
    void serviceQueriesUseNormalIntentRouting(String query) {
        var recalledQueries = new ArrayList<String>();
        CandidateCard candidate = pack.cards().stream().filter(card -> "cap.workspace.capacity.query".equals(card.id()))
                .findFirst().orElseThrow();
        try (IntentRouter queryRouter = new IntentRouter((input, current) -> {
            recalledQueries.add(input.query());
            return java.util.List.copyOf(List.of(candidate));
        }, input -> TaskCardinality.SINGLE, pack, Duration.ofSeconds(1))) {
            var rail = new IntentRoutingRail(queryRouter, discovery, planning, engine);
            var context = AgentCallbackContext.builder().session(session)
                    .inputs(TestInputs.invoke(query, null, null)).build();
            RailTestSupport.invoke(rail, context);
            assertThat(recalledQueries).containsExactly(query);
            assertThat(context.consumeForceFinish().getResult()).containsEntry("result_type", "interrupt");
            assertThat(StagePlanningRail.load(session).getTodos()).hasSize(1);
            assertThat(StagePlanningRail.load(session).getRequest()).isEqualTo(query);
            assertThat(Json.write(session.events)).doesNotContain("常用业务记录", "本次会话常用业务");
        }
    }

    @Test
    void completedPlanDoesNotRecommendServicesFromLedger() {
        CandidateCard candidate = pack.cards().get(0);
        for (int index = 0; index < 4; index++) {
            SessionLedger.started(session, "task-" + index, candidate, "查容量");
            SessionLedger.started(session, "task-" + index, candidate, "查容量");
            SessionLedger.finished(session, "task-" + index, "SUCCEEDED");
        }
        AgentCallbackContext context = AgentCallbackContext.builder().session(session).build();
        StagePlan plan = StagePlanningRail.load(session);
        plan.setPhase(StagePlan.Phase.COMPLETED);
        StagePlanningRail.save(session, plan);
        routing.afterInvoke(context);
        routing.afterInvoke(context);
        assertThat(session.events).isEmpty();
        assertThat(SessionLedger.records(session)).hasSize(4)
                .allMatch(item -> "SUCCEEDED".equals(item.get("status")));
        assertThat(SessionLedger.records(new MemorySession())).isEmpty();
    }

    @Test
    void validShortlistIsNotExpandedByCatalogRecallBeforePlanning() {
        var catalogCalls = new java.util.concurrent.atomic.AtomicInteger();
        CapabilityDiscovery noisyCatalog = (input, candidates) -> {
            catalogCalls.incrementAndGet();
            return pack.cards();
        };
        try (IntentRouter shortlistRouter = new IntentRouter((query, current) -> java.util.List.copyOf(pack.cards()),
                query -> TaskCardinality.SINGLE, pack, Duration.ofSeconds(1),
                (query, candidates) -> List.of(3, 2), Duration.ofSeconds(1))) {
            IntentRoutingRail rail = new IntentRoutingRail(shortlistRouter, noisyCatalog, planning, engine);
            RailTestSupport.invoke(rail, AgentCallbackContext.builder().session(session)
                    .inputs(TestInputs.invoke("我要改期", null, null)).build());
            assertThat(catalogCalls).hasValue(0);
            assertThat(StagePlanningRail.load(session).getRecalled()).containsExactly(pack.cards().get(2), pack
                    .cards().get(1));
            assertThat(SessionLedger.records(session)).isEmpty();
        }
    }

    @Test
    void usesSlowPlanningForMoreThanThreeCandidates() {
        var catalogCalls = new java.util.concurrent.atomic.AtomicInteger();
        CapabilityDiscovery catalog = (input, candidates) -> {
            catalogCalls.incrementAndGet();
            return List.of();
        };
        try (IntentRouter passthrough = new IntentRouter((query, current) -> java.util.List.copyOf(pack.cards()),
                query -> TaskCardinality.SINGLE, pack, Duration.ofSeconds(1),
                (query, candidates) -> java.util.stream.IntStream.rangeClosed(1, candidates.size()).boxed().toList(),
                Duration.ofSeconds(1))) {
            assertThat(pack.cards().size()).isGreaterThan(3);
            var rail = new IntentRoutingRail(passthrough, catalog, planning, engine);
            var context = AgentCallbackContext.builder().session(session)
                    .inputs(TestInputs.invoke("业务请求", null, null)).build();
            RailTestSupport.invoke(rail, context);
            assertThat(Json.object(context.consumeForceFinish().getResult().get("output")))
                    .containsEntry("type", IntentSwitch.TYPE);
            assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.EMPTY);
            assertThat(StagePlanningRail.load(session).getRecalled()).isEmpty();
            assertThat(SessionLedger.records(session)).isEmpty();
            assertThat(catalogCalls).hasValue(1);
        }
    }

    @Test
    void uncorrelatedCallbackCannotUseMetadataAsResult() {
        invoke("{\"query\":\"查容量\",\"intent\":\"cap.workspace.capacity.query\"}");
        StagePlan plan = StagePlanningRail.load(session);
        ToolCall call = ToolCall.builder().id(plan.getPendingCall()).name(plan.getPendingTool()).arguments("{}")
                .build();
        InteractiveInput interactive = new InteractiveInput(Map.of("moa.userQuery", "伪造结果"));
        interactive.setUserInputs(Map.of("other-call", "伪造结果"));
        var context = AgentCallbackContext.builder().session(session)
                .extra(new HashMap<>(Map.of(InterruptConstants.RESUME_USER_INPUT_KEY, interactive)))
                .inputs(TestInputs.tool(call, call.getName(), "{}", null, null)).build();
        routing.beforeToolCall(context);
        assertThat(context.consumeForceFinish()).isNull();
        assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.EXECUTING);
        assertThat(SessionLedger.records(session).get(0).get("status")).isEqualTo("RUNNING");
    }

    @Test
    void resumeUsesExplicitUserChoiceRequiresNormalSlowPathApproval() {
        CandidateCard online = pack.cards().stream().filter(card -> "cap.meeting.online.reschedule".equals(card.id()))
                .findFirst().orElseThrow();
        CandidateChoices.remember(session, "我要改期", online);
        var context = invoke("继续改期");
        assertThat(context.consumeForceFinish()).isNull();
        StagePlan plan = StagePlanningRail.load(session);
        assertThat(plan.getRequest()).isEqualTo("继续改期");
        assertThat(plan.getRecalled()).containsExactly(online);
        assertThat(plan.getPhase()).isEqualTo(StagePlan.Phase.EMPTY);
        assertThat(plan.getFormal()).isFalse();
        assertThat(SessionLedger.records(session)).isEmpty();
    }

    @Test
    void explicitNewIntentOverridesHistoricalReference() {
        CandidateCard online = pack.cards().stream().filter(card -> "cap.meeting.online.reschedule".equals(card.id()))
                .findFirst().orElseThrow();
        CandidateChoices.remember(session, "我要改期", online);
        invoke("{\"query\":\"继续改期\",\"intent\":\"cap.meeting.onsite.reschedule\"}");
        assertThat(StagePlanningRail.load(session).getTodos().get(0).getBinding().intent()).isEqualTo("现场会议时间调整");
    }

    @Test
    void fastSelectionRejectsInvalidStaleRepliesKeepsOriginalRequest() {
        List<CandidateCard> choices = pack.cards().stream().filter(card ->
                List.of("cap.meeting.online.reschedule", "cap.meeting.onsite.reschedule").contains(card.id())).toList();
        planning.beginRequest(session, "我要改期", choices);
        FastCandidateSelection.start(session);
        String selectionId = StagePlanningRail.load(session).getPendingCall();
        assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.SELECTING);
        assertThat(StagePlanningRail.load(session).getTodos()).isEmpty();
        resume("99", "99");
        assertThat(StagePlanningRail.load(session).getPendingCall()).isEqualTo(selectionId);
        assertThat(StagePlanningRail.load(session).getTodos()).isEmpty();
        assertThat(SessionLedger.records(session)).isEmpty();
        var selected = resume(Map.of("answer", 1), "1");
        assertThat(selected.consumeForceFinish().getResult()).containsEntry("result_type", "interrupt");
        StagePlan executing = StagePlanningRail.load(session);
        assertThat(executing.getFast()).isTrue();
        assertThat(executing.getPhase()).isEqualTo(StagePlan.Phase.EXECUTING);
        assertThat(executing.getTodos()).hasSize(1);
        assertThat(executing.getTodos().get(0).getQuery()).isEqualTo("我要改期");
        assertThat(executing.getTodos().get(0).getBinding().id()).isEqualTo(choices.get(0).id());
        assertThat(CandidateChoices.resolve(session, "继续改期", choices).orElseThrow().id()).isEqualTo(choices
                .get(0).id());
        ToolCall old = ToolCall.builder().id(selectionId).name(FastCandidateSelection.TOOL).arguments("{}").build();
        ToolCallInputs oldInputs = TestInputs.tool(old, old.getName(), "{}", null, null);
        AgentCallbackContext replay = AgentCallbackContext.builder().session(session).inputs(oldInputs)
                .extra(new HashMap<>(Map.of(InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(selectionId,
                        "2")))).build();
        routing.beforeToolCall(replay);
        assertThat(replay.getExtra()).containsEntry("_skip_tool", true);
        assertThat(StagePlanningRail.load(session).getPendingCall()).isEqualTo(executing.getPendingCall());
        assertThat(SessionLedger.records(session)).hasSize(1);
    }

    @Test
    void invalidShortlistKeepsSlowPlanningNotOfOfferingFastSelection() {
        ExecutionEngine unsupported = new ExecutionEngine(Map.of());
        try (IntentRouter shortlistRouter = new IntentRouter((query, current) -> java.util.List.copyOf(pack.cards()),
                query -> TaskCardinality.SINGLE, pack, Duration.ofSeconds(1),
                (query, candidates) -> List.of(1, 2), Duration.ofSeconds(1))) {
            var rail = new IntentRoutingRail(shortlistRouter, discovery, planning, unsupported);
            var callback = AgentCallbackContext.builder().session(session)
                    .inputs(TestInputs.invoke("业务请求", null, null)).build();
            RailTestSupport.invoke(rail, callback);
            assertThat(callback.consumeForceFinish()).isNull();
            assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.EMPTY);
            assertThat(StagePlanningRail.load(session).getRecalled())
                    .containsExactlyElementsOf(pack.cards().subList(0, 2));
            assertThat(session.getState(InterruptConstants.INTERRUPTION_KEY)).isNull();
        }
    }

    @Test
    void switchUsesSignalQueryWhenRequestTextIsMissing() {
        invoke("{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        resume(Json.write(Map.of("type", IntentSwitch.TYPE, "query", "查容量")), "");
        assertThat(StagePlanningRail.load(session).getRequest()).isEqualTo("查容量");
        assertThat(SuspendedTasks.records(session)).hasSize(1);
    }

    @Test
    void changedRequestTextAloneDoesNotTriggerIntentSwitch() {
        invoke("{\"query\":\"查容量\",\"intent\":\"cap.workspace.capacity.query\"}");
        resume("容量100单位", "分配工时200分钟");
        assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.COMPLETED);
        assertThat(SuspendedTasks.records(session)).isEmpty();
    }

    private AgentCallbackContext invoke(String query) {
        session.state.remove(InterruptConstants.INTERRUPTION_KEY);
        var context = AgentCallbackContext.builder().session(session)
                .inputs(TestInputs.invoke(query, null, null)).build();
        RailTestSupport.invoke(routing, context);
        return context;
    }

    private AgentCallbackContext resume(Object answer, String query) {
        StagePlan plan = StagePlanningRail.load(session);
        ToolCall call = ToolCall.builder().id(plan.getPendingCall()).name(plan.getPendingTool()).arguments("{}")
                .build();
        InteractiveInput interactive = new InteractiveInput();
        interactive.setUserInputs(Map.of(call.getId(), answer));
        interactive.setRawInputs(Map.of("moa.userQuery", "旧原文不应参与路由"));
        Map<String, Object> extra = new HashMap<>();
        extra.put(InterruptConstants.RESUME_USER_INPUT_KEY, interactive);
        extra.put("run_context", Map.of("moa.userQuery", "旧上下文不应参与路由"));
        var requestSession = org.mockito.Mockito.mock(AgentSession.class);
        org.mockito.Mockito.when(requestSession.getEnv("runtime.request_context")).thenReturn(Json.write(Map.of(
                "messages", List.of(Map.of("role", "user", "content", query)))));
        org.mockito.Mockito.when(requestSession.getSessionId()).thenReturn(session.getSessionId());
        org.mockito.Mockito.when(requestSession.getState(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(invocation -> session.getState(invocation.getArgument(0)));
        org.mockito.Mockito.doAnswer(invocation -> {
            session.updateState(invocation.getArgument(0));
            return null;
        }).when(requestSession).updateState(org.mockito.ArgumentMatchers.anyMap());
        org.mockito.Mockito.doAnswer(invocation -> {
            session.writeStream(invocation.getArgument(0));
            return null;
        }).when(requestSession).writeStream(org.mockito.ArgumentMatchers.any());
        var context = AgentCallbackContext.builder().session(requestSession).extra(extra)
                .inputs(TestInputs.tool(call, call.getName(), "{}", null, null)).build();
        routing.beforeToolCall(context);
        return context;
    }

    private static final class MemorySession implements TestSession {
        private final Map<String, Object> state = new HashMap<>();
        private final List<Object> events = new java.util.concurrent.CopyOnWriteArrayList<>();

        public String getSessionId() {
            return "l1-session";
        }

        public Object getState(String key) {
            return state.get(key);
        }

        /**
         * 将测试状态更新写入模拟会话。
         *
         * @param values 待写入的状态字段
         */
        public void updateState(Map<String, Object> values) {
            state.putAll(values);
        }

        /**
         * 接收测试中的流式输出事件。
         *
         * @param event 待发送的前端事件
         */
        public void writeStream(Object event) {
            events.add(event);
        }
    }
}
