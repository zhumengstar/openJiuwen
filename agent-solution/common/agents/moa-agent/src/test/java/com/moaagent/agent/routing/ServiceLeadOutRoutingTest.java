/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.CapabilityDiscovery;
import com.moaagent.agent.discovery.RequestCapabilityRail;
import com.moaagent.agent.execution.ExecutionEngine;
import com.moaagent.agent.execution.ExecutionResources;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.leadout.ServiceLeadOut;
import com.moaagent.agent.leadout.ServiceLeadOutItem;
import com.moaagent.agent.leadout.followup.ServiceLeadOutFollowUpCoordinator;
import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.routing.cardinality.TaskCardinality;
import com.moaagent.agent.routing.context.IntentHandoff;
import com.moaagent.agent.routing.context.RoutingAnalysisInput;
import com.moaagent.agent.routing.recognition.IntentRecognition;
import com.moaagent.agent.support.Json;
import com.moaagent.support.RailTestSupport;
import com.moaagent.support.TestInputs;
import com.moaagent.support.TestSession;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 验证 ServiceLeadOutRouting 的行为与回归场景。
 *
 * @since 0.1.0
 */
class ServiceLeadOutRoutingTest {
    private final CandidateCard offered = card("cap.next", "下一项服务", "original-l2");
    private final CandidateCard conversation = card("cap.conversation", "业务咨询", "original-l2");
    private final CandidateCard unrelated = card("cap.other", "其他业务", "other-l2");
    private final CandidatePack pack = new CandidatePack(List.of(offered, conversation, unrelated));
    private final MemorySession session = new MemorySession();
    private final ServiceLeadOutFollowUpCoordinator followUp = new ServiceLeadOutFollowUpCoordinator(
            new ServiceLeadOutFollowUpCoordinator.Settings(true, Duration.ofMinutes(5)));
    private final CapabilityDiscovery discovery = CapabilityDiscovery.catalog(pack);
    private final ExecutionEngine engine = new ExecutionEngine(new
            ExecutionResources(Path.of("target/followup-routing")));
    private final StagePlanningRail planning = new StagePlanningRail(pack, discovery, engine);

    @Test
    void associatedReplyUsesNormalAnalysisAndOriginalQuery() {
        offer();
        try (var router = router((input, current) -> {
            assertThat(input.query()).isEqualTo("好的");
            assertThat(Json.write(input.serviceLeadOut())).contains("展示内容", "private-decline");
            assertThat(Json.write(IntentHandoff.modelProjection(input.serviceLeadOut())))
                    .doesNotContain("private-decline");
            return java.util.List.copyOf(List.of(offered));
        })) {
            invoke(router, "好的");
        }
        assertThat(Json.object(request().getMessage())).containsEntry("query", "好的");
        assertThat(handoff().serviceLeadOut()).containsEntry("reply", "好的");
        assertThat(StagePlanningRail.load(session).getRequest()).isEqualTo("好的");
        assertThat(followUp.snapshot(session).orElseThrow().sourceTask()).isEqualTo("v1-todo-1");
    }

    @Test
    void unknownCardinalityPreservesCandidatesAndDisplayedContext() {
        offer();
        List<CandidateCard> recognized = List.of(unrelated, offered, conversation);
        CapabilityDiscovery contextual = (input, candidates) -> {
            assertThat(input.query()).isEqualTo("好的");
            assertThat(input.serviceLeadOut()).containsEntry("displayedText", "展示内容");
            assertThat(candidates).containsExactlyElementsOf(recognized);
            return discovery.recall(input, candidates);
        };
        try (var router = new IntentRouter((input, current) -> recognized,
                query -> TaskCardinality.UNKNOWN, pack, Duration.ofSeconds(5))) {
            assertThat(invoke(router, "好的", contextual).consumeForceFinish()).isNull();
        }
        var plan = StagePlanningRail.load(session);
        assertThat(plan.getRequest()).isEqualTo("好的");
        assertThat(plan.getRecalled()).containsExactlyElementsOf(recognized);
        assertThat(plan.getTodos()).isEmpty();
        assertThat(session.getState(InterruptConstants.INTERRUPTION_KEY)).isNull();
        var inputs = ModelCallInputs.builder().messages(List.of(
                new SystemMessage("system"), new UserMessage("上一轮查询"))).build();
        new RequestCapabilityRail().beforeModelCall(AgentCallbackContext.builder()
                .session(session).inputs(inputs).build());
        assertThat(Json.write(inputs.getMessages()))
                .contains("展示内容", "好的", offered.id(), unrelated.id())
                .doesNotContain("上一轮查询", "private-decline");
    }

