/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.common.constants.Constant;
import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.studio.dsl.multiagent.bridge.MultiAgentGroupHandlerAdapter;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.core.MemberAgent;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;
import com.openjiuwen.studio.dsl.multiagent.support.ScriptedAgent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Group lifecycle, astream dispatch (STREAM/INTERRUPT/ERROR), state save/restore resume and the
 * FEAT-002 bridge adapter (L2 §7.1/§7.2 coverage).
 *
 * @since 0.1.1
 */
class HierarchicalAgentGroupTest {
    private static StreamData output(Object data) {
        return new StreamData(1000, "success", data, "");
    }

    private static StreamData finishChunk() {
        return new StreamData(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue(), "finish", Map.of(), "");
    }

    private static StreamData interruptChunk() {
        return new StreamData(StreamCode.CONTROLLER_AGENT_INTERRUPT_MESSAGE.getValue(), "success",
                Map.of("reason", "wait user input"), "");
    }

    private static StreamData errorChunk(String message) {
        return new StreamData(StreamCode.ERROR.getValue(), "fail", Map.of("message", message, "code",
                MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR.reasonCode()), "");
    }

    private static List<Object> drain(Iterator<Object> frames) {
        List<Object> drained = new ArrayList<>();
        while (frames.hasNext()) {
            drained.add(frames.next());
        }
        return drained;
    }

    private static AgentGroupConfig config(String groupId, ScriptedAgent main, ScriptedAgent a) {
        return AgentGroupConfig.builder()
                .groupId(groupId)
                .groupName("group " + groupId)
                .description("test group")
                .mainAgent(AgentConfig.builder().id("main").factory(cfg -> main).build())
                .agents(List.of(AgentConfig.builder().id("main").factory(cfg -> main).build(),
                        AgentConfig.builder().id("a").factory(cfg -> a).build()))
                .groupSettings(com.openjiuwen.studio.dsl.multiagent.config.GroupSettings.defaults())
                .maxAgentCalls(10)
                .build();
    }

    private static AgentGroupConfig singleMemberConfig(String groupId, MemberAgent member) {
        return AgentGroupConfig.builder()
                .groupId(groupId).groupName("group").description("d")
                .mainAgent(AgentConfig.builder().id("main").factory(cfg -> member).build())
                .agents(List.of(AgentConfig.builder().id("main").factory(cfg -> member).build()))
                .maxAgentCalls(10)
                .build();
    }

    private static BaseError asBaseError(Throwable error) {
        if (error instanceof BaseError baseError) {
            return baseError;
        }
        throw new AssertionError("异常不是 BaseError: " + error);
    }

    private static StreamData asStreamData(Object frame) {
        if (frame instanceof StreamData streamData) {
            return streamData;
        }
        throw new AssertionError("帧不是 StreamData: " + frame);
    }

    private static OutputSchema asOutputSchema(Object frame) {
        if (frame instanceof OutputSchema outputSchema) {
            return outputSchema;
        }
        throw new AssertionError("帧不是 OutputSchema: " + frame);
    }

    private static InteractionOutput asInteractionOutput(Object payload) {
        if (payload instanceof InteractionOutput interactionOutput) {
            return interactionOutput;
        }
        throw new AssertionError("payload 不是 InteractionOutput: " + payload);
    }

