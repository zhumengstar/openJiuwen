/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.control.ActionResult;
import com.openjiuwen.studio.dsl.multiagent.control.AgentSelection;
import com.openjiuwen.studio.dsl.multiagent.control.ExecutionAction;
import com.openjiuwen.studio.dsl.multiagent.control.HierarchicalControlAgent;
import com.openjiuwen.studio.dsl.multiagent.core.ConversationHistory;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;
import com.openjiuwen.studio.dsl.multiagent.core.MemberMessageType;
import com.openjiuwen.studio.dsl.multiagent.core.Message;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;
import com.openjiuwen.studio.dsl.multiagent.runner.StandaloneRunner;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;
import com.openjiuwen.studio.dsl.multiagent.support.ScriptedAgent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * L2 §7.4 {@code HierarchicalControlAgentTest} — call loop, selection priority, handoff
 * consume-once, interrupt LIFO without consuming a call, cycle detection, response
 * classification, per-agent history isolation and the failure surfaces.
 *
 * @since 0.1.1
 */
class HierarchicalControlAgentTest {
    @AfterEach
    void cleanUp() {
        System.clearProperty("AGENT_CACHE_ENABLE");
        System.clearProperty("STREAM_FRAME_TIMEOUT");
    }

    private static StreamData output(Object data) {
        return new StreamData(1000, "success", data, "");
    }

    private static StreamData finishChunk() {
        return new StreamData(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue(), "finish",
                Map.of("answer", "done"), "");
    }

    private static StreamData handoffChunk(String target) {
        return new StreamData(StreamCode.CONTROLLER_AGENT_HANDOFF_MESSAGE.getValue(), "success",
                Map.of("target_agent", Map.of("id", target)), "");
    }

    private static StreamData interruptChunk() {
        return new StreamData(StreamCode.CONTROLLER_AGENT_INTERRUPT_MESSAGE.getValue(), "success",
                Map.of("reason", "wait user input"), "");
    }