    @Test
    void visibleOfferDoesNotAddCandidatesAbsentFromRecognition() {
        offer();
        try (var router = new IntentRouter((input, current) -> List.of(unrelated),
                query -> TaskCardinality.UNKNOWN, pack, Duration.ofSeconds(5))) {
            invoke(router, "处理另外一件事");
        }
        assertThat(StagePlanningRail.load(session).getRecalled()).containsExactly(unrelated);
        assertThat(session.getState(InterruptConstants.INTERRUPTION_KEY)).isNull();
    }

    @Test
    void contextualAnalysisSharesSnapshotAndSelectsOfferedFastPath() {
        offer();
        var counted = new java.util.concurrent.atomic.AtomicReference<RoutingAnalysisInput>();
        try (var router = new IntentRouter((input, current) -> {
            followUp.register(session, "new-task", display(), "新的展示内容");
            return List.of(unrelated, offered, conversation);
        }, input -> {
            assertThat(input.query()).isEqualTo("好的");
            assertThat(input.serviceLeadOut()).containsEntry("displayedText", "展示内容");
            counted.set(input);
            return TaskCardinality.SINGLE;
        }, pack, Duration.ofSeconds(5), (input, candidates) -> {
            assertThat(input).isSameAs(counted.get());
            assertThat(Json.write(input.serviceLeadOut())).contains("private-decline");
            assertThat(candidates).containsExactly(unrelated, offered, conversation);
            return List.of(2);
        }, Duration.ofSeconds(5))) {
            invoke(router, "好的");
        }
        assertThat(Json.object(request().getMessage())).containsEntry("query", "好的")
                .containsEntry("intent", offered.intent());
        assertThat(handoff().serviceLeadOut()).containsEntry("displayedText", "展示内容");
    }

    @Test
    void slowModelCanBindOneOfferAndDelegateWithContext() {
        offer();
        try (var router = new IntentRouter((input, current) -> List.of(unrelated, offered, conversation),
                input -> TaskCardinality.UNKNOWN, pack, Duration.ofSeconds(5))) {
            invoke(router, "好的");
        }
        stage("stage_plan", Json.write(Map.of("tasks", List.of(
                Map.of("query", "下一项服务", "candidate_ids", List.of(offered.id()))))));
        stage("stage_bind_next", "{}");
        assertThat(StagePlanningRail.load(session).getTodos().get(0).getBinding()).isEqualTo(offered);
        stage("stage_finalize", "{}");
        var interruption = assertThrows(ToolInterruptException.class, () -> stage("stage_execute_next", "{}"));
        var request = interruption.getRequest();
        assertThat(request.getExtraFields()).containsEntry("agentName", offered.adapter());
        assertThat(Json.object(request.getMessage())).containsEntry("query", "好的");
        var handoff = Json.MAPPER.convertValue(request.getExtraFields().get(IntentHandoff.METADATA_KEY),
                IntentHandoff.class);
        assertThat(handoff.serviceLeadOut()).containsEntry("displayedText", "展示内容").containsEntry("reply", "好的");
    }

    private void stage(String name, String arguments) {
        var call = ToolCall.builder().id(name).name(name).arguments(arguments).build();
        var inputs = TestInputs.tool(call, name, arguments, null, null);
        planning.beforeToolCall(AgentCallbackContext.builder().session(session).inputs(inputs)
                .extra(new java.util.HashMap<>()).build());
        assertThat(String.valueOf(inputs.getToolResult())).doesNotContain("\"error\"");
    }

    @Test
    void declineExecutesRecognizedConversation() {
        offer();
        try (var router = router((input, current) -> java.util.List.copyOf(List.of(conversation)))) {
            invoke(router, "不好");
        }
        assertThat(Json.object(request().getMessage())).containsEntry("query", "不好")
                .containsEntry("intent", conversation.intent());
        assertThat(handoff().serviceLeadOut()).containsEntry("reply", "不好");
        assertThat(StagePlanningRail.load(session).getTodos().get(0).getBinding()).isEqualTo(conversation);
    }

    @Test
    void unrelatedQueryPreservesExchangeAndOriginalInput() {
        offer();
        String query = "不要了，查询其他业务";
        IntentHandoff.remember(session, "old reply", Map.of("displayedText", "old display"));
        try (var router = router((input, current) -> {
            assertThat(input.query()).isEqualTo(query);
            return java.util.List.copyOf(List.of(unrelated));
        })) {
            invoke(router, query);
        }
        assertThat(Json.object(request().getMessage())).containsEntry("query", query);
        assertThat(request().getExtraFields()).containsKey(IntentHandoff.METADATA_KEY);
        assertThat(handoff().serviceLeadOut()).containsEntry("reply", query).containsEntry("displayedText", "展示内容");
        assertThat(followUp.snapshot(session).orElseThrow().sourceTask()).isEqualTo("v1-todo-1");
    }

