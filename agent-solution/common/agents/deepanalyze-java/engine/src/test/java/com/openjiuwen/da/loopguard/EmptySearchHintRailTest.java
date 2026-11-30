/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.loopguard;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.da.tools.DaToolResultJsonRail;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * EmptySearchHintRail：检索为空时只在模型看到的工具消息后追加搜索建议（DA agent-runner.ts T1.7）。
 */
class EmptySearchHintRailTest {
    @Test
    void kbSearch_emptyBareArray_hintAppendedForModelOnly() {
        ToolCallInputs inputs = inputs("kb_search", "{\"query\":\"停电\"}", List.of());

        afterToolCall(inputs);

        assertThat(messageText(inputs)).startsWith("[]\n\n[搜索建议] 未找到结果。建议尝试：\n")
                .contains("1. 使用同义词或更通用的关键词重新搜索")
                .contains("2. 尝试使用 wiki_browse 浏览知识库文档列表")
                .contains("3. 尝试使用 doc_grep 进行精确文本匹配搜索")
                .endsWith("4. 重新分析问题，考虑不同的搜索角度")
                .doesNotContain("think");
        assertThat(AbilityManager.buildToolMessageContent(inputs.getToolResult()))
                .as("tool_result 事件仍是 JSON 原文，不带建议").isEqualTo("[]");
    }

    @Test
    void longQuery_suggestsFirstHalfAsShorterKeyword() {
        ToolCallInputs inputs = inputs("kb_search", "{\"query\":\"电网负荷预测模型精度对比分析\"}",
                Map.of("results", List.of(), "total", 0, "message", "Scope filter"));

        afterToolCall(inputs);

        assertThat(messageText(inputs)).contains("1. 使用更短的关键词重新搜索（如：\"电网负荷预测模\"）");
    }

    @Test
    void docGrepWikiBrowseAndWebSearch_emptyShapesRecognized() {
        ToolCallInputs grep = inputs("doc_grep", "{\"pattern\":\"x\"}",
                Map.of("pattern", "x", "totalMatches", 0, "matches", List.of()));
        ToolCallInputs browse = inputs("wiki_browse", "{\"kbId\":\"kb-1\"}",
                Map.of("kbId", "kb-1", "total", 0, "pages", List.of()));
        ToolCallInputs web = inputs("web_search", "{\"query\":\"q\"}", "No results found for \"q\".");

        afterToolCall(grep);
        afterToolCall(browse);
        afterToolCall(web);

        assertThat(messageText(grep)).contains("2. 尝试使用 kb_search 进行语义搜索");
        assertThat(messageText(browse)).contains("2. 尝试使用 kb_search 直接搜索内容").doesNotContain("3. ");
        assertThat(messageText(web)).startsWith("No results found for \"q\".\n\n[搜索建议]")
                .contains("2. 尝试使用 web_fetch 直接访问相关网站");
    }

    @Test
    void nonEmptyOtherToolFailureAndRewrittenMessage_leftUntouched() {
        ToolCallInputs hits = inputs("kb_search", "{\"query\":\"q\"}", List.of(Map.of("pageId", "p1")));
        ToolCallInputs expand = inputs("expand", "{}", Map.of("total", 0, "results", List.of()));
        ToolCallInputs failed = inputs("kb_search", "{}", List.of());
        failed.setToolResult(ToolOutput.builder().success(false).error("boom").build());
        ToolCallInputs offloaded = inputs("doc_grep", "{}", Map.of("matches", List.of()));
        offloaded.setToolMsg(new ToolMessage("[[OFFLOAD handle]]", "call_1", "doc_grep"));

        for (ToolCallInputs each : List.of(hits, expand, failed, offloaded)) {
            Object before = each.getToolMsg();
            afterToolCall(each);
            assertThat(each.getToolMsg()).isSameAs(before);
        }
    }

    @Test
    void afterJsonRail_hintAppendedToJsonText_resultLeftAsJson() {
        // 装配里 DaToolResultJsonRail（110）先跑，把 ToolOutput 写成 JSON 文本
        ToolCallInputs grep = inputs("doc_grep", "{\"pattern\":\"x\"}", Map.of("matches", List.of(), "total", 0));
        ToolCallInputs web = inputs("web_search", "{\"query\":\"q\"}", "No results found for \"q\".");
        ToolCallInputs hits = inputs("kb_search", "{\"query\":\"q\"}", List.of(Map.of("pageId", "p1")));
        for (ToolCallInputs each : List.of(grep, web, hits)) {
            new DaToolResultJsonRail().afterToolCall(AgentCallbackContext.builder().inputs(each).build());
        }
        String grepJson = String.valueOf(grep.getToolResult());
        String hitsMessage = messageText(hits);

        afterToolCall(grep);
        afterToolCall(web);
        afterToolCall(hits);

        assertThat(grep.getToolResult()).as("流式 tool_result 仍是 JSON 原文").isEqualTo(grepJson);
        assertThat(messageText(grep)).startsWith(grepJson + "\n\n[搜索建议]")
                .contains("2. 尝试使用 kb_search 进行语义搜索");
        assertThat(messageText(web)).contains("No results found").contains("[搜索建议]");
        assertThat(messageText(hits)).isEqualTo(hitsMessage);
        assertThat(new EmptySearchHintRail().getPriority()).isLessThan(new DaToolResultJsonRail().getPriority());
    }

    private static ToolCallInputs inputs(final String toolName, final String args, final Object data) {
        ToolOutput output = ToolOutput.builder().success(true).data(data).build();
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName(toolName);
        inputs.setToolArgs(args);
        inputs.setToolResult(output);
        inputs.setToolMsg(new ToolMessage(AbilityManager.buildToolMessageContent(output), "call_1", toolName));
        return inputs;
    }

    private static void afterToolCall(final ToolCallInputs inputs) {
        new EmptySearchHintRail().afterToolCall(AgentCallbackContext.builder().inputs(inputs).build());
    }

    private static String messageText(final ToolCallInputs inputs) {
        if (inputs.getToolMsg() instanceof ToolMessage message) {
            return message.getContentAsString();
        }
        throw new AssertionError("expected a ToolMessage, got " + inputs.getToolMsg());
    }
}
