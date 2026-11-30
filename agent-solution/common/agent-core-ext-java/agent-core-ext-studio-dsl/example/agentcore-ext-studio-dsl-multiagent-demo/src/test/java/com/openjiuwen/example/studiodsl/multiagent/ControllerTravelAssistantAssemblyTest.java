/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.multiagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.common.constants.Constant;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;
import com.openjiuwen.studio.dsl.multiagent.HierarchicalAgentGroup;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Assembly tests of the travel-assistant controller wiring — a stubbed intent classifier
 * (fixed {@code 分类N} JSON) drives the {@code ControllerPlanner} decision chain, asserting the
 * category → workflow / child-agent routing table without any LLM or network.
 *
 * <p>Category table under test: 分类1 → default workflow, 分类4 → wf-hotel-booking workflow,
 * 分类5 → flight-query child agent, 分类6 → trip-change child agent.</p>
 *
 * @since 0.1.1
 */
class ControllerTravelAssistantAssemblyTest {
    @BeforeEach
    void installDemoRedis() {
        // common FEAT-003：Questioner trace / 会话变量统一经 StudioDslRedisAccess，测试须装内存 Fake
        StudioDslRedisAccess.install(new MemoryRedisClient());
    }

    @AfterEach
    void uninstallDemoRedis() {
        StudioDslRedisAccess.uninstall();
    }

    private static IntentDetectionLlmDetector.ModelInvoker classifier(String cls) {
        return messages -> "{\"class\": \"" + cls + "\", \"reason\": \"stub\"}";
    }

    private static HierarchicalAgentGroup groupWith(String cls) {
        // null session：装配测试直接驱动 group.astream(..., null)，图执行器走独立 workflow session
        return TravelAssistantGroupFactory.newGroup(classifier(cls), false, null);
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

    private static OutputSchema asOutputSchema(Object chunk) {
        if (chunk instanceof OutputSchema outputSchema) {
            return outputSchema;
        }
        throw new ClassCastException("not an OutputSchema frame: " + chunk);
    }

    @Test
    void classificationFiveHandsOffToFlightQueryChild() {
        HierarchicalAgentGroup group = groupWith("分类5");
        group.start();

        List<Object> frames = drain(group.astream(Map.of("query", "任意输入"), null));

        // 9000 START + child 1000 answer + 10000 FINISH
        assertThat(frames).hasSize(3);
        assertThat(frame(frames.get(1)).getCode()).isEqualTo(1000);
        assertThat(String.valueOf(frame(frames.get(1)).getData())).contains("机票查询");
        assertThat(frame(frames.get(2)).getCode())
                .isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(group.isTaskEnd()).isTrue();
    }

    @Test
    void classificationSixHandsOffToTripChangeChild() {
        HierarchicalAgentGroup group = groupWith("分类6");
        group.start();

        List<Object> frames = drain(group.astream(Map.of("query", "任意输入"), null));

        assertThat(frames).hasSize(3);
        assertThat(String.valueOf(frame(frames.get(1)).getData())).contains("退改签");
        assertThat(group.isTaskEnd()).isTrue();
    }

    @Test
    void classificationFourRunsHotelWorkflowAndInterruptsOnQuestioner() {
        HierarchicalAgentGroup group = groupWith("分类4");
        group.start();

        // wf-hotel-booking 的 questioner 无 USER_RESPONSE → 挂起 → controller interrupt：
        // 组保存状态并结束流（9000 START + 7000 intermediate 透传；15000 投影为
        // __interaction__ 标准交互帧结束，不再是静默空结束）
        List<Object> frames = drain(group.astream(Map.of("query", "任意输入"), null));

        assertThat(frames).anyMatch(f -> frame(f).getCode() == 9000);
        assertThat(frames.get(frames.size() - 1)).isInstanceOf(OutputSchema.class);
        assertThat(asOutputSchema(frames.get(frames.size() - 1)).getType())
                .isEqualTo(Constant.INTERACTION);
        assertThat(frames.stream().noneMatch(f -> f instanceof StreamData data
                && data.getCode() == StreamCode.CONTROLLER_FINISH_MESSAGE.getValue())).isTrue();
        assertThat(group.isRunning()).isFalse();
        assertThat(group.getState().getInterruptedAgents()).containsExactly(TravelAgentIds.MAIN_ID);
    }

    @Test
    void classificationOneRunsDefaultWorkflowAndFinishes() {
        HierarchicalAgentGroup group = groupWith("分类1");
        group.start();

        List<Object> frames = drain(group.astream(Map.of("query", "任意输入"), null));

        // 意图不明 → default workflow → FINISH（不转交子 Agent：无 child 1000 帧）
        assertThat(frames).anyMatch(f -> frame(f).getCode() == 9000);
        assertThat(frames.stream().noneMatch(f -> frame(f).getCode() == 1000)).isTrue();
        assertThat(frame(frames.get(frames.size() - 1)).getCode())
                .isEqualTo(StreamCode.CONTROLLER_FINISH_MESSAGE.getValue());
        assertThat(group.isTaskEnd()).isTrue();
    }
}
