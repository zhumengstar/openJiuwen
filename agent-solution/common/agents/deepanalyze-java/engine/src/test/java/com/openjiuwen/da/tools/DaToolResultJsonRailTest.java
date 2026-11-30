/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * 工具结果 JSON 化 Rail 契约测试——ToolOutput 信封经改写后模型可见面为 JSON
 * 字符串（成功态 data 序列化 / 错误态 error 形态 / String 直返透传 / null 安全）。
 */
class DaToolResultJsonRailTest {
    private static ToolCallInputs inputs(final Object result, final String callId) {
        ToolCall call = new ToolCall();
        call.setId(callId);
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName("test_tool");
        inputs.setToolCall(call);
        inputs.setToolResult(result);
        return inputs;
    }

    private static AgentCallbackContext context(final ToolCallInputs inputs) {
        AgentCallbackContext ctx = AgentCallbackContext.builder().build();
        ctx.setInputs(inputs);
        return ctx;
    }

    private static ToolMessage asToolMessage(final Object raw) {
        if (raw instanceof ToolMessage message) {
            return message;
        }
        throw new AssertionError("expected ToolMessage but was: " + raw.getClass());
    }

    @Test
    void toolOutputDataSerializedToJson() {
        DaToolResultJsonRail rail = new DaToolResultJsonRail();
        ToolCallInputs inputs = inputs(ToolOutput.builder().success(true)
                .data(Map.of("pushed", true, "title", "测试")).build(), "tc-1");

        rail.afterToolCall(context(inputs));

        assertThat(inputs.getToolResult()).isInstanceOf(String.class);
        String json = String.valueOf(inputs.getToolResult());
        assertThat(json).startsWith("{").contains("\"pushed\":true").contains("\"title\":\"测试\"");
        assertThat(inputs.getToolMsg()).isNotNull();
        assertThat(asToolMessage(inputs.getToolMsg()).getContent()).isEqualTo(json);
    }

    @Test
    void toolOutputErrorSerializedAsErrorJson() {
        DaToolResultJsonRail rail = new DaToolResultJsonRail();
        ToolCallInputs inputs = inputs(ToolOutput.builder().success(false)
                .error("not found").build(), "tc-2");

        rail.afterToolCall(context(inputs));

        String json = String.valueOf(inputs.getToolResult());
        assertThat(json).isEqualTo("{\"error\":\"not found\"}");
    }

    @Test
    void nullDataSerializedAsEmptyObject() {
        DaToolResultJsonRail rail = new DaToolResultJsonRail();
        ToolCallInputs inputs = inputs(ToolOutput.builder().success(true).build(), "tc-3");

        rail.afterToolCall(context(inputs));

        assertThat(String.valueOf(inputs.getToolResult())).isEqualTo("{}");
    }

    @Test
    void stringResultPassedThrough() {
        DaToolResultJsonRail rail = new DaToolResultJsonRail();
        ToolCallInputs inputs = inputs("already-json", "tc-4");

        rail.afterToolCall(context(inputs));

        assertThat(inputs.getToolResult()).isEqualTo("already-json");
        assertThat(inputs.getToolMsg()).isNull();
    }

    @Test
    void nullResultIsNoOp() {
        DaToolResultJsonRail rail = new DaToolResultJsonRail();
        ToolCallInputs inputs = inputs(null, "tc-5");

        rail.afterToolCall(context(inputs));

        assertThat(inputs.getToolResult()).isNull();
    }

    @Test
    void listDataSerializedToJsonArray() {
        DaToolResultJsonRail rail = new DaToolResultJsonRail();
        ToolCallInputs inputs = inputs(ToolOutput.builder().success(true)
                .data(List.of("a", "b")).build(), "tc-6");

        rail.afterToolCall(context(inputs));

        assertThat(String.valueOf(inputs.getToolResult())).isEqualTo("[\"a\",\"b\"]");
    }

    @Test
    void serializationFailurePreservesOriginalToolOutput() {
        DaToolResultJsonRail rail = new DaToolResultJsonRail();
        ToolOutput original = ToolOutput.builder().success(true).data(new Object()).build();
        ToolCallInputs inputs = inputs(original, "tc-7");

        rail.afterToolCall(context(inputs));

        assertThat(inputs.getToolResult()).as("序列化失败保留原 ToolOutput（不静默替换）")
                .isSameAs(original);
        assertThat(inputs.getToolMsg()).isNull();
    }

    @Test
    void priorityIsAboveToolTrackingRail() {
        DaToolResultJsonRail rail = new DaToolResultJsonRail();
        assertThat(rail.getPriority())
                .as("改写先于 SSE 事件发射（core ToolTrackingRail 优先级 100）").isEqualTo(110);
    }
}
