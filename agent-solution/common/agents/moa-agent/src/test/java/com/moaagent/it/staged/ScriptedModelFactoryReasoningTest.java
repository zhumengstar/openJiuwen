/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.it.staged;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;

import org.junit.jupiter.api.Test;

/**
 * reasoning 工厂钉测：ThinkingEventRail 依赖 reasoningContent 与 finishReason=stop 到位。
 *
 * @since 0.1.0
 */
class ScriptedModelFactoryReasoningTest {
    @Test
    void reasoningToolCallCarriesReasoningAndToolCall() {
        AssistantMessage msg = ScriptedModelFactory.reasoningToolCall("思考中", "id-1", "stage_plan", "{}");

        assertThat(msg.getReasoningContent()).isEqualTo("思考中");
        assertThat(msg.getToolCalls()).hasSize(1);
        assertThat(msg.getToolCalls().get(0).getName()).isEqualTo("stage_plan");
    }

    @Test
    void reasoningFinalAnswerCarriesStopAndContent() {
        AssistantMessage msg = ScriptedModelFactory.reasoningFinalAnswer("想完了", "答复文本");

        assertThat(msg.getFinishReason()).isEqualTo("stop");
        assertThat(msg.getToolCalls()).isNullOrEmpty();
        assertThat(msg.getContentAsString()).isEqualTo("答复文本");
        assertThat(msg.getReasoningContent()).isEqualTo("想完了");
    }
}