    private static MemberAgent blockedChatter(CountDownLatch release, AtomicInteger residualFrames) {
        return new MemberAgent() {
            private boolean interruptSent;
            private boolean released;

            @Override
            public Iterator<Object> astream(Map<String, Object> message, AgentGroupSession session) {
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        return !released;
                    }

                    @Override
                    public Object next() {
                        if (!interruptSent) {
                            interruptSent = true;
                            return interruptChunk();
                        }
                        try {
                            // blocks until the cleanup cancel(true) interrupts the pump thread
                            release.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            released = true;
                            return null;
                        }
                        released = true;
                        residualFrames.incrementAndGet();
                        return output("after-interrupt");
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
    }

    @Test
    void astreamBeforeStartFailsWithNotInitialized() {
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(
                config("g1", new ScriptedAgent(), new ScriptedAgent()));
        assertThatThrownBy(() -> group.astream("q", null))
                .isInstanceOf(BaseError.class)
                .satisfies(e -> assertThat(asBaseError(e).getParams().get("reason_code"))
                        .isEqualTo(MultiAgentReasonCode.MULTI_AGENT_GROUP_NOT_INITIALIZED.name()));
        assertThatThrownBy(group::getState)
                .isInstanceOf(BaseError.class);
    }

    @Test
    void doubleStartFailsWithAlreadyStarted() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(finishChunk()));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g1", main, new ScriptedAgent()));
        group.start();
        assertThatThrownBy(group::start)
                .isInstanceOf(BaseError.class)
                .satisfies(e -> assertThat(asBaseError(e).getParams().get("reason_code"))
                        .isEqualTo(MultiAgentReasonCode.MULTI_AGENT_GROUP_ALREADY_STARTED.name()));
        group.stop();
    }

