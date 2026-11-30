/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.runtime.deep;

import com.openjiuwen.core.session.stream.OutputSchema;
import com.wealthpilot.agent.model.AgentEvent;
import com.wealthpilot.agent.model.ErrorEvent;
import com.wealthpilot.agent.model.FinalEvent;
import com.wealthpilot.agent.model.InterruptEvent;
import com.wealthpilot.agent.model.RawEvent;
import com.wealthpilot.agent.model.ReasoningEvent;
import com.wealthpilot.agent.model.TextEvent;
import com.wealthpilot.agent.model.ToolCallEvent;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AgentEventMapper 单测：表驱动全 chunk 类型 + payload 缺键容错 + 2000 截断 +
 * interrupt/final 分支（flat message 与 nested answer 两种载体）+ 空文本帧过滤 + 未知透传。
 */
class AgentEventMapperTest {
    private final AgentEventMapper mapper = new AgentEventMapper();

    /**
     * 类型安全下转型：先断言实际类型再 {@link Class#cast}（失败信息可读，无裸强转）
     *
     * @param type type
     * @param value value
     * @return result
     */
    private static <T> T as(Class<T> type, Object value) {
        assertThat(type.isInstance(value))
                .as("期望类型 %s，实际 %s（值=%s）", type.getSimpleName(),
                        value == null ? "null" : value.getClass().getSimpleName(), value)
                .isTrue();
        return type.cast(value);
    }

    /**
     * 键为 String 的 Map 下转型：逐项重建（String.valueOf），无 unchecked 转换
     *
     * @param value value
     * @return result
     */
    private static Map<String, Object> stringMap(Object value) {
        Map<?, ?> raw = as(Map.class, value);
        Map<String, Object> out = new LinkedHashMap<>();
        raw.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private static OutputSchema chunk(String type, Object payload) {
        return new OutputSchema(type, 0, payload);
    }

    private AgentEvent mapOne(String type, Object payload) {
        Optional<AgentEvent> ev = mapper.map(chunk(type, payload));
        assertThat(ev).isPresent();
        return ev.get();
    }

    // ---------- llm_output / llm_reasoning ----------

    @Test
    void llmOutput_mapsToText() {
        TextEvent ev = as(TextEvent.class, mapOne("llm_output", Map.of("content", "紫", "result_type", "answer")));
        assertThat(ev.getType()).isEqualTo("text");
        assertThat(ev.getText()).isEqualTo("紫");
    }

    @Test
    void llmOutput_fallsBackToTextKey() {
        TextEvent ev = as(TextEvent.class, mapOne("llm_output", Map.of("text", "hello")));
        assertThat(ev.getText()).isEqualTo("hello");
    }

    @Test
    void llmOutput_emptyContent_filtered() {
        assertThat(mapper.map(chunk("llm_output", Map.of("content", "")))).isEmpty();
    }

    @Test
    void llmOutput_missingContent_filtered() {
        assertThat(mapper.map(chunk("llm_output", Map.of("result_type", "answer")))).isEmpty();
    }

    @Test
    void llmReasoning_mapsToReasoning() {
        ReasoningEvent ev = as(ReasoningEvent.class, mapOne("llm_reasoning", Map.of("content", "思考中")));
        assertThat(ev.getType()).isEqualTo("reasoning");
        assertThat(ev.getText()).isEqualTo("思考中");
    }

    @Test
    void llmReasoning_empty_filtered() {
        assertThat(mapper.map(chunk("llm_reasoning", Map.of("content", "")))).isEmpty();
    }

    // ---------- tool_call / tool_result ----------

    @Test
    void toolCall_mapsToStartEventWithParsedArgs() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("tool_call_id", "call_1");
        payload.put("tool_name", "mcp_wealth-assistant-customer_wealth_assistant_customer_detail");
        payload.put("arguments", "{\"customerId\":\"2\"}");
        ToolCallEvent ev = as(ToolCallEvent.class, mapOne("tool_call", payload));
        assertThat(ev.getType()).isEqualTo("tool_call");
        assertThat(ev.getPhase()).isEqualTo("start");
        assertThat(ev.getName()).isEqualTo("mcp_wealth-assistant-customer_wealth_assistant_customer_detail");
        Map<String, Object> args = stringMap(ev.getArgs());
        assertThat(args).containsEntry("customerId", "2");
    }

    @Test
    void toolCall_badJsonArgs_keptAsRawString() {
        ToolCallEvent ev = as(ToolCallEvent.class, mapOne("tool_call",
                Map.of("tool_name", "t", "arguments", "not-json")));
        assertThat(ev.getArgs()).isEqualTo("not-json");
    }

    @Test
    void toolCall_missingPayloadKeys_tolerated() {
        ToolCallEvent ev = as(ToolCallEvent.class, mapOne("tool_call", Map.of()));
        assertThat(ev.getPhase()).isEqualTo("start");
        assertThat(ev.getName()).isEmpty();
        assertThat(ev.getArgs()).isNull();
    }