    @Test
    void activePlanDoesNotConsumeOfferOrRunRecognition() {
        offer();
        StagePlan plan = StagePlanningRail.load(session);
        plan.setPhase(StagePlan.Phase.EXECUTING);
        StagePlanningRail.save(session, plan);
        try (var router = router((input, current) -> {
            throw new AssertionError("active plan");
        })) {
            invoke(router, "好的");
        }
        assertThat(followUp.snapshot(session)).isPresent();
        assertThat(session.getState(InterruptConstants.INTERRUPTION_KEY)).isNull();
    }

    @Test
    void recognitionUsesRequestSnapshotWithoutOverwritingReplacementOffer() throws Exception {
        offer();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var router = router((input, current) -> {
            entered.countDown();
            try {
                if (!release.await(3, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("recognition timed out");
                }
            } catch (InterruptedException exception) {
                throw new IllegalStateException(exception);
            }
            return java.util.List.copyOf(List.of(offered));
        })) {
            var pending = worker.submit(() -> invoke(router, "好的"));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            followUp.register(session, "replacement-task", display(), "新展示内容");
            release.countDown();
            pending.get(3, TimeUnit.SECONDS);
            assertThat(Json.object(request().getMessage())).containsEntry("query", "好的")
                    .containsEntry("intent", offered.intent());
            assertThat(handoff().serviceLeadOut()).containsEntry("sourceTask", "v1-todo-1")
                    .containsEntry("displayedText", "展示内容");
            assertThat(followUp.snapshot(session).orElseThrow().sourceTask()).isEqualTo("replacement-task");
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    private void offer() {
        StagePlan plan = new StagePlan();
        plan.setPhase(StagePlan.Phase.COMPLETED);
        plan.setRevision(1);
        StagePlanningRail.save(session, plan);
        followUp.register(session, "v1-todo-1", display(), "展示内容");
    }

    private ServiceLeadOut display() {
        return new ServiceLeadOut(null, "L2", null, List.of(new ServiceLeadOutItem(offered.id(), offered.name(),
                "业务服务", "BUTTON", "LOW", "private-decline", "")));
    }

    private IntentRouter router(IntentRecognition recognition) {
        return new IntentRouter(recognition, query -> TaskCardinality.SINGLE, pack, Duration.ofSeconds(5));
    }

    private AgentCallbackContext invoke(IntentRouter router, String query) {
        return invoke(router, query, discovery);
    }

    private AgentCallbackContext invoke(IntentRouter router, String query, CapabilityDiscovery capabilityDiscovery) {
        var context = AgentCallbackContext.builder().session(session)
                .inputs(TestInputs.invoke(query, null, null)).build();
        RailTestSupport.invoke(new IntentRoutingRail(router, capabilityDiscovery, planning, engine,
                ProgressNarrationCoordinator.disabled(), followUp), context);
        return context;
    }

    private com.openjiuwen.core.singleagent.interrupt.InterruptRequest request() {
        return assertInstanceOf(ToolInterruptionState.class, session.getState(InterruptConstants.INTERRUPTION_KEY))
                .getInterruptedTools().values().iterator().next().getInterruptRequests().values().iterator().next();
    }

    private IntentHandoff handoff() {
        return Json.MAPPER.convertValue(request().getExtraFields().get(IntentHandoff.METADATA_KEY),
                IntentHandoff.class);
    }

    private static CandidateCard card(String id, String title, String adapter) {
        return new CandidateCard(id, title, "", List.of(), List.of(), adapter, id, CandidateCard.Risk.LOW, null);
    }

    private static final class MemorySession implements TestSession {
        private final Map<String, Object> state = new ConcurrentHashMap<>();

        public String getSessionId() {
            return "conversation";
        }
        public Object getState(String key) {
            return state.get(key);
        }

        /**
         * 将测试状态更新写入模拟会话。
         *
         * @param values 需要合并到模拟会话中的状态字段
         */
        public void updateState(Map<String, Object> values) {
            state.putAll(values);
        }

        /**
         * 接收测试会话的流式输出。
         *
         * @param event 待发送或记录的事件
         */
        public void writeStream(Object event) { }
    }
}
