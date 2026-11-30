/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.harness.tools.ToolOutput;

/**
 * 工具入参的安全取值帮手。
 *
 * @since 0.1.3
 */
public final class ToolArgs {
    private ToolArgs() {
    }

    /**
     * 取字符串入参。
     *
     * @param raw 原始对象
     * @return 字符串（非 String 输入返回空串）
     */
    public static String str(final Object raw) {
        return raw instanceof String s ? s : "";
    }

    /**
     * 失败的工具结果。
     *
     * @param message 报错文字
     * @return success=false、带报错文字的 ToolOutput
     */
    public static ToolOutput fail(final String message) {
        return ToolOutput.builder().success(false).error(message).build();
    }
}