    @Test
    void toolResult_mapsToEndEventWithPreview() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("tool_name", "detail");
        payload.put("status", "completed");
        payload.put("result", "{result={ok:true}}");
        ToolCallEvent ev = as(ToolCallEvent.class, mapOne("tool_result", payload));
        assertThat(ev.getType()).isEqualTo("tool_call");
        assertThat(ev.getPhase()).isEqualTo("end");
        assertThat(ev.getName()).isEqualTo("detail");
        assertThat(ev.getPreview()).isEqualTo("{result={ok:true}}");
    }

    @Test
    void toolResult_truncatesTo2000() {
        String big = "x".repeat(3000);
        ToolCallEvent ev = as(ToolCallEvent.class, mapOne("tool_result", Map.of("tool_name", "t", "result", big)));
        assertThat(ev.getPreview()).hasSize(2000);
    }

    @Test
    void toolResult_usesErrorKeyWhenNoResult() {
        ToolCallEvent ev = as(ToolCallEvent.class, mapOne("tool_result",
                Map.of("tool_name", "t", "status", "error", "error", "boom")));
        assertThat(ev.getPreview()).isEqualTo("boom");
    }

    @Test
    void toolResult_nullResult_emptyPreview() {
        ToolCallEvent ev = as(ToolCallEvent.class, mapOne("tool_result", Map.of("tool_name", "t")));
        assertThat(ev.getPreview()).isEmpty();
    }

    // ---------- message (flat) ----------

    @Test
    void message_flat_final() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("result_type", "answer");
        payload.put("output", "最终回复");
        FinalEvent ev = as(FinalEvent.class, mapOne("message", payload));
        assertThat(ev.getType()).isEqualTo("final");
        assertThat(ev.getContent()).isEqualTo("最终回复");
    }

    @Test
    void message_flat_interrupt() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("result_type", "interrupt");
        payload.put("output", "需要确认");
        InterruptEvent ev = as(InterruptEvent.class, mapOne("message", payload));
        assertThat(ev.getType()).isEqualTo("interrupt");
        assertThat(ev.getContent()).isEqualTo("需要确认");
    }

    // ---------- answer (nested task-loop envelope) ----------

    @Test
    void answer_nested_final() {
        Map<String, Object> round = new HashMap<>();
        round.put("status", "completed");
        round.put("round", 1);
        round.put("output", "信封里的最终答案");
        round.put("result_type", "answer");
        Map<String, Object> deepResult = new HashMap<>();
        deepResult.put("type", "deep_agent_result");
        deepResult.put("rounds", List.of(round));
        FinalEvent ev = as(FinalEvent.class, mapOne("answer", Map.of("output", deepResult)));
        assertThat(ev.getType()).isEqualTo("final");
        assertThat(ev.getContent()).isEqualTo("信封里的最终答案");
    }

    @Test
    void answer_nested_interrupt() {
        Map<String, Object> round = new HashMap<>();
        round.put("output", "中断输出");
        round.put("result_type", "interrupt");
        Map<String, Object> deepResult = new HashMap<>();
        deepResult.put("rounds", List.of(round));
        InterruptEvent ev = as(InterruptEvent.class, mapOne("answer", Map.of("output", deepResult)));
        assertThat(ev.getType()).isEqualTo("interrupt");
        assertThat(ev.getContent()).isEqualTo("中断输出");
    }

    @Test
    void answer_nested_takesLastRound() {
        Map<String, Object> r1 = new HashMap<>();
        r1.put("output", "第一轮");
        r1.put("result_type", "answer");
        Map<String, Object> r2 = new HashMap<>();
        r2.put("output", "第二轮");
        r2.put("result_type", "answer");
        Map<String, Object> deepResult = new HashMap<>();
        deepResult.put("rounds", List.of(r1, r2));
        FinalEvent ev = as(FinalEvent.class, mapOne("answer", Map.of("output", deepResult)));
        assertThat(ev.getContent()).isEqualTo("第二轮");
    }

    @Test
    void answer_emptyRounds_gracefulNullContent() {
        Map<String, Object> deepResult = new HashMap<>();
        deepResult.put("rounds", List.of());
        FinalEvent ev = as(FinalEvent.class, mapOne("answer", Map.of("output", deepResult)));
        assertThat(ev.getContent()).isNull();
    }

    // ---------- error ----------

    @Test
    void error_mapsToErrorEvent() {
        ErrorEvent ev = as(ErrorEvent.class, mapOne("error", Map.of("error", "出错了")));
        assertThat(ev.getType()).isEqualTo("error");
        assertThat(ev.getError()).isEqualTo("出错了");
    }

    @Test
    void error_fallsBackToMessageKey() {
        ErrorEvent ev = as(ErrorEvent.class, mapOne("error", Map.of("message", "网关 500")));
        assertThat(ev.getError()).isEqualTo("网关 500");
    }

    // ---------- ignored ----------

    @Test
    void llmUsage_ignored() {
        assertThat(mapper.map(chunk("llm_usage", Map.of("usage_metadata", Map.of("total_tokens", 100))))).isEmpty();
    }

    @Test
    void controllerOutput_ignored() {
        assertThat(mapper.map(chunk("controller_output", Map.of("type", "processing")))).isEmpty();
    }

    // ---------- unknown / passthrough ----------

    @Test
    void unknownType_passthroughAsRawEvent() {
        Map<String, Object> payload = Map.of("content", "自定义");
        RawEvent ev = as(RawEvent.class, mapOne("custom_type", payload));
        assertThat(ev.getType()).isEqualTo("custom_type");
        assertThat(ev.getData()).isEqualTo(payload);
    }

    // ---------- malformed chunks ----------

    @Test
    void nonTraceSchemaChunk_empty() {
        assertThat(mapper.map("raw-string")).isEmpty();
        assertThat(mapper.map(null)).isEmpty();
    }

    @Test
    void nullPayload_tolerated() {
        // llm_output with null payload → content "" → filtered
        assertThat(mapper.map(chunk("llm_output", null))).isEmpty();
    }

    @Test
    void blankType_empty() {
        assertThat(mapper.map(chunk("", Map.of("content", "x")))).isEmpty();
    }
}
