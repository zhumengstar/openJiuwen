/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * 终态答案帧判据的帧形态直锁（判据 JSON 化后此前零非 LLM 覆盖——判据错了只会在
 * 真 LLM E2E 里以挂起/误判形态暴露）。样本形态来自字节码核实与实跑取证：
 * data:data: 双前缀、payload 信封、error 形态、结构化 output。
 */
class SseTerminalAnswerTest {
    /**
     * 线上真实形态：双前缀＋紧凑 JSON＋payload 信封。
     */
    @Test
    void matchesWireFormDoublePrefixPayloadEnvelope() {
        assertThat(SseTerminalAnswer.isTerminalAnswerLine(
                "data:data: {\"type\":\"answer\",\"index\":0,"
                        + "\"payload\":{\"output\":\"4\",\"result_type\":\"answer\"}}"))
                .isTrue();
    }

    /**
     * 序列化带空格（依赖空格形态是判据 JSON 化要消除的面）。
     */
    @Test
    void matchesSpacedSerialization() {
        assertThat(SseTerminalAnswer.isTerminalAnswerLine(
                "data: {\"type\": \"answer\", \"payload\": {\"output\": \"42\", \"result_type\": \"answer\"}}"))
                .isTrue();
    }

    /**
     * payload 缺席时顶层回退（兼容非信封形态）。
     */
    @Test
    void fallsBackToTopLevelFields() {
        assertThat(SseTerminalAnswer.isTerminalAnswerLine(
                "data:data: {\"type\":\"answer\",\"result_type\":\"answer\",\"output\":\"ok\"}"))
                .isTrue();
    }

    /**
     * error 形态的 answer 帧（鉴权失败/采样 400）不算终态完成。
     */
    @Test
    void rejectsErrorResultType() {
        assertThat(SseTerminalAnswer.isTerminalAnswerLine(
                "data:data: {\"type\":\"answer\",\"payload\":{\"output\":\"bad key\",\"result_type\":\"error\"}}"))
                .isFalse();
    }

    /**
     * 空输出（推理烧穿致 content 空）不算真实完成。
     */
    @Test
    void rejectsEmptyOutput() {
        assertThat(SseTerminalAnswer.isTerminalAnswerLine(
                "data:data: {\"type\":\"answer\",\"payload\":{\"output\":\"\",\"result_type\":\"answer\"}}"))
                .isFalse();
    }

    /**
     * 结构化 output（非文本）不算真实完成（本面简单问答形态）。
     */
    @Test
    void rejectsStructuredOutput() {
        assertThat(SseTerminalAnswer.isTerminalAnswerLine(
                "data:data: {\"type\":\"answer\",\"payload\":{\"output\":{\"rows\":1},\"result_type\":\"answer\"}}"))
                .isFalse();
    }

    /**
     * type 合取项直锁：中间帧即便携带 result_type=answer 与非空 output，type 不是 answer 也不算。
     */
    @Test
    void rejectsNonAnswerTypeEvenWithAnswerResultType() {
        assertThat(SseTerminalAnswer.isTerminalAnswerLine(
                "data:data: {\"type\":\"llm_output\",\"payload\":{\"output\":\"x\",\"result_type\":\"answer\"}}"))
                .isFalse();
    }

    /**
     * 非 JSON 行（注释/心跳/事件头/坏 JSON）与 llm_output 中间帧不算。
     */
    @Test
    void rejectsNonAnswerAndNonJsonLines() {
        assertThat(SseTerminalAnswer.isTerminalAnswerLine("event: done")).isFalse();
        assertThat(SseTerminalAnswer.isTerminalAnswerLine(": keepalive")).isFalse();
        assertThat(SseTerminalAnswer.isTerminalAnswerLine("data: {not json")).isFalse();
        assertThat(SseTerminalAnswer.isTerminalAnswerLine(
                "data:data: {\"type\":\"llm_output\",\"payload\":{\"output\":\"思考中\"}}")).isFalse();
        assertThat(SseTerminalAnswer.hasTerminalAnswer(
                List.of("event: message", "data:data: {\"type\":\"answer\",\"payload\":{"
                        + "\"output\":\"4\",\"result_type\":\"answer\"}}"))).isTrue();
        assertThat(SseTerminalAnswer.hasTerminalAnswer(List.of("event: done"))).isFalse();
    }
}
