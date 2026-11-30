/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ToolResultJsonRail: successful results become JSON text; everything else stays as is.
 */
class ToolResultJsonRailTest {
    @Test
    void mapDataRewrittenAsJsonForModelAndStream() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pattern", "a,b={c}");
        Map<String, Object> hit = new LinkedHashMap<>();
        hit.put("file", "docs/a.md");
        hit.put("line", 3);
        data.put("results", List.of(hit));
        ToolCallInputs inputs = inputsFor(ToolOutput.builder().success(true).data(data).build());

        ToolResultJsonRail.rewrite(inputs);

        String json = "{\"pattern\":\"a,b={c}\",\"results\":[{\"file\":\"docs/a.md\",\"line\":3}]}";
        assertThat(inputs.getToolMsg()).isInstanceOfSatisfying(ToolMessage.class, message -> {
            assertThat(message.getContentAsString()).isEqualTo(json);
            assertThat(message.getToolCallId()).isEqualTo("call_1");
        });
        assertThat(AbilityManager.buildToolMessageContent(inputs.getToolResult()))
                .as("tool_result chunk uses the same text").isEqualTo(json);
    }

    @Test
    void contentDataFailureAndRewrittenMessageLeftUntouched() {
        ToolOutput withContent = ToolOutput.builder().success(true).data(Map.of("content", "file body")).build();
        ToolOutput failed = ToolOutput.builder().success(false).error("boom").build();
        ToolCallInputs content = inputsFor(withContent);
        ToolCallInputs failure = inputsFor(failed);
        ToolCallInputs rewritten = inputsFor(ToolOutput.builder().success(true).data(Map.of("a", 1)).build());
        rewritten.setToolMsg(new ToolMessage("[[OFFLOAD handle]]", "call_1", "grep"));

        ToolResultJsonRail.rewrite(content);
        ToolResultJsonRail.rewrite(failure);
        ToolResultJsonRail.rewrite(rewritten);

        assertThat(content.getToolResult()).isSameAs(withContent);
        assertThat(failure.getToolResult()).isSameAs(failed);
        assertThat(rewritten.getToolMsg()).isInstanceOfSatisfying(ToolMessage.class,
                message -> assertThat(message.getContentAsString()).isEqualTo("[[OFFLOAD handle]]"));
    }

    @Test
    void stringDataPassedThroughWithoutToStringWrapper() {
        ToolCallInputs inputs = inputsFor(ToolOutput.builder().success(true).data("plain text").build());

        ToolResultJsonRail.rewrite(inputs);

        assertThat(inputs.getToolMsg()).isInstanceOfSatisfying(ToolMessage.class,
                message -> assertThat(message.getContentAsString()).isEqualTo("plain text"));
    }

    private static ToolCallInputs inputsFor(final ToolOutput output) {
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName("grep");
        inputs.setToolResult(output);
        inputs.setToolMsg(new ToolMessage(AbilityManager.buildToolMessageContent(output), "call_1", "grep"));
        return inputs;
    }
}
