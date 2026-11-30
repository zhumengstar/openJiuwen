/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multiagent.sit.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.session.AgentGroupSessionApi;
import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.control.AgentSelection;
import com.openjiuwen.studio.dsl.multiagent.control.HierarchicalControlAgent;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;
import com.openjiuwen.studio.dsl.multiagent.core.MemberMessageType;
import com.openjiuwen.studio.dsl.multiagent.core.Message;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;
import com.openjiuwen.studio.dsl.multiagent.runner.StandaloneRunner;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;
import com.openjiuwen.studio.dsl.multiagent.state.MessageQueueState;

import io.qameta.allure.Feature;
import io.qameta.allure.Story;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;

/**
 * Core selection, lifecycle, and guardrail contracts for the FEAT-031 multi-agent runtime.
 */
@Tag("component")
@Tag("multi-agent-controller")
@Tag("feat-031")
@Feature("FEAT-031: Studio DSL Java 承载")
class MultiAgentCoreControlContractTest {
    @Test
    @Story("MA-031-05-01: 01-a 注册、控制 Agent 创建与停止清理")
    @DisplayName("组启动注册全部成员并在停止时清理运行态")
    void groupStartRegistersMembersCreatesControlAndCleansUp() {
        ScriptedMember main = new ScriptedMember().then(finishFrame());
        ScriptedMember subA = new ScriptedMember().then(finishFrame());
        ScriptedMember subB = new ScriptedMember().then(finishFrame());
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(
                groupConfig("group-start", 10, main, subA, subB));

        group.start();
        StandaloneRunner runner = group.getRunner();
        try {
            assertThat(group.isRunning()).isTrue();
            assertThat(group.getControlAgent()).isNotNull();
            assertThat(runner.isRunning()).isTrue();
            assertThat(runner.getMemberInstanceManager().listMembers().keySet())
                    .containsExactlyInAnyOrder("main", "sub-a", "sub-b");
        } finally {
            group.stop();
        }

        assertThat(group.isRunning()).isFalse();
        assertThat(runner.isRunning()).isFalse();
        MessageQueueState stoppedQueueState = runner.messageQueue().getState();
        assertThat(runner.messageQueue().isStopped()).isTrue();
        assertThat(stoppedQueueState.getReceiveQueueMessages()).isEmpty();
        assertThat(stoppedQueueState.getProcessingQueueMessages()).isEmpty();
        assertThatThrownBy(() -> runner.sendMessage(
                Map.of("inputs", "after-stop"), "main", "control", null))
                .isInstanceOf(BaseError.class)
                .satisfies(error -> assertReason(error,
                        MultiAgentReasonCode.MULTI_AGENT_RUNNER_NOT_STARTED.name()));
    }

    @Test
    @Story("MA-031-05-04: 04-a 两级 LIFO 且中断不计数")
    @DisplayName("两级中断按 LIFO 恢复且回滚调用计数")
    void twoInterruptsResumeLifoWithoutConsumingCalls() {
        ControlHarness harness = controlWithStartedRunner(10);
        HierarchicalControlAgent control = harness.control();
        StandaloneRunner runner = harness.runner();
        try {
            control.loadState(stateWithCalls(2));
            control.handleAgentResponse("sub-a", interruptMessage("sub-a"), new LinkedHashMap<>());
            control.handleAgentResponse("sub-b", interruptMessage("sub-b"), new LinkedHashMap<>());

            assertThat(control.getCurrentAgentCallsCount()).isZero();
            assertThat(control.getInterruptedAgents()).containsExactly("sub-a", "sub-b");
            assertThat(control.selectAgent(Map.of())).isEqualTo("sub-b");
            assertThat(control.selectAgent(Map.of())).isEqualTo("sub-a");
            assertThat(control.selectAgent(Map.of())).isEqualTo("main");
        } finally {
            runner.stop(true);
        }
    }

    @Test
    @Story("MA-031-05-04: 04-b 同 Agent 中断去重并移到栈顶")
    @DisplayName("重复中断仅保留一个成员项并更新至栈顶")
    void repeatedInterruptDeduplicatesAndMovesAgentToTop() {
        ControlHarness harness = controlWithStartedRunner(10);
        HierarchicalControlAgent control = harness.control();
        StandaloneRunner runner = harness.runner();
        try {
            control.loadState(stateWithCalls(3));
            control.handleAgentResponse("sub-b", interruptMessage("sub-b"), new LinkedHashMap<>());
            control.handleAgentResponse("sub-a", interruptMessage("sub-a"), new LinkedHashMap<>());
            control.handleAgentResponse("sub-b", interruptMessage("sub-b"), new LinkedHashMap<>());

            assertThat(control.getInterruptedAgents()).containsExactly("sub-a", "sub-b");
            assertThat(control.selectAgent(Map.of())).isEqualTo("sub-b");
            assertThat(control.selectAgent(Map.of())).isEqualTo("sub-a");
        } finally {
            runner.stop(true);
        }
    }

