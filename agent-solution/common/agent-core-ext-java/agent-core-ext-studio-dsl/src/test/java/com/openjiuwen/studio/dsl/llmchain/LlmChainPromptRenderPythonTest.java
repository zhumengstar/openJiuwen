/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.llmchain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Python {@code _render_prompt} parity: placeholders are substituted with {@code str(value)},
 * so container values render as CPython repr ({@code [{'role': 'user', 'content': …}]}).
 *
 * @since 0.1.3
 */
class LlmChainPromptRenderPythonTest {
    @Test
    void historyListRendersAsPythonRepr() {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "user");
        msg.put("content", "从储蓄卡转转账200元");

        String rendered = LlmChainPrompt.renderPrompt(
                "对话历史：{{history}}\n用户输入：{{query}}",
                Map.of("history", List.of(msg), "query", "从储蓄卡转转账200元"));

        assertThat(rendered).isEqualTo(
                "对话历史：[{'role': 'user', 'content': '从储蓄卡转转账200元'}]\n"
                        + "用户输入：从储蓄卡转转账200元");
    }

    @Test
    void scalarRenderingStillMatchesPythonStr() {
        assertThat(LlmChainPrompt.renderPrompt("{{flag}}/{{count}}",
                Map.of("flag", true, "count", 2))).isEqualTo("True/2");
    }
}
