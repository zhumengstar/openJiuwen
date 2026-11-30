/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.testsupport;

import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextHolder;

import java.util.List;
import java.util.function.Supplier;

/**
 * 测试里在某个 DA 会话的工具调用窗口内执行一段代码（DaToolContextHolder 置入、结束清除）。
 *
 * @since 0.1.3
 */
public final class ToolSessions {
    private ToolSessions() {
    }

    /**
     * 在指定会话（无知识库、联网打开）的窗口内执行。
     *
     * @param sessionId 会话 id
     * @param action 要执行的代码
     * @param <T> 结果类型
     * @return 执行结果
     */
    public static <T> T inSession(String sessionId, Supplier<T> action) {
        return inSession(new DaToolContext(sessionId, "t", List.of()), action);
    }

    /**
     * 在指定工具上下文的窗口内执行。
     *
     * @param context 工具上下文
     * @param action 要执行的代码
     * @param <T> 结果类型
     * @return 执行结果
     */
    public static <T> T inSession(DaToolContext context, Supplier<T> action) {
        DaToolContextHolder.set(context);
        try {
            return action.get();
        } finally {
            DaToolContextHolder.clear();
        }
    }
}
