/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * ask_user 工具卡行为测试——契约面（name/参数）与降级路径（rail 缺席时
 * 可区分错误＋回退提示）；装配门控与 rail 构建。
 */
class DaAskUserToolsTest {
    /**
     * 工具 invoke 返回值转 ToolOutput 信封（类型不符抛 AssertionError）。
     *
     * @param raw 工具 invoke 返回值
     * @return ToolOutput 信封（类型不符抛 AssertionError）
     */
    private static ToolOutput asToolOutput(final Object raw) {
        if (raw instanceof ToolOutput output) {
            return output;
        }
        throw new AssertionError("expected ToolOutput but was: " + raw.getClass());
    }

    @Test
    void toolCardCarriesQuestionAndOptionsSchema() {
        DaAskUserTools.AskUserTool tool = new DaAskUserTools.AskUserTool();

        assertThat(tool.getCard().getName()).isEqualTo("ask_user");
        Map<?, ?> params = tool.getCard().getInputParams();
        assertThat(String.valueOf(params)).contains("question").contains("options");
    }

    @Test
    void invokeWithoutRailDegradesDistinguishably() {
        DaAskUserTools.AskUserTool tool = new DaAskUserTools.AskUserTool();

        ToolOutput result = asToolOutput(tool.invoke(Map.of("question", "分析全部还是特定类别？"), Map.of()));

        assertThat(result.isSuccess()).as("rail 缺席降级：可区分错误不阻塞").isFalse();
        assertThat(result.getError()).contains("not available").contains("best judgment");
    }

    @Test
    void toolCardIsAskUserName() {
        assertThat(new DaAskUserTools.AskUserTool().getCard().getId())
                .isEqualTo(DaAskUserTools.AskUserTool.TOOL_ID);
    }
}
