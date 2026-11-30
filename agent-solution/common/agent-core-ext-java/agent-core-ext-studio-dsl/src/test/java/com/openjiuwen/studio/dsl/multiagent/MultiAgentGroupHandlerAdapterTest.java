/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.common.constants.Constant;
import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.studio.dsl.multiagent.bridge.MultiAgentGroupHandlerAdapter;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.config.GroupSettings;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.multiagent.support.ScriptedAgent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * FEAT-002 bridge surface regression (L2 §4.10): the serve runtime (RunnerImpl) reflects for
 * {@code invoke}/{@code stream} against {@link AgentSessionApi} — the superclass of the
 * group-internal {@link AgentGroupSession} — so the adapter must declare that signature or
 * every wrapped-group request fails with an argument type mismatch.
 *
 * @since 0.1.1
 */
class MultiAgentGroupHandlerAdapterTest {
    private static StreamData finishChunk() {
        return new StreamData(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue(), "finish", Map.of(), "");
    }

    private static StreamData interruptChunk() {
        return new StreamData(StreamCode.CONTROLLER_AGENT_INTERRUPT_MESSAGE.getValue(), "success",
                Map.of("reason", "wait user input"), "");
    }

    private static AgentGroupConfig config(String groupId, ScriptedAgent main) {
        return AgentGroupConfig.builder()
                .groupId(groupId)
                .groupName("group " + groupId)
                .description("test group")
                .mainAgent(AgentConfig.builder().id("main").factory(cfg -> main).build())
                .agents(List.of(AgentConfig.builder().id("main").factory(cfg -> main).build()))
                .groupSettings(GroupSettings.defaults())
                .maxAgentCalls(10)
                .build();
    }

    private static List<Object> drain(Iterator<Object> frames) {
        List<Object> drained = new ArrayList<>();
        while (frames.hasNext()) {
            drained.add(frames.next());
        }
        return drained;
    }

    private static OutputSchema asOutputSchema(Object frame) {
        if (frame instanceof OutputSchema outputSchema) {
            return outputSchema;
        }
        throw new AssertionError("帧不是 OutputSchema: " + frame);
    }

    @Test
    void invokeIsReflectableWithTheRuntimeAgentSessionApiType() throws Exception {
        ScriptedAgent main = new ScriptedAgent().then(List.of(finishChunk()));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g1", main));
        group.start();
        MultiAgentGroupHandlerAdapter adapter = new MultiAgentGroupHandlerAdapter(group);

        // exactly what RunnerImpl.findCompatibleMethod does: find invoke(Object, AgentSessionApi)
        java.lang.reflect.Method invoke = MultiAgentGroupHandlerAdapter.class.getMethod("invoke",
                Object.class, AgentSessionApi.class);
        AgentSessionApi runtimeSession = new com.openjiuwen.core.session.AgentSession("conv-runtime-7", null, null);

        Object last = invoke.invoke(adapter, "q", runtimeSession);

        assertThat(last).isInstanceOf(StreamData.class);
        // the runtime session is adapted to a group session; the member sees the same
        // conversation id and the group stops once drained
        assertThat(main.getReceivedSessions()).hasSize(1);
        AgentGroupSession adapted = main.getReceivedSessions().get(0);
        assertThat(adapted).isNotNull();
        assertThat(adapted.getSessionId()).isEqualTo("conv-runtime-7");
        assertThat(group.isRunning()).isFalse();
    }

    @Test
    void streamIsReflectableWithTheRuntimeAgentSessionApiType() throws Exception {
        ScriptedAgent main = new ScriptedAgent().then(List.of(finishChunk()));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g2", main));
        group.start();
        MultiAgentGroupHandlerAdapter adapter = new MultiAgentGroupHandlerAdapter(group);

        java.lang.reflect.Method stream = MultiAgentGroupHandlerAdapter.class.getMethod("stream",
                Object.class, AgentSessionApi.class);
        AgentSessionApi runtimeSession = new com.openjiuwen.core.session.AgentSession("conv-runtime-8", null, null);

        @SuppressWarnings("unchecked")
        Iterator<Object> frames = (Iterator<Object>) stream.invoke(adapter, "q", runtimeSession);

        assertThat(drain(frames)).hasSize(1);
        assertThat(group.isRunning()).isFalse();
    }

    @Test
    void groupSessionsPassThroughUnchangedToMembers() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(finishChunk()));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g3", main));
        group.start();
        MultiAgentGroupHandlerAdapter adapter = new MultiAgentGroupHandlerAdapter(group);

        AgentGroupSession groupSession = new AgentGroupSession("conv-group-3");
        drain(adapter.stream("q", groupSession));

        // an already-group session is never re-adapted: the member sees the identical instance
        assertThat(main.getReceivedSessions()).containsExactly(groupSession);
    }

    @Test
    void nullSessionStaysNull() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(finishChunk()));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g4", main));
        group.start();
        MultiAgentGroupHandlerAdapter adapter = new MultiAgentGroupHandlerAdapter(group);

        AgentSessionApi nullSession = null;
        drain(adapter.stream("q", nullSession));

        AgentGroupSession nullGroupSession = null;
        assertThat(main.getReceivedSessions()).containsExactly(nullGroupSession);
    }

    @Test
    void interruptFrameSurvivesTheBridgeBoundary() {
        ScriptedAgent main = new ScriptedAgent().then(List.of(interruptChunk()));
        HierarchicalAgentGroup group = new HierarchicalAgentGroup(config("g5", main));
        group.start();
        MultiAgentGroupHandlerAdapter adapter = new MultiAgentGroupHandlerAdapter(group);

        List<Object> frames = drain(adapter.stream("q", null));

        // the standard interaction frame projected by the group is visible downstream of the
        // FEAT-002 bridge — the runtime handler maps __interaction__ to TYPE_INTERRUPT → INPUT_REQUIRED
        assertThat(frames).hasSize(1);
        assertThat(frames.get(0)).isInstanceOf(OutputSchema.class);
        assertThat(asOutputSchema(frames.get(0)).getType()).isEqualTo(Constant.INTERACTION);
        assertThat(group.isRunning()).isFalse();
    }
}
