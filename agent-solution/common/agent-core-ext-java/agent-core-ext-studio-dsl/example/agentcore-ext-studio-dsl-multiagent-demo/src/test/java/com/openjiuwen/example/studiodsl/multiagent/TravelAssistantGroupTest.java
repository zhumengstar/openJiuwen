/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.multiagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;
import com.openjiuwen.studio.dsl.controller.common.ControllerStreamCode;
import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;
import com.openjiuwen.studio.dsl.multiagent.bridge.MultiAgentGroupHandlerAdapter;
import com.openjiuwen.studio.dsl.multiagent.bridge.ResumingGroupHandlerAdapter;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Group-level tests of the travel-assistant wiring — no Spring context, mirroring the
 * multiagent slice's {@code HierarchicalAgentGroupTest} patterns. Every test forces the
 * scripted classifier and degraded chains ({@code TravelAssistantGroupFactory.newGroup(..., false, null)})
 * so the suite is deterministic regardless of whether {@code LLM_API_KEY} is set.
 *
 * @since 0.1.1
 */
class TravelAssistantGroupTest {
    @BeforeEach
    void installDemoRedis() {
        // common FEAT-003：Questioner trace / 会话变量统一经 StudioDslRedisAccess，测试须装内存 Fake
        StudioDslRedisAccess.install(new MemoryRedisClient());
    }

    @AfterEach
    void uninstallDemoRedis() {
        StudioDslRedisAccess.uninstall();
    }

    private static HierarchicalAgentGroup newGroup() {
        // null session：组测试驱动 group.astream(..., null)，图执行器走独立 workflow session 路径
        return TravelAssistantGroupFactory.newGroup(LlmSupport.scriptedClassifier(), false, null);
    }

    private static List<Object> drain(Iterator<Object> frames) {
        List<Object> drained = new ArrayList<>();
        while (frames.hasNext()) {
            drained.add(frames.next());
        }
        return drained;
    }

    private static StreamData frame(Object chunk) {
        if (chunk instanceof StreamData data) {
            return data;
        }
        throw new ClassCastException("not a StreamData frame: " + chunk);
    }

    private static Map<String, Object> runtimeContext(String conversationId) {
        // 可变 Map：控制代理 prepareAgentInputs 会向 agent_workflow_context 写入字段
        Map<String, Object> awc = new java.util.LinkedHashMap<>();
        Map<String, Object> rc = new java.util.LinkedHashMap<>();
        rc.put("conversation_id", conversationId);
        rc.put("agent_workflow_context", awc);
        Map<String, Object> kwargs = new java.util.LinkedHashMap<>();
        kwargs.put("runtime_context", rc);
        return kwargs;
    }

    @Test
    void handoffFromControllerMemberTransfersToFlightQuery() {
        HierarchicalAgentGroup group = newGroup();
        group.start();

        // 分类5 → flight-query: 9000 START, child degraded answer (1000), FINISH (10000)
        List<Object> frames = drain(group.astream(
                Map.of("query", "帮我查一下北京到上海的机票"), null));

        assertThat(frames).hasSize(3);
        assertThat(frame(frames.get(0)).getCode()).isEqualTo(9000);
        assertThat(frame(frames.get(1)).getCode()).isEqualTo(1000);
        assertThat(String.valueOf(frame(frames.get(1)).getData())).contains("机票查询");
        assertThat(frame(frames.get(2)).getCode())
                .isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(group.isTaskEnd()).isTrue();
        assertThat(group.isRunning()).isFalse();
    }

    @Test
    void handoffToTripChangeRoutesTheSecondChild() {
        HierarchicalAgentGroup group = newGroup();
        group.start();

        // 分类6 → trip-change child agent
        List<Object> frames = drain(group.astream(
                Map.of("query", "帮我改签这张机票"), null));

        assertThat(frames).hasSize(3);
        assertThat(frame(frames.get(1)).getCode()).isEqualTo(1000);
        assertThat(String.valueOf(frame(frames.get(1)).getData())).contains("退改签");
        assertThat(frame(frames.get(2)).getCode())
                .isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(group.isTaskEnd()).isTrue();
    }