    @Test
    @Story("MA-031-05-05: 05-a handoff > interrupt > main 三档裁决")
    @DisplayName("选择优先级严格为 handoff、中断栈顶、主 Agent")
    void handoffPrecedesInterruptAndMainFallback() {
        ControlHarness harness = controlWithStartedRunner(10);
        HierarchicalControlAgent control = harness.control();
        StandaloneRunner runner = harness.runner();
        try {
            control.loadState(stateWithCalls(1));
            control.handleAgentResponse("sub-a", interruptMessage("sub-a"), new LinkedHashMap<>());
            Map<String, Object> inputs = new LinkedHashMap<>();
            inputs.put("handoff_context", Map.of("to_agent", "sub-b"));

            assertThat(control.selectAgent(inputs)).isEqualTo("sub-b");
            assertThat(inputs).doesNotContainKey("handoff_context");
            assertThat(control.selectAgent(inputs)).isEqualTo("sub-a");
            assertThat(control.selectAgent(inputs)).isEqualTo("main");
        } finally {
            runner.stop(true);
        }
    }

    @Test
    @Story("MA-031-05-06: 06-a 非循环序列超限失败")
    @DisplayName("非重复调用序列超限后返回结构化失败")
    void nonCyclicSequenceOverLimitFailsWithStableReason() {
        ScriptedMember main = new ScriptedMember().then(handoffFrame("sub-a"));
        ScriptedMember subA = new ScriptedMember().then(handoffFrame("sub-b"));
        ScriptedMember subB = new ScriptedMember().then(streamFrame("limit-boundary"));
        StandaloneRunner runner = startedRunner(main, subA, subB);
        try {
            HierarchicalControlAgent control = new HierarchicalControlAgent(
                    Set.of("main", "sub-a", "sub-b"),
                    groupConfig("max-calls", 2, main, subA, subB), runner);

            List<Message> frames = drain(control.execute(
                    Map.of("request", "non-cyclic-limit"), null, Map.of()));

            assertThat(control.getCallAgentHistory()).containsExactly("main", "sub-a", "sub-b");
            assertThat(frames).isNotEmpty();
            Message failure = frames.get(frames.size() - 1);
            assertThat(failure.getType()).isEqualTo(MemberMessageType.ERROR);
            assertThat(asMap(failure.getData().getData()))
                    .containsEntry("reason", "MAX_AGENT_CALLS_EXCEEDED");
        } finally {
            runner.stop(true);
        }
    }

    @Test
    @Story("MA-031-05-07: 07-a 重复尾子串命中后强制主 Agent")
    @DisplayName("超限后重复尾序列强制主 Agent 携带默认工作流标记")
    void repeatingTailForcesMainAgentWithObservableCanary() {
        ForceDefaultCanaryMember main = new ForceDefaultCanaryMember();
        ScriptedMember subA = new ScriptedMember();
        ScriptedMember subB = new ScriptedMember();
        StandaloneRunner runner = startedRunner(main, subA, subB);
        try {
            HierarchicalControlAgent control = new HierarchicalControlAgent(
                    Set.of("main", "sub-a", "sub-b"),
                    groupConfig("cycle-detect", 2, main, subA, subB), runner);
            control.loadState(stateWithCalls(3));
            control.getCallAgentHistory().addAll(List.of("sub-a", "sub-b", "sub-a", "sub-b"));

            AgentSelection selection = control.selectWithCycleCheck(new LinkedHashMap<>());
            assertThat(selection.agentId()).isEqualTo("main");
            assertThat(selection.forceDefault()).isTrue();

            Map<String, Object> workflowContext = new LinkedHashMap<>();
            Map<String, Object> runtimeContext = new LinkedHashMap<>();
            runtimeContext.put("agent_workflow_context", workflowContext);
            Map<String, Object> inputs = new LinkedHashMap<>();
            inputs.put("runtime_context", runtimeContext);
            control.prepareAgentInputs(inputs, selection.agentId(), selection.forceDefault());

            List<Message> response = runner.sendMessage(inputs, "main", "control", null);
            assertThat(response).isNotEmpty();
            assertThat(asMap(response.get(0).getData().getData()))
                    .containsEntry("agent_id", "main")
                    .containsEntry("forced-default", true);
        } finally {
            runner.stop(true);
        }
    }

    @Test
    @Story("MA-031-05-11: 11-a 目标不存在可区分且无伪应答")
    @DisplayName("未注册目标失败时返回稳定原因且不调用已注册成员")
    void missingTargetFailsWithoutDispatchingAnotherMember() {
        ScriptedMember main = new ScriptedMember().then(streamFrame("must-not-run"));
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", memberConfig("main", main));
        runner.start();
        try {
            assertThatThrownBy(() -> runner.sendMessage(
                    Map.of("request", "missing-target"), "ghost", "control", null))
                    .isInstanceOf(CompletionException.class)
                    .hasCauseInstanceOf(BaseError.class)
                    .satisfies(error -> assertReason(error.getCause(),
                            MultiAgentReasonCode.MULTI_AGENT_TARGET_MEMBER_NOT_FOUND.name()));
            assertThat(main.calls()).isZero();
        } finally {
            runner.stop(true);
        }
    }