    private static StreamData intermediateChunk(String agentId, String content) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answer", List.of(Map.of("agent_id", agentId, "content", content)));
        return new StreamData(StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue(), "success", payload, "");
    }

    private static List<Message> drain(Iterator<Message> iterator) {
        List<Message> messages = new ArrayList<>();
        while (iterator.hasNext()) {
            messages.add(iterator.next());
        }
        return messages;
    }

    private StandaloneRunner runnerWith(Map<String, ScriptedAgent> members) {
        StandaloneRunner runner = new StandaloneRunner();
        members.forEach((memberId, agent) -> runner.registerMember(memberId,
                AgentConfig.builder().id(memberId).factory(cfg -> agent).build()));
        runner.start();
        return runner;
    }

    private AgentGroupConfig config(int maxCalls) {
        return AgentGroupConfig.builder()
                .groupId("g1")
                .groupName("test-group")
                .description("test")
                .mainAgent(AgentConfig.builder().id("main").build())
                .agents(List.of(AgentConfig.builder().id("main").build(),
                        AgentConfig.builder().id("a").build(), AgentConfig.builder().id("b").build()))
                .maxAgentCalls(maxCalls)
                .build();
    }

    @Test
    void selectAgentPrefersHandoffAndConsumesItOnce() {
        StandaloneRunner runner = runnerWith(Map.of());
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main", "a", "b"), config(10), runner);
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("handoff_context", Map.of("to_agent", "a"));

        assertThat(control.selectAgent(inputs)).isEqualTo("a");
        assertThat(inputs).doesNotContainKey("handoff_context");
        // consumed → falls back to the main agent
        assertThat(control.selectAgent(inputs)).isEqualTo("main");
        runner.stop(true);
    }

    @Test
    void selectAgentKeepsInvalidHandoffContextAndFallsThrough() {
        StandaloneRunner runner = runnerWith(Map.of());
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main", "a"), config(10), runner);
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("handoff_context", Map.of("to_agent", "ghost"));

        assertThat(control.selectAgent(inputs)).isEqualTo("main");
        assertThat(inputs).containsKey("handoff_context");
        runner.stop(true);
    }

    @Test
    void interruptResumeIsLifoAndDoesNotConsumeCalls() {
        StandaloneRunner runner = runnerWith(Map.of());
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main", "a", "b"), config(10), runner);
        control.loadState(stateWithCalls(3));

        Map<String, Object> targetInfo = new HashMap<>();
        drainInterrupt(control, "a", targetInfo);
        drainInterrupt(control, "b", targetInfo);
        // repeat interrupt of "a" → dedup then re-append to the tail (most recent)
        drainInterrupt(control, "a", targetInfo);

        assertThat(control.getCurrentAgentCallsCount()).isEqualTo(0);
        assertThat(control.getInterruptedAgents()).containsExactly("b", "a");
        assertThat(control.selectAgent(Map.of())).isEqualTo("a");
        assertThat(control.selectAgent(Map.of())).isEqualTo("b");
        assertThat(control.selectAgent(Map.of())).isEqualTo("main");
        runner.stop(true);
    }

    @Test
    void detectCycleFlagsImmediateRepeatsOnly() {
        StandaloneRunner runner = runnerWith(Map.of());
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main", "a", "b"), config(10), runner);
        List<String> history = control.getCallAgentHistory();

        history.addAll(List.of("a"));
        assertThat(control.detectCycle()).isFalse();
        history.clear();

        history.addAll(List.of("a", "a"));
        assertThat(control.detectCycle()).isTrue();
        history.clear();

        history.addAll(List.of("a", "b", "a"));
        assertThat(control.detectCycle()).isFalse();
        history.clear();

        history.addAll(List.of("a", "b", "a", "b"));
        assertThat(control.detectCycle()).isTrue();
        history.clear();

        // the full tail block repeated immediately IS detected (any-length immediate repeat)
        history.addAll(List.of("a", "b", "c", "a", "b", "c"));
        assertThat(control.detectCycle()).isTrue();
        history.clear();

        // genuinely non-adjacent repetition is NOT detected (L2 D7)
        history.addAll(List.of("a", "b", "a", "c"));
        assertThat(control.detectCycle()).isFalse();
        runner.stop(true);
    }

    @Test
    void cycleCheckOverLimitForcesMainAgentOrTerminates() {
        StandaloneRunner runner = runnerWith(Map.of());
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main", "a", "b"), config(2), runner);

        // resumed overrun + cycle → force main agent with the transient flag
        control.loadState(stateWithCalls(3));
        control.getCallAgentHistory().addAll(List.of("a", "b", "a", "b"));
        AgentSelection forced = control.selectWithCycleCheck(Map.of());
        assertThat(forced.agentId()).isEqualTo("main");
        assertThat(forced.forceDefault()).isTrue();

        // resumed overrun without a cycle → terminate
        control.getCallAgentHistory().clear();
        control.getCallAgentHistory().addAll(List.of("a", "b", "c"));
        AgentSelection terminated = control.selectWithCycleCheck(Map.of());
        assertThat(terminated.agentId()).isNull();
        assertThat(terminated.forceDefault()).isFalse();

        // below the limit → plain selection
        control.loadState(stateWithCalls(0));
        AgentSelection plain = control.selectWithCycleCheck(Map.of());
        assertThat(plain.agentId()).isEqualTo("main");
        assertThat(plain.forceDefault()).isFalse();
        runner.stop(true);
    }

    @Test
    void classificationCoversEverySignal() {
        StandaloneRunner runner = runnerWith(Map.of());
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main", "a", "b"), config(10), runner);
        control.loadState(stateWithCalls(1));
        Map<String, Object> targetInfo = new HashMap<>();

        assertThat(control.handleAgentResponse("a",
                new Message(MemberMessageType.STREAM, "a", output("chunk")), targetInfo))
                .isEqualTo(new ActionResult(ExecutionAction.CONTINUE, false));

        ActionResult handoff = control.handleAgentResponse("a",
                new Message(MemberMessageType.HANDOFF, "a", handoffChunk("b")), targetInfo);
        assertThat(handoff.action()).isEqualTo(ExecutionAction.HANDOFF);
        assertThat(handoff.shouldBreak()).isFalse();
        assertThat(targetInfo).containsEntry("agent_id", "b");

        assertThat(control.handleAgentResponse("a",
                new Message(MemberMessageType.HANDOFF, "a", handoffChunk("ghost")), new HashMap<>()))
                .isEqualTo(new ActionResult(ExecutionAction.ERROR, true));

        assertThat(control.handleAgentResponse("a",
                new Message(MemberMessageType.INTERRUPT, "a", interruptChunk()), new HashMap<>()))
                .isEqualTo(new ActionResult(ExecutionAction.INTERRUPT, true));

        assertThat(control.handleAgentResponse("a",
                new Message(MemberMessageType.ERROR, "a",
                        new StreamData(StreamCode.ERROR.getValue(), "fail",
                                Map.of("message", "member failed"), "")), new HashMap<>()))
                .isEqualTo(new ActionResult(ExecutionAction.ERROR, true));

        assertThat(control.handleAgentResponse("a",
                new Message(MemberMessageType.STREAM, "a", finishChunk()), new HashMap<>()))
                .isEqualTo(new ActionResult(ExecutionAction.FINISH, true));
        assertThat(control.isTaskEnd()).isTrue();
        runner.stop(true);
    }

    @Test
    void intermediateMessageUpdatesAndReplacesHistoryPerAgent() {
        StandaloneRunner runner = runnerWith(Map.of());
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main", "a", "b"), config(10), runner);
        Map<String, Object> targetInfo = new HashMap<>();

        // seed aggregated history: b keeps its segment, a is replaced by its latest answer
        control.handleAgentResponse("a",
                new Message(MemberMessageType.STREAM, "a", intermediateChunk("b", "keep")), targetInfo);
        control.handleAgentResponse("a",
                new Message(MemberMessageType.STREAM, "a", intermediateChunk("a", "old")), targetInfo);
        Message latest = new Message(MemberMessageType.STREAM, "a", intermediateChunk("a", "new"));
        control.handleAgentResponse("a", latest, targetInfo);

        List<Map<String, Object>> msgs = control.getMessageContext().getMsgs();
        assertThat(msgs).hasSize(2);
        assertThat(msgs.get(0)).containsEntry("agent_id", "b");
        assertThat(msgs.get(1)).containsEntry("agent_id", "a");
        // aggregated history written back into the frame payload
        Map<?, ?> payload = (Map<?, ?>) latest.getData().getData();
        assertThat((List<?>) payload.get("answer")).hasSize(2);

        // per-agent isolation: only a's history is fed back to a, plus the transient flag
        Map<String, Object> runtimeContext = new LinkedHashMap<>();
        Map<String, Object> agentWorkflowContext = new LinkedHashMap<>();
        runtimeContext.put("agent_workflow_context", agentWorkflowContext);
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("runtime_context", runtimeContext);
        control.prepareAgentInputs(inputs, "a", true);
        Object chatHistory = agentWorkflowContext.get("workflow_chat_history");
        assertThat(chatHistory).isInstanceOf(ConversationHistory.class);
        if (chatHistory instanceof ConversationHistory injected) {
            assertThat(injected.getMsgs()).hasSize(1);
            assertThat(injected.getMsgs().get(0)).containsEntry("agent_id", "a");
        }
        assertThat(agentWorkflowContext).containsEntry("force_default_workflow", Boolean.TRUE);
        runner.stop(true);
    }

    @Test
    void executeNormalizesRequestChatHistoryEntries() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(finishChunk()));
        StandaloneRunner runner = runnerWith(Map.of("main", main));
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main"), config(10), runner);

        // 请求历史为原始 List 形态:tool_calls 归一为 function_call、未知键丢弃
        Map<String, Object> agentWorkflowContext = new LinkedHashMap<>();
        agentWorkflowContext.put("workflow_chat_history", List.of(Map.of(
                "role", "user", "content", "上轮", "tool_calls", List.of("tc"), "extra", "x")));
        Map<String, Object> runtimeContext = new LinkedHashMap<>();
        runtimeContext.put("agent_workflow_context", agentWorkflowContext);

        // runtime_context 走 dispatch kwargs(适配器透传形态),initMessageContext 从这里读
        drain(control.execute(Map.of("inputs", Map.of("query", "q")), null,
                Map.of("runtime_context", runtimeContext)));

        assertThat(control.getMessageContext().getMsgs()).hasSize(1);
        assertThat(control.getMessageContext().getMsgs().get(0))
                .containsEntry("role", "user").containsEntry("content", "上轮")
                .containsEntry("function_call", List.of("tc"))
                .doesNotContainKey("extra");
        runner.stop(true);
    }

    @Test
    void executeFallsBackToMainAgentAndFinishes() {
        ScriptedAgent main = new ScriptedAgent()
                .then(List.of(output("hi"), finishChunk()));
        ScriptedAgent sub = new ScriptedAgent();
        StandaloneRunner runner = runnerWith(Map.of("main", main, "a", sub));
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main", "a"), config(10), runner);

        List<Message> frames = drain(control.execute(Map.of("inputs", Map.of("query", "q")), null, Map.of()));
        assertThat(frames).hasSize(2);
        assertThat(frames.get(0).getType()).isEqualTo(MemberMessageType.STREAM);
        assertThat(frames.get(0).getAgentId()).isEqualTo("main");
        assertThat(frames.get(1).getData().getCode()).isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(main.getCalls()).isEqualTo(1);
        assertThat(sub.getCalls()).isEqualTo(0);
        assertThat(control.getCurrentAgentCallsCount()).isEqualTo(1);
        assertThat(control.isTaskEnd()).isTrue();
        assertThat(main.getReceived().get(0)).containsKey("inputs");
        runner.stop(true);
    }

    @Test
    void executeTransfersControlOnHandoff() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(handoffChunk("b")));
        ScriptedAgent b = new ScriptedAgent().then(List.of(finishChunk()));
        StandaloneRunner runner = runnerWith(Map.of("main", main, "b", b));
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main", "b"), config(10), runner);

        List<Message> frames = drain(control.execute(Map.of("inputs", "q"), null, Map.of()));
        assertThat(frames).hasSize(2);
        assertThat(frames.get(0).getType()).isEqualTo(MemberMessageType.HANDOFF);
        assertThat(frames.get(1).getType()).isEqualTo(MemberMessageType.STREAM);
        assertThat(frames.get(1).getAgentId()).isEqualTo("b");

        Map<String, Object> dispatched = b.getReceived().get(0);
        // handoff context is consumed by selectAgent BEFORE the dispatch (Python `del` parity),
        // so the target agent never sees it
        assertThat(dispatched).doesNotContainKey("handoff_context");
        // handoff context consumed after selection — main is not re-invoked
        assertThat(main.getCalls()).isEqualTo(1);
        assertThat(control.getCurrentAgentCallsCount()).isEqualTo(2);
        assertThat(control.isTaskEnd()).isTrue();
        runner.stop(true);
    }

    @Test
    void executeInterruptRollsBackCallsAndSavesStack() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(output("partial"), interruptChunk()));
        StandaloneRunner runner = runnerWith(Map.of("main", main));
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main"), config(10), runner);

        List<Message> frames = drain(control.execute(Map.of("inputs", "q"), null, Map.of()));
        assertThat(frames).hasSize(2);
        assertThat(frames.get(1).getType()).isEqualTo(MemberMessageType.INTERRUPT);
        assertThat(control.getCurrentAgentCallsCount()).isEqualTo(0);
        assertThat(control.getInterruptedAgents()).containsExactly("main");

        AgentGroupState saved = control.getState();
        assertThat(saved.getInterruptedAgents()).containsExactly("main");
        assertThat(saved.getCurrentAgentCallsCount()).isEqualTo(0);

        // LIFO resume on the next execute round
        ScriptedAgent resumed = new ScriptedAgent().then(List.of(finishChunk()));
        StandaloneRunner resumedRunner = runnerWith(Map.of("main", resumed));
        HierarchicalControlAgent resumedControl =
                new HierarchicalControlAgent(Set.of("main"), config(10), resumedRunner);
        resumedControl.loadState(saved);
        List<Message> resumedFrames = drain(resumedControl.execute(Map.of("inputs", "reply"), null, Map.of()));
        assertThat(resumedFrames).hasSize(1);
        assertThat(resumedFrames.get(0).getAgentId()).isEqualTo("main");
        resumedRunner.stop(true);
        runner.stop(true);
    }

    @Test
    void executeYieldsMaxCallsFailureWhenOverrun() {
        ScriptedAgent main = new ScriptedAgent()
                .then(List.of(output("1")))
                .then(List.of(output("2")));
        StandaloneRunner runner = runnerWith(Map.of("main", main));
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main"), config(1), runner);

        List<Message> frames = drain(control.execute(Map.of("inputs", "q"), null, Map.of()));
        assertThat(frames).hasSize(3);
        assertThat(frames.get(2).getType()).isEqualTo(MemberMessageType.ERROR);
        Map<?, ?> payload = (Map<?, ?>) frames.get(2).getData().getData();
        assertThat(payload.get("code")).isEqualTo(
                MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR.reasonCode());
        assertThat(String.valueOf(payload.get("message"))).contains("Reached maximum agent calls limit (1)");
        runner.stop(true);
    }

    @Test
    void executeAbortsPromptlyWhenTargetMemberMissing() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(handoffChunk("ghost-member")));
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> main).build());
        runner.start();
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main", "ghost-member"), config(10), runner);

        List<Message> frames = drain(control.execute(Map.of("inputs", "q"), null, Map.of()));
        assertThat(frames).hasSize(2);
        assertThat(frames.get(0).getType()).isEqualTo(MemberMessageType.HANDOFF);
        assertThat(frames.get(1).getType()).isEqualTo(MemberMessageType.ERROR);
        assertThat(String.valueOf(frames.get(1).getData().getData()))
                .contains("Target member not found: ghost-member");
        assertThat(control.getCurrentAgentCallsCount()).isEqualTo(2);
        runner.stop(true);
    }

    @Test
    void executeErrorFromMemberYieldsErrorFrameAndStops() {
        ScriptedAgent main = new ScriptedAgent().failingWith(new IllegalStateException("agent blew up"));
        StandaloneRunner runner = runnerWith(Map.of("main", main));
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main"), config(10), runner);

        List<Message> frames = drain(control.execute(Map.of("inputs", "q"), null, Map.of()));
        assertThat(frames).hasSize(1);
        assertThat(frames.get(0).getType()).isEqualTo(MemberMessageType.ERROR);
        Map<?, ?> payload = (Map<?, ?>) frames.get(0).getData().getData();
        assertThat(String.valueOf(payload.get("message"))).contains("agent blew up");
        runner.stop(true);
    }

    @Test
    void selectionPhaseFailureAttributedToControlAgent() {
        // M-11: 选择/计数阶段异常由外层 except 处理(control_agent.py:191-193)——
        // 归因 control_agent + "Error in ControlAgent execution: " 前缀
        ScriptedAgent main = new ScriptedAgent().then(List.of(output("1")));
        StandaloneRunner runner = runnerWith(Map.of("main", main));
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main"), config(10), runner) {
                    private int selections;

                    @Override
                    public String selectAgent(Map<String, Object> inputs) {
                        selections++;
                        if (selections > 1) {
                            throw new IllegalStateException("selector exploded");
                        }
                        return super.selectAgent(inputs);
                    }
                };

        List<Message> frames = drain(control.execute(Map.of("inputs", "q"), null, Map.of()));

        assertThat(frames).hasSize(2);
        assertThat(frames.get(0).getType()).isEqualTo(MemberMessageType.STREAM);
        Message error = frames.get(1);
        assertThat(error.getType()).isEqualTo(MemberMessageType.ERROR);
        assertThat(error.getAgentId()).isEqualTo(HierarchicalControlAgent.CONTROL_AGENT_ID);
        Map<?, ?> payload = (Map<?, ?>) error.getData().getData();
        assertThat(payload.get("code")).isEqualTo(
                MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR.reasonCode());
        assertThat(String.valueOf(payload.get("message")))
                .startsWith("Error in ControlAgent execution: ")
                .contains("selector exploded");
        runner.stop(true);
    }

    @Test
    void resetCountRestartsTheCounter() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(finishChunk()));
        StandaloneRunner runner = runnerWith(Map.of("main", main));
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main"), config(10), runner);
        control.loadState(stateWithCalls(9));
        control.getCallAgentHistory().addAll(List.of("main", "main"));

        drain(control.execute(Map.of("inputs", "q"), null, Map.of("reset_count", true)));
        assertThat(control.getCurrentAgentCallsCount()).isEqualTo(1);
        assertThat(control.getCallAgentHistory()).containsExactly("main");
        runner.stop(true);
    }

    @Test
    void streamFrameTimeoutDeliversErrorFrameWithoutBlockingOnStuckMember() throws Exception {
        System.setProperty("STREAM_FRAME_TIMEOUT", "1");
        CountDownLatch release = new CountDownLatch(1);
        MemberAgent stuck = new MemberAgent() {
            @Override
            public Iterator<Object> astream(Map<String, Object> message, AgentGroupSession session) {
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        try {
                            return release.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            return false;
                        }
                    }

                    @Override
                    public Object next() {
                        return new StreamData(1000, "success", "late", "");
                    }
                };
            }

            @Override
            public Object getState() {
                return null;
            }

            @Override
            public void loadState(Object state) {
            }
        };
        StandaloneRunner runner = new StandaloneRunner();
        runner.registerMember("main", AgentConfig.builder().id("main").factory(cfg -> stuck).build());
        runner.start();
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main"), config(10), runner);
        try {
            // the 1s STREAM_FRAME_TIMEOUT fires while the pump is still inside the member;
            // the error frame must be delivered without waiting on the never-completing task
            List<Message> messages = drain(control.execute("q", null, Map.of()));
            assertThat(messages).hasSize(1);
            assertThat(messages.get(0).getType()).isEqualTo(MemberMessageType.ERROR);
            assertThat(String.valueOf(messages.get(0).getData().getData()))
                    .contains("StreamHandler get stream data time out");
        } finally {
            release.countDown();
            runner.stop(true);
        }
    }

    @Test
    void intermediateMessageWithUntaggedFirstEntryPurgesUntaggedSegments() {
        StandaloneRunner runner = runnerWith(Map.of());
        HierarchicalControlAgent control =
                new HierarchicalControlAgent(Set.of("main", "a"), config(10), runner);
        control.getMessageContext().addMessages(List.of(
                Map.of("agent_id", "main", "content", "tagged"),
                Map.of("content", "untagged-old")));
        // answer[0] has no agent_id → the oracle's filter key is null → untagged segments are
        // purged, tagged ones survive
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answer", List.of(Map.of("content", "untagged-new")));
        Message message = new Message(MemberMessageType.STREAM, "a",
                new StreamData(StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue(), "success",
                        payload, ""));
        control.updateMessageContext(message);
        assertThat(control.getMessageContext().getMsgs())
                .extracting(m -> m.get("content"))
                .containsExactly("tagged", "untagged-new");
    }

    private static AgentGroupState stateWithCalls(int calls) {
        AgentGroupState state = new AgentGroupState();
        state.setCurrentAgentCallsCount(calls);
        return state;
    }

    private static void drainInterrupt(HierarchicalControlAgent control, String agentId,
            Map<String, Object> targetInfo) {
        control.handleAgentResponse(agentId,
                new Message(MemberMessageType.INTERRUPT, agentId, interruptChunk()), targetInfo);
    }
}
