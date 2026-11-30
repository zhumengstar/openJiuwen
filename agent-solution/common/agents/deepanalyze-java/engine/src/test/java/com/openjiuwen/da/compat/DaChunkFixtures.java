/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.openjiuwen.da.testsupport.ToolResults;
import com.openjiuwen.service.spec.dto.QueryChunk;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * compat 包测试共用的 core 流块与载荷构造。
 *
 * @since 0.1.3
 */
final class DaChunkFixtures {
    /** 允许执行的权限确认回答。 */
    static final Map<String, Object> ALLOW = Map.of("approved", true, "feedback", "允许");

    private DaChunkFixtures() {
    }

    static QueryChunk chunk(String type, Object payload) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("type", type);
        data.put("index", 0);
        data.put("payload", payload);
        return new QueryChunk(QueryChunk.TYPE_CHUNK, data);
    }

    static QueryChunk interrupt(Map<String, Object> body) {
        return new QueryChunk(QueryChunk.TYPE_INTERRUPT, body);
    }

    static QueryChunk errorChunk(String message) {
        return new QueryChunk(QueryChunk.TYPE_ERROR, Map.of("error", message));
    }

    static QueryChunk answer(Object output) {
        return chunk("answer", Map.of("output", output));
    }

    // 旧形态工具块：tool_args / tool_result 键
    static Map<String, Object> toolPayload(String toolName, String callId, String result) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool_name", toolName);
        payload.put("tool_call_id", callId);
        payload.put("tool_args", Map.of("path", "a.txt"));
        if (result != null) {
            payload.put("tool_result", result);
        }
        return payload;
    }

    // core 原生工具调用块：arguments 是 JSON 字符串
    static Map<String, Object> nativeCall(String id, String tool, String arguments) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool_call_id", id);
        payload.put("tool_name", tool);
        payload.put("arguments", arguments);
        return payload;
    }

    static Map<String, Object> nativeResult(String id, String tool, String status, String result) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool_call_id", id);
        payload.put("tool_name", tool);
        payload.put("status", status);
        payload.put("result", result);
        return payload;
    }

    // 单轮顶层结果：answer 块载荷 {output: {type: deep_agent_result, output: ...}}
    static Map<String, Object> deepAgentResult(Object innerOutput) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "deep_agent_result");
        result.put("agent_name", "deepanalyze-agent");
        result.put("output", innerOutput);
        return Map.of("output", result);
    }

    // DeepAgent.runTaskLoop 的结果形态：最后一轮放在 final_result，有 output 时复制到顶层
    static Map<String, Object> taskLoopResult(Map<String, Object> finalRound, String output) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "deep_agent_result");
        result.put("agent_name", "deepanalyze-agent");
        result.put("rounds", List.of(finalRound));
        result.put("final_result", finalRound);
        if (output != null) {
            result.put("output", output);
        }
        return Map.of("output", result);
    }

    // core 权限确认中断项；arguments 为 null 时问句不带入参行
    static Map<String, Object> permissionAsk(String tool, String toolCallId, String arguments) {
        Map<String, Object> ask = new LinkedHashMap<>();
        ask.put("type", "__interaction__");
        ask.put("message", "Tool `" + tool + "` requires permission before execution."
                + (arguments == null ? "" : "\nArguments: " + arguments));
        ask.put("payloadSchema", Map.of("properties", Map.of("approved", Map.of("type", "boolean"))));
        ask.put("toolCallId", toolCallId);
        ask.put("toolName", tool);
        return ask;
    }

    @SafeVarargs
    static QueryChunk interrupts(Map<String, Object>... items) {
        return interrupts(List.of(items));
    }

    static QueryChunk interrupts(List<Map<String, Object>> items) {
        Map<String, Object> batch = new LinkedHashMap<>();
        batch.put("type", "__interaction__");
        batch.put("items", items);
        return interrupt(batch);
    }

    static Map<String, Object> dataOf(DaEvent event) {
        return ToolResults.map(event.data());
    }

    static Map<String, Object> dataOf(DaEventEnvelope envelope) {
        return ToolResults.map(envelope.data());
    }
}
