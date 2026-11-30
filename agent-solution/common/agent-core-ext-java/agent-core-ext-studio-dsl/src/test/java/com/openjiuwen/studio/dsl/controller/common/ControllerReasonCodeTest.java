/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * {@link ControllerReasonCode#format} 注入安全:实参来自宿主异常文本(如
 * {@code ControllerPlanner} 的 {@code e.getMessage()}),其中的 {@code $}/{@code \} 必须
 * 原样插值,不得被 {@code replaceFirst} 当作替换引用语法解析。
 *
 * @since 0.1.1
 */
class ControllerReasonCodeTest {
    @Test
    void formatInterpolatesReplacementMetacharactersVerbatim() {
        // 修复前:替换串里的 $100 被解析为不存在的捕获组(IndexOutOfBounds),
        // 反斜杠被解析为转义序列(IllegalArgumentException)——异常从调用方的 catch 块内再抛
        String formatted = ControllerReasonCode.CONTROLLER_INTENT_DETECTION_ERROR
                .format("Error during intent detection: $100 \\ e");

        assertThat(formatted)
                .isEqualTo("Controller intent detection--Error Error during intent detection: $100 \\ e");
    }

    @Test
    void formatTreatsNullArgumentAsNullLiteral() {
        // 用显式 String 变量传 null(而非 (String) null 强转):仍是"单个 null 实参"语义,
        // 即 String[]{null} 而非 null 数组
        String nullArgument = null;
        assertThat(ControllerReasonCode.CONTROLLER_INTENT_DETECTION_ERROR.format(nullArgument))
                .isEqualTo("Controller intent detection--Error null");
    }
}
