/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static com.openjiuwen.da.compat.DaChunkFixtures.chunk;
import static com.openjiuwen.da.compat.DaChunkFixtures.dataOf;
import static com.openjiuwen.da.compat.DaChunkFixtures.deepAgentResult;
import static com.openjiuwen.da.compat.DaChunkFixtures.interrupt;
import static com.openjiuwen.da.compat.DaChunkFixtures.nativeCall;
import static com.openjiuwen.da.compat.DaChunkFixtures.nativeResult;
import static com.openjiuwen.da.compat.DaChunkFixtures.permissionAsk;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DaEventTranslator 在 core 0.1.17 流形态下的行为：原生工具生命周期 chunk 的去重配对，
 * 中断轮次顶层 deep_agent_result 的暂存与中断优先，ask_user 单问题拍平，SSE 事件里不出现会话 / 租户保留键。
 *
 * @since 0.1.3
 */
class DaEventTranslatorCore017Test {
    private static final String TASK_ID = "task-17";

    private final DaEventTranslator translator = new DaEventTranslator(TASK_ID, "general");

    @Test
    void nativeToolChunks_argumentsParsedAndResultPairedById() {
        List<DaEvent> call = translator.onChunk(chunk("tool_call", nativeCall("call_1", "read_file",
                "{\"path\":\"docs/a.txt\"}")));
        List<DaEvent> result = translator.onChunk(chunk("tool_result", nativeResult("call_1", "read_file",
                "success", "file body")));

        assertThat(call).extracting(DaEvent::event).containsExactly("tool_call");
        Map<String, Object> callData = dataOf(call.get(0));
        assertThat(callData.get("input")).isEqualTo(Map.of("path", "docs/a.txt"));
        assertThat(result).extracting(DaEvent::event).containsExactly("tool_result");
        Map<String, Object> resultData = dataOf(result.get(0));
        assertThat(resultData.get("id")).isEqualTo(callData.get("id"));
        assertThat(resultData.get("output")).isEqualTo("file body");
    }

    @Test
    void duplicateSourcesForSameCall_emitOneCallAndOneResult() {
        Map<String, Object> call = nativeCall("call_2", "bash", "{\"command\":\"echo hi\"}");
        Map<String, Object> result = nativeResult("call_2", "bash", "success", "hi");

        List<DaEvent> first = translator.onChunk(chunk("tool_call", call));
        List<DaEvent> repeatedCall = translator.onChunk(chunk("tool_call", call));
        List<DaEvent> firstResult = translator.onChunk(chunk("tool_result", result));
        List<DaEvent> repeatedResult = translator.onChunk(chunk("tool_result", result));

        assertThat(first).hasSize(1);
        assertThat(repeatedCall).as("同一 tool_call_id 的重复来源不再发事件").isEmpty();
        assertThat(firstResult).hasSize(1);
        assertThat(repeatedResult).as("已回填的调用不重复发结果").isEmpty();
    }

    @Test
    void nativeErrorResult_outputCarriesErrorText() {
        translator.onChunk(chunk("tool_call", nativeCall("call_3", "bash", "{}")));
        Map<String, Object> failed = new LinkedHashMap<>();
        failed.put("tool_call_id", "call_3");
        failed.put("tool_name", "bash");
        failed.put("status", "error");
        failed.put("error", "command not allowed by allowlist");

        List<DaEvent> events = translator.onChunk(chunk("tool_result", failed));

        assertThat(dataOf(events.get(0)).get("output")).isEqualTo("command not allowed by allowlist");
    }

    @Test
    void toolOutputChunkType_aggregatedCallBackfilledOnComplete() {
        // core 原生结果块类型由 tool_result 改名 tool_output 后,配对回填不得断链
        // (回归:聚合 toolCalls 卡 running 且无 output,SSE 无 tool_result 事件)
        List<DaEvent> call = translator.onChunk(chunk("tool_call", nativeCall("call_t1", "workflow_run", "{}")));
        List<DaEvent> resultEvents = translator.onChunk(chunk("tool_output",
                nativeResult("call_t1", "workflow_run", "completed", "final output")));
        translator.onChunk(chunk("answer", deepAgentResult("最终结论")));
        List<DaEvent> closed = translator.onStreamClosed();

        assertThat(resultEvents).extracting(DaEvent::event).containsExactly("tool_result");
        assertThat(((Map<?, ?>) resultEvents.get(0).data()).get("id"))
                .isEqualTo(((Map<?, ?>) call.get(0).data()).get("id"));
        Map<?, ?> record = singleCallRecord(closed);
        assertThat(record.get("status")).as("改名后聚合记录必须回填终态").isEqualTo("completed");
        assertThat(record.get("output")).isEqualTo("final output");
    }

    @Test
    void toolOutputChunkType_errorMarksCallFailed() {
        translator.onChunk(chunk("tool_call", nativeCall("call_t2", "bash", "{}")));
        Map<String, Object> failed = new LinkedHashMap<>();
        failed.put("tool_call_id", "call_t2");
        failed.put("tool_name", "bash");
        failed.put("status", "error");
        failed.put("error", "denied by guardrail");
        translator.onChunk(chunk("tool_output", failed));
        translator.onChunk(chunk("answer", deepAgentResult("x")));
        List<DaEvent> closed = translator.onStreamClosed();

        Map<?, ?> record = singleCallRecord(closed);
        assertThat(record.get("status")).as("原生 error 载荷必须映射为 failed,不再一律 completed")
                .isEqualTo("failed");
        assertThat(record.get("output")).isEqualTo("denied by guardrail");
    }