    private static ControlHarness controlWithStartedRunner(int maxCalls) {
        ScriptedMember main = new ScriptedMember();
        ScriptedMember subA = new ScriptedMember();
        ScriptedMember subB = new ScriptedMember();
        StandaloneRunner runner = startedRunner(main, subA, subB);
        HierarchicalControlAgent control = new HierarchicalControlAgent(
                Set.of("main", "sub-a", "sub-b"),
                groupConfig("selection", maxCalls, main, subA, subB), runner);
        return new ControlHarness(control, runner);
    }

    private static StandaloneRunner startedRunner(
            MemberAgent main, MemberAgent subA, MemberAgent subB) {
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", memberConfig("main", main));
        runner.registerMember("sub-a", memberConfig("sub-a", subA));
        runner.registerMember("sub-b", memberConfig("sub-b", subB));
        runner.start();
        return runner;
    }

    private static AgentGroupConfig groupConfig(String id, int maxCalls,
            MemberAgent main, MemberAgent subA, MemberAgent subB) {
        AgentConfig mainConfig = memberConfig("main", main);
        return AgentGroupConfig.builder()
                .groupId(id)
                .groupName(id)
                .mainAgent(mainConfig)
                .agents(List.of(mainConfig, memberConfig("sub-a", subA), memberConfig("sub-b", subB)))
                .maxAgentCalls(maxCalls)
                .build();
    }

    private static AgentConfig memberConfig(String id, MemberAgent member) {
        return AgentConfig.builder().id(id).factory(config -> member).build();
    }

    private static AgentGroupState stateWithCalls(int calls) {
        AgentGroupState state = new AgentGroupState();
        state.setCurrentAgentCallsCount(calls);
        return state;
    }

    private static Message interruptMessage(String agentId) {
        return new Message(MemberMessageType.INTERRUPT, agentId,
                new StreamData(StreamCode.CONTROLLER_AGENT_INTERRUPT_MESSAGE.getValue(),
                        "interrupt", Map.of("agent_id", agentId), ""));
    }

    private static StreamData handoffFrame(String target) {
        return new StreamData(StreamCode.CONTROLLER_AGENT_HANDOFF_MESSAGE.getValue(),
                "handoff", Map.of("target_agent", Map.of("id", target)), "");
    }

    private static StreamData streamFrame(String canary) {
        return new StreamData(StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue(),
                "stream", Map.of("canary", canary), "");
    }

    private static StreamData finishFrame() {
        return new StreamData(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue(),
                "finish", Map.of(), "");
    }

    private static List<Message> drain(Iterator<Message> iterator) {
        List<Message> frames = new ArrayList<>();
        iterator.forEachRemaining(frames::add);
        return frames;
    }

    private static Map<String, Object> asMap(Object value) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, item) -> result.put(String.valueOf(key), item));
        }
        return result;
    }

    private static void assertReason(Throwable error, String reason) {
        assertThat(error).isInstanceOf(BaseError.class);
        if (error instanceof BaseError baseError) {
            assertThat(baseError.getParams()).containsEntry("reason_code", reason);
        }
    }

    private static class ScriptedMember implements MemberAgent {
        private final List<List<Object>> scripts = new ArrayList<>();
        private int callIndex;

        ScriptedMember then(Object frame) {
            scripts.add(List.of(frame));
            return this;
        }

        @Override
        public Iterator<Object> astream(Map<String, Object> message, AgentGroupSessionApi session) {
            List<Object> frames = callIndex < scripts.size()
                    ? scripts.get(callIndex) : List.of(finishFrame());
            callIndex++;
            return frames.iterator();
        }

        @Override
        public Object getState() {
            return Map.of("calls", callIndex);
        }

        @Override
        public void loadState(Object state) {
            // Call history is observed by the test; no member state restoration is needed here.
        }

        int calls() {
            return callIndex;
        }
    }

    private static final class ForceDefaultCanaryMember extends ScriptedMember {
        @Override
        public Iterator<Object> astream(Map<String, Object> message, AgentGroupSessionApi session) {
            boolean forced = false;
            Object runtime = message == null ? null : message.get("runtime_context");
            if (runtime instanceof Map<?, ?> runtimeMap
                    && runtimeMap.get("agent_workflow_context") instanceof Map<?, ?> workflowMap) {
                forced = Boolean.TRUE.equals(workflowMap.get("force_default_workflow"));
            }
            return List.<Object>of(
                    new StreamData(StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue(),
                            "stream", Map.of("agent_id", "main", "forced-default", forced), ""),
                    finishFrame()).iterator();
        }
    }

    private record ControlHarness(HierarchicalControlAgent control, StandaloneRunner runner) {
    }
}