    @Test
    void hotelBookingQuestionerInterruptAndLifoResumeCompletes() {
        // 第一轮：分类4 → wf-hotel-booking → questioner 挂起 → 中断（15000 由组消化，不透传）
        HierarchicalAgentGroup first = newGroup();
        first.start();
        List<Object> frames = drain(first.astream(
                Map.of("query", "帮我订一间北京的酒店"), null));

        assertThat(frames).anyMatch(f -> frame(f).getCode() == 9000);
        assertThat(frames).anyMatch(f -> frame(f).getCode()
                == ControllerStreamCode.CONTROLLER_INTERMEDIATE_MESSAGE.getValue());
        assertThat(first.isRunning()).isFalse();

        AgentGroupState saved = first.getState();
        assertThat(saved.getInterruptedAgents()).containsExactly(TravelAgentIds.MAIN_ID);

        // 持久化形态往返（oracle parity）
        Map<String, Object> serialized = saved.toDict();
        AgentGroupState restored = AgentGroupState.fromDict(serialized);
        assertThat(restored.getInterruptedAgents()).containsExactly(TravelAgentIds.MAIN_ID);

        // 第二轮：恢复被中断的成员，用户回复注入 USER_RESPONSE → 工作流完成
        HierarchicalAgentGroup resumed = newGroup();
        resumed.start(restored);
        List<Object> resumedFrames = drain(resumed.astream(
                Map.of("query", "下周三入住，住两晚", "runtime_context", Map.of(
                        "conversation_id", "conv-1", "agent_workflow_context", Map.of())), null));

        assertThat(resumedFrames).anyMatch(f -> frame(f).getCode() == 9000);
        assertThat(resumedFrames).anyMatch(f -> frame(f).getCode()
                == ControllerStreamCode.WORKFLOW_RESUME_MESSAGE.getValue());
        assertThat(resumedFrames).anyMatch(f -> frame(f).getCode()
                == StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(resumed.isTaskEnd()).isTrue();
    }

    @Test
    void childHandoffBackToFatherReRoutesAndBouncesUntilLimit() {
        // flight-query 黑名单命中「退订」→ 14000 退回 travel-main → 脚本化分类器对同一 query
        // 复路由 flight-query → 弹回循环 → 控制循环超限（LOOP_TOP 直接发 error 帧，防环
        // force_default_workflow 注入点在计数超限检查之后，cycle 检测不可达——L2 §3.6 注释）
        HierarchicalAgentGroup group = newGroup();
        group.start();

        List<Object> frames = drain(group.astream(
                Map.of("query", "帮我查一下北京到上海的机票，退订的话怎么办"),
                null, runtimeContext("conv-bounce")));

        // 至少发生两轮 main 迭代（9000 START 多次），最终以 max-agent-calls error 帧收敛
        long startFrames = frames.stream().filter(f -> frame(f).getCode() == 9000).count();
        assertThat(startFrames).isGreaterThanOrEqualTo(2);
        StreamData last = frame(frames.get(frames.size() - 1));
        assertThat(last.getCode()).isEqualTo(StreamCode.ERROR.getValue());
        assertThat(String.valueOf(last.getData())).contains("maximum agent calls");
        assertThat(group.isRunning()).isFalse();
    }

    @Test
    void adapterInvokeDrainsToLastFrame() {
        HierarchicalAgentGroup group = newGroup();
        group.start();
        MultiAgentGroupHandlerAdapter adapter = new MultiAgentGroupHandlerAdapter(group);

        Object last = adapter.invoke("帮我查一下北京到上海的机票", null);

        assertThat(last).isInstanceOf(StreamData.class);
        assertThat(frame(last).getCode()).isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(group.isRunning()).isFalse();
        assertThat(group.isTaskEnd()).isTrue();
    }

    @Test
    void adapterStreamAllowsNullSession() {
        HierarchicalAgentGroup group = newGroup();
        group.start();
        MultiAgentGroupHandlerAdapter adapter = new MultiAgentGroupHandlerAdapter(group);

        List<Object> frames = drain(adapter.stream("帮我查一下北京到上海的机票", null));

        assertThat(frames).hasSize(3);
        assertThat(frame(frames.get(2)).getCode())
                .isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
    }

    @Test
    void resumingAdapterRestartsTheGroupAndResumesPausedState() {
        InMemoryGroupStateStore store = new InMemoryGroupStateStore();
        ResumingGroupHandlerAdapter adapter =
                new ResumingGroupHandlerAdapter(
                        session -> TravelAssistantGroupFactory.newGroup(
                                LlmSupport.scriptedClassifier(), false, session),
                        store);
        AgentSessionApi session = new com.openjiuwen.core.session.AgentSession("conv-resume", null, null);

        // 请求1：酒店预订工作流被 questioner 挂起 → 适配器把组状态存入 store
        List<Object> first = drain(adapter.stream(Map.of("query", "帮我订一间北京的酒店"), session));
        assertThat(first).isNotEmpty();
        AgentGroupState paused = store.take("conv-resume");
        assertThat(paused).isNotNull();
        assertThat(paused.getInterruptedAgents()).containsExactly(TravelAgentIds.MAIN_ID);
        // 放回，让请求2 从该状态恢复
        store.save("conv-resume", paused);

        // 请求2：同 conversationId — 适配器重建组并从保存状态恢复，工作流完成预订确认
        List<Object> second = drain(adapter.stream(Map.of("query", "下周三入住，住两晚"), session));
        assertThat(second).isNotEmpty();
        assertThat(frame(second.get(second.size() - 1)).getCode())
                .isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
    }
}