    private static Map<?, ?> singleCallRecord(final List<DaEvent> closed) {
        for (DaEvent event : closed) {
            if ("complete".equals(event.event()) && event.data() instanceof Map<?, ?> data
                    && data.get("toolCalls") instanceof List<?> calls && calls.size() == 1
                    && calls.get(0) instanceof Map<?, ?> record) {
                return record;
            }
        }
        throw new AssertionError("complete event with one toolCall record not found");
    }

    @Test
    void sameToolTwice_resultsPairWithTheirOwnCalls() {
        List<DaEvent> firstCall = translator.onChunk(
                chunk("tool_call", nativeCall("c-a", "grep", "{\"pattern\":\"a\"}")));
        List<DaEvent> secondCall = translator.onChunk(
                chunk("tool_call", nativeCall("c-b", "grep", "{\"pattern\":\"b\"}")));

        // 结果倒序到达：按 tool_call_id 配对，不按同名先进先出
        List<DaEvent> secondResult = translator.onChunk(
                chunk("tool_result", nativeResult("c-b", "grep", "success", "B")));

        assertThat(dataOf(secondResult.get(0)).get("id")).isEqualTo(dataOf(secondCall.get(0)).get("id"))
                .isNotEqualTo(dataOf(firstCall.get(0)).get("id"));
    }

    @Test
    void deepAgentResultThenInterrupt_askUserWinsAndTaskAwaitsAnswer() {
        List<DaEvent> pending = translator.onChunk(chunk("answer", deepAgentResult(Map.of("tool_name", "write_file"))));
        List<DaEvent> asked = translator.onChunk(interrupt(permissionAsk("write_file", "call_9", null)));
        List<DaEvent> closed = translator.onStreamClosed();

        assertThat(pending).as("顶层 deep_agent_result 先暂存，不立即完成").isEmpty();
        assertThat(asked).extracting(DaEvent::event).containsExactly("ask_user");
        assertThat(dataOf(asked.get(0)).get("kind")).isEqualTo(DaEventTranslator.PERMISSION_CONFIRM_KIND);
        assertThat(closed).as("待答：关流不产出终态").isEmpty();
        assertThat(translator.isAwaitingAnswer()).isTrue();
        assertThat(translator.getTerminalStatus()).isEmpty();
    }

    @Test
    void deepAgentResultWithoutInterrupt_closesAsCompletedWithTextOutput() {
        translator.onChunk(chunk("llm_output", Map.of("content", "最终结论")));
        translator.onChunk(chunk("answer", deepAgentResult("最终结论")));

        List<DaEvent> closed = translator.onStreamClosed();

        assertThat(closed).extracting(DaEvent::event).contains("complete", "done");
        Map<String, Object> done = dataOf(closed.get(closed.size() - 1));
        assertThat(done.get("status")).isEqualTo("completed");
        assertThat(done.get("output")).isEqualTo("最终结论");
        assertThat(translator.getTerminalOutput()).isEqualTo("最终结论");
    }

    @Test
    void deepAgentResultNonTextOutput_fallsBackToAccumulatedText() {
        translator.onChunk(chunk("llm_output", Map.of("content", "正文片段")));
        translator.onChunk(chunk("answer", deepAgentResult(Map.of("tool_name", "bash", "tool_result", ""))));

        List<DaEvent> closed = translator.onStreamClosed();

        assertThat(dataOf(closed.get(closed.size() - 1)).get("output")).as("不把原始对象当输出").isEqualTo("正文片段");
    }

    @Test
    void duplicateInterruptItems_emitSingleAskUser() {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("message", "确认范围？");
        item.put("toolCallId", "call_dup");
        Map<String, Object> batch = new LinkedHashMap<>();
        batch.put("type", "__interaction__");
        batch.put("items", List.of(item, new LinkedHashMap<>(item)));

        List<DaEvent> events = translator.onChunk(interrupt(batch));

        assertThat(events).extracting(DaEvent::event).containsExactly("ask_user");
    }

    @Test
    void askUserSingleQuestion_flattensQuestionAndOptionLabels() {
        Map<String, Object> question = new LinkedHashMap<>();
        question.put("type", "__interaction__");
        question.put("message", "[范围] 请选择分析范围\n- 全部材料\n- 仅受案登记表");
        question.put("context", Map.of("questions", List.of(Map.of("question", "请选择分析范围", "header", "范围",
                "options", List.of(Map.of("label", "全部材料"), Map.of("label", "仅受案登记表"))))));

        List<DaEvent> events = translator.onChunk(interrupt(question));

        Map<String, Object> data = dataOf(events.get(0));
        assertThat(data.get("question")).isEqualTo("请选择分析范围");
        assertThat(data.get("options")).isEqualTo(List.of("全部材料", "仅受案登记表"));
        assertThat(data.get("kind")).as("普通提问标为 question，不是权限确认").isEqualTo(DaEventTranslator.QUESTION_KIND);
    }

    @Test
    void toolCallInput_reservedKeysRemoved() {
        List<DaEvent> events = translator.onChunk(chunk("tool_call", nativeCall("call_1", "sleep",
                "{\"duration\":500,\"__da_session\":\"s-1\",\"__da_tenant\":\"default-user\"}")));

        assertThat(dataOf(events.get(0)).get("input")).isEqualTo(Map.of("duration", 500));
    }

    @Test
    void permissionQuestion_reservedKeysRemoved() {
        Map<String, Object> ask = permissionAsk("bash", "call_1", "{command=echo hi, timeout=30, "
                + "__da_session=s-1, __da_tenant=default-user}\nMatched rule: tiered_policy:tools.bash");

        List<DaEvent> events = translator.onChunk(interrupt(ask));

        assertThat(String.valueOf(dataOf(events.get(0)).get("question"))).doesNotContain("__da_")
                .doesNotContain("s-1").contains("Arguments: {command=echo hi, timeout=30}");
    }
}