    @Test
    void astreamYieldsStreamDataFramesAndStopsGroupOnDrain() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(output("hi"), finishChunk()));
        ScriptedAgent a = new ScriptedAgent();
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g1", main, a));
        group.start();

        AgentGroupSession session = new AgentGroupSession("conv-1");
        List<Object> frames = drain(group.astream(Map.of("query", "q"), session));

        assertThat(frames).hasSize(2);
        assertThat(frames.get(0)).isInstanceOf(StreamData.class);
        assertThat(asStreamData(frames.get(0)).getData()).isEqualTo("hi");
        assertThat(asStreamData(frames.get(1)).getCode())
                .isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        // finally parity: the group stops once the stream is drained
        assertThat(group.isRunning()).isFalse();
        assertThat(group.isTaskEnd()).isTrue();
        assertThat(main.getReceivedSessions()).containsExactly(session);
    }

    @Test
    void interruptSavesStateStopsGroupAndYieldsInteractionFrame() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(output("partial"), interruptChunk()));
        ScriptedAgent a = new ScriptedAgent();
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g1", main, a));
        group.start();

        List<Object> frames = drain(group.astream("q", null));

        // the interrupt is projected as exactly one standard interaction frame after the last
        // data frame (FEAT-008 contract: downstream maps __interaction__ → INPUT_REQUIRED),
        // so the interrupt fact is no longer lost in a silent empty stream end
        assertThat(frames).hasSize(2);
        assertThat(asStreamData(frames.get(0)).getData()).isEqualTo("partial");
        assertThat(frames.get(1)).isInstanceOf(OutputSchema.class);
        OutputSchema interrupt = asOutputSchema(frames.get(1));
        assertThat(interrupt.getType()).isEqualTo(Constant.INTERACTION);
        assertThat(interrupt.getPayload()).isInstanceOf(InteractionOutput.class);
        // the client-visible prompt is carried in the interaction value (interrupt chunk reason)
        InteractionOutput interaction = asInteractionOutput(interrupt.getPayload());
        assertThat(interaction.getValue()).isEqualTo("wait user input");
        assertThat(interaction.getId()).isEqualTo("main");
        assertThat(group.isRunning()).isFalse();

        AgentGroupState saved = group.getState();
        assertThat(saved.getInterruptedAgents()).containsExactly("main");
        assertThat(saved.getCurrentAgentCallsCount()).isEqualTo(0);
    }

    @Test
    void normalCompletionYieldsNoInteractionFrame() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(output("done"), finishChunk()));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g1", main, new ScriptedAgent()));
        group.start();

        List<Object> frames = drain(group.astream("q", null));

        assertThat(frames).hasSize(2);
        assertThat(frames).noneMatch(frame -> frame instanceof OutputSchema schema
                && Constant.INTERACTION.equals(schema.getType()));
        assertThat(group.isTaskEnd()).isTrue();
    }

    @Test
    void interruptFrameAppearsExactlyOncePerRun() {
        // a member emitting several interrupt chunks: the first interrupt ends the run and is
        // projected exactly once (later interrupt chunks stay control-internal)
        ScriptedAgent main = new ScriptedAgent().then(List.of(
                output("partial"), interruptChunk(), interruptChunk()));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g1", main, new ScriptedAgent()));
        group.start();

        List<Object> frames = drain(group.astream("q", null));

        assertThat(frames).hasSize(2);
        assertThat(frames.stream().filter(frame -> frame instanceof OutputSchema schema
                && Constant.INTERACTION.equals(schema.getType()))).hasSize(1);
        assertThat(group.getState().getInterruptedAgents()).containsExactly("main");
    }

    @Test
    void savedStateResumesInterruptedAgentAcrossRestart() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(interruptChunk()));
        HierarchicalAgentGroup first = new HierarchicalAgentGroup(config("g1", main, new ScriptedAgent()));
        first.start();
        drain(first.astream("q", null));
        AgentGroupState saved = first.getState();
        assertThat(saved.getInterruptedAgents()).containsExactly("main");

        // cross-restart: fresh group + fresh agent instance, restored state
        ScriptedAgent resumedMain = new ScriptedAgent().then(List.of(finishChunk()));
        HierarchicalAgentGroup second = new HierarchicalAgentGroup(config("g1", resumedMain, new ScriptedAgent()));
        second.start(saved);
        List<Object> frames = drain(second.astream("reply", null));

        // LIFO resume dispatches the previously interrupted main agent, not a fresh main round
        assertThat(frames).hasSize(1);
        assertThat(asStreamData(frames.get(0)).getCode())
                .isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(resumedMain.getCalls()).isEqualTo(1);
        assertThat(second.isRunning()).isFalse();
    }

    @Test
    void errorPayloadIsForwardedDownstream() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(errorChunk("member exploded")));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g1", main, new ScriptedAgent()));
        group.start();

        List<Object> frames = drain(group.astream("q", null));
        assertThat(frames).hasSize(1);
        StreamData data = asStreamData(frames.get(0));
        assertThat(data.getCode()).isEqualTo(StreamCode.ERROR.getValue());
        assertThat((Map<Object, Object>) data.getData()).containsEntry("message", "member exploded");
        assertThat(group.isRunning()).isFalse();
    }

    /**
     * M-3 trigger double: emits one interrupt chunk and explodes with an
     * {@link UnsupportedOperationException} while its state is snapshotted (the write-back into
     * an immutable map is the "不可变 Map put" shape) — the exception is neither
     * {@code IAE}/{@code ISE}/{@code NPE}, so it escapes the narrow catches and reaches the
     * dispatch-iterator net.
     *
     * @return member whose state snapshot raises UOE
     */
    private static MemberAgent memberWithWriteRefusingState() {
        return new MemberAgent() {
            @Override
            public Iterator<Object> astream(Map<String, Object> message, AgentGroupSession session) {
                return List.<Object>of(interruptChunk()).iterator();
            }

            @Override
            public Object getState() {
                Map<String, Object> state = Map.of("cursor", 0);
                state.put("cursor", 1);
                return state;
            }

            @Override
            public void loadState(Object state) {
            }
        };
    }

    @Test
    void immutableAnswerPayloadSurfacesAsErrorFrameNotBareUoe() {
        // M-3: 宿主成员用 Map.of 构造 7000 帧载荷 → updateMessageContext 回写抛 UOE
        // (非 IAE/ISE/NPE)→ 不得穿透宿主流,须转标准 error 帧(103302)
        StreamData intermediate = new StreamData(StreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue(),
                "intermediate message",
                Map.of("answer", List.of(Map.of("agent_id", "main", "content", "hi"))), "");
        ScriptedAgent main = new ScriptedAgent().then(List.of(intermediate));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g1", main, new ScriptedAgent()));
        group.start();

        // 修复前 UOE 直接穿透 astream;修复后标准 error 帧
        List<Object> frames = drain(group.astream("q", null));

        assertThat(frames).hasSize(1);
        StreamData error = asStreamData(frames.get(0));
        assertThat(error.getCode()).isEqualTo(StreamCode.ERROR.getValue());
        Map<?, ?> payload = (Map<?, ?>) error.getData();
        assertThat(payload.get("code")).isEqualTo(
                MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR.reasonCode());
        // 控制循环内层 catch(oracle control_agent.py:170-172)先接住该帧:成员归因 +
        // "Agent execution failed: " 前缀;原始异常类名不进帧
        assertThat(String.valueOf(payload.get("message")))
                .startsWith("Agent execution failed: ")
                .doesNotContain("UnsupportedOperationException");
        assertThat(group.isRunning()).isFalse();
    }

    @Test
    void errorFrameUsesFixedTemplateNotRawException() {
        // M-8: 组级兜底帧用 103302 固定模板文案,原始异常文本只进日志不进帧。
        // 触发:成员状态快照回写不可变 Map 抛 UOE(非 IAE/ISE/NPE)→ 穿透
        // RunState.saveRunnerState 的窄 catch → 落到 DispatchIterator 兜底
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(
                singleMemberConfig("g1", memberWithWriteRefusingState()));
        group.start();

        Iterator<Object> frames = group.astream("q", null);
        assertThat(frames.hasNext()).isTrue();
        StreamData error = asStreamData(frames.next());
        assertThat(error.getCode()).isEqualTo(StreamCode.ERROR.getValue());
        assertThat(String.valueOf(((Map<?, ?>) error.getData()).get("message")))
                .isEqualTo("An error occurred during executing agent group, details: "
                        + "Error in AgentGroup execution");
        // 抛出面同样只带固定 reason(oracle format_exception_reason 不回原始异常正文,COM-08 §4.4)
        assertThatThrownBy(frames::next)
                .isInstanceOf(BaseError.class)
                .satisfies(e -> assertThat(asBaseError(e).getParams().get("reason_code"))
                        .isEqualTo(MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR.name()))
                .satisfies(e -> assertThat(asBaseError(e).getMessage())
                        .contains("An error occurred during executing agent group, details: "
                                + "Error in AgentGroup execution")
                        .doesNotContain("UnsupportedOperationException"));
        assertThat(group.isRunning()).isFalse();
    }

    @Test
    void handoffAcrossMembersThroughTheGroup() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(new StreamData(
                StreamCode.CONTROLLER_AGENT_HANDOFF_MESSAGE.getValue(), "success",
                Map.of("target_agent", Map.of("id", "a")), "")));
        ScriptedAgent a = new ScriptedAgent().then(List.of(finishChunk()));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g1", main, a));
        group.start();

        List<Object> frames = drain(group.astream("q", null));
        // the handoff frame stays control-internal; only the target agent's data is yielded
        assertThat(frames).hasSize(1);
        assertThat(asStreamData(frames.get(0)).getCode())
                .isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(a.getCalls()).isEqualTo(1);
        // the consumed handoff context never reaches the target agent (selectAgent `del` parity)
        assertThat(a.getReceived().get(0)).doesNotContainKey("handoff_context");
    }

    @Test
    void maxCallsOverrunYieldsErrorFrameThroughTheGroup() {
        ScriptedAgent main = new ScriptedAgent()
                .then(List.of(output("1")))
                .then(List.of(output("2")));
        AgentGroupConfig config = AgentGroupConfig.builder()
                .groupId("g1").groupName("group").description("d")
                .mainAgent(AgentConfig.builder().id("main").factory(cfg -> main).build())
                .agents(List.of(AgentConfig.builder().id("main").factory(cfg -> main).build()))
                .maxAgentCalls(1)
                .build();
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config);
        group.start();

        List<Object> frames = drain(group.astream("q", null));
        assertThat(frames).hasSize(3);
        StreamData last = asStreamData(frames.get(2));
        assertThat(last.getCode()).isEqualTo(StreamCode.ERROR.getValue());
        assertThat((Map<Object, Object>) last.getData()).containsEntry("code",
                MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR.reasonCode());
        assertThat(String.valueOf(((Map<?, ?>) last.getData()).get("message")))
                .contains("Reached maximum agent calls limit (1)");
    }

    @Test
    void maxCallsOverrunPayloadCarriesStableReason() {
        ScriptedAgent main = new ScriptedAgent()
                .then(List.of(output("1")))
                .then(List.of(output("2")));
        AgentGroupConfig config = AgentGroupConfig.builder()
                .groupId("g1").groupName("group").description("d")
                .mainAgent(AgentConfig.builder().id("main").factory(cfg -> main).build())
                .agents(List.of(AgentConfig.builder().id("main").factory(cfg -> main).build()))
                .maxAgentCalls(1)
                .build();
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config);
        group.start();

        List<Object> frames = drain(group.astream("q", null));
        assertThat(frames).hasSize(3);
        StreamData last = asStreamData(frames.get(2));
        assertThat(last.getCode()).isEqualTo(StreamCode.ERROR.getValue());
        assertThat((Map<Object, Object>) last.getData()).containsEntry("reason", "MAX_AGENT_CALLS_EXCEEDED");
    }

    @Test
    void adapterExposesAgentLikeInvokeAndStream() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(output("hi"), finishChunk()));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g1", main, new ScriptedAgent()));
        group.start();

        MultiAgentGroupHandlerAdapter adapter = new MultiAgentGroupHandlerAdapter(group);
        List<Object> frames = drain(adapter.stream("q", null));
        assertThat(frames).hasSize(2);

        ScriptedAgent invokeMain = new ScriptedAgent().then(List.of(output("hi"), finishChunk()));
        HierarchicalAgentGroup invokeGroup =
                new HierarchicalAgentGroup(config("g2", invokeMain, new ScriptedAgent()));
        invokeGroup.start();
        MultiAgentGroupHandlerAdapter invokeAdapter = new MultiAgentGroupHandlerAdapter(invokeGroup);
        Object last = invokeAdapter.invoke("q", null);
        assertThat(last).isInstanceOf(StreamData.class);
        assertThat(asStreamData(last).getCode())
                .isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(invokeGroup.isRunning()).isFalse();
    }

    @Test
    void baseGroupStreamAndInvokeSurfaces() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(finishChunk()));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g1", main, new ScriptedAgent()));
        group.start();

        List<Object> frames = group.stream("q", null).toList();
        assertThat(frames).hasSize(1);

        ScriptedAgent invokeMain = new ScriptedAgent().then(List.of(output("final"), finishChunk()));
        HierarchicalAgentGroup invokeGroup =
                new HierarchicalAgentGroup(config("g3", invokeMain, new ScriptedAgent()));
        invokeGroup.start();
        // group.invoke drains and returns the last data frame
        Object last = invokeGroup.invoke("q", null).toCompletableFuture().join();
        assertThat(last).isInstanceOf(StreamData.class);
        assertThat(asStreamData(last).getCode())
                .isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(invokeGroup.isRunning()).isFalse();
    }

    @Test
    void registrationFailureMapsToDistinguishableReason() {
        AgentGroupConfig config = AgentGroupConfig.builder()
                .groupId("g1").groupName("group").description("d")
                .mainAgent(AgentConfig.builder().id("main")
                        .factory(cfg -> {
                            throw new IllegalStateException("bad factory");
                        }).build())
                .agents(List.of())
                .maxAgentCalls(10)
                .build();
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config);
        // lazy construction fails only on dispatch, not at registration — verify start succeeds
        group.start();
        assertThat(group.isRunning()).isTrue();
        List<Object> frames = drain(group.astream("q", null));
        assertThat(frames).hasSize(1);
        StreamData errorFrame = asStreamData(frames.get(0));
        assertThat(String.valueOf(((Map<?, ?>) errorFrame.getData()).get("message")))
                .contains("Failed to load member main")
                .contains("bad factory");
    }

    @Test
    void interruptStopsTheInFlightDispatchPromptly() {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger residualFrames = new AtomicInteger();
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(
                singleMemberConfig("g1", blockedChatter(release, residualFrames)));
        group.start();

        List<Object> frames = drain(group.astream("q", null));

        // one interrupt interaction frame is yielded; the in-flight dispatch is abandoned
        // (handler stopped, send task cancelled → pump interrupted) instead of leaking
        assertThat(frames).hasSize(1);
        assertThat(frames.get(0)).isInstanceOf(OutputSchema.class);
        assertThat(asOutputSchema(frames.get(0)).getType()).isEqualTo(Constant.INTERACTION);
        assertThat(group.isRunning()).isFalse();
        assertThat(group.getState().getInterruptedAgents()).containsExactly("main");
        assertThat(residualFrames.get()).isZero();
    }

    @Test
    void callBudgetIsPersistedAndRestoredOnRestart() {
        ScriptedAgent spender = new ScriptedAgent()
                .then(List.of(output("1")))
                .then(List.of(output("2")))
                .then(List.of(interruptChunk()));
        HierarchicalAgentGroup spenderGroup = new HierarchicalAgentGroup(config("g2", spender, new ScriptedAgent()));
        spenderGroup.start();
        drain(spenderGroup.astream("q", null));
        // in-memory the control agent carries the rolled-back count (2)
        assertThat(spenderGroup.getControlAgent().getCurrentAgentCallsCount()).isEqualTo(2);

        AgentGroupState saved = spenderGroup.getState();
        assertThat(saved.getCurrentAgentCallsCount()).isEqualTo(2);
        assertThat(saved.toDict()).containsEntry("current_agent_calls_count", 2);

        ScriptedAgent resumed = new ScriptedAgent().then(List.of(finishChunk()));
        HierarchicalAgentGroup second = new HierarchicalAgentGroup(config("g2", resumed, new ScriptedAgent()));
        second.start(saved);
        assertThat(second.getControlAgent().getCurrentAgentCallsCount()).isEqualTo(2);
        List<Object> frames = drain(second.astream("reply", null));
        assertThat(frames).hasSize(1);
        assertThat(asStreamData(frames.get(0)).getCode())
                .isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
    }

    @Test
    void abandonedIterationStopsTheGroupOnClose() throws Exception {
        ScriptedAgent main = new ScriptedAgent().then(List.of(output("1"), output("2"), output("3")));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g1", main, new ScriptedAgent()));
        group.start();

        Iterator<Object> frames = group.astream("q", null);
        assertThat(frames.hasNext()).isTrue();
        assertThat(frames.next()).isInstanceOf(StreamData.class);
        // abandon mid-stream: the iterator exposes a close hook that stops the group, so an
        // abandoned run cannot leak the run-space thread or keep the dispatch alive
        assertThat(frames).isInstanceOf(AutoCloseable.class);
        if (frames instanceof AutoCloseable closeable) {
            closeable.close();
        }

        assertThat(group.isRunning()).isFalse();
    }

    @Test
    void groupStateRoundTripsThroughMaps() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(interruptChunk()));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g1", main, new ScriptedAgent()));
        group.start();
        drain(group.astream("q", null));
        AgentGroupState saved = group.getState();

        Map<String, Object> serialized = saved.toDict();
        AgentGroupState restored = AgentGroupState.fromDict(serialized);
        assertThat(restored.getInterruptedAgents()).containsExactly("main");
        assertThat(restored.getCurrentAgentCallsCount()).isEqualTo(0);
        assertThat(restored.getRunState()).isNotNull();
    }
}
