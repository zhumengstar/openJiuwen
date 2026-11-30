/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import com.openjiuwen.core.session.SessionContextHolder;

import java.util.Optional;

/**
 * 工具调用窗口的 DaToolContext 持有器。
 *
 * <p>两级解析：</p>
 * <ul>
 * <li>ThreadLocal 窗口：DaToolContextRail 在 beforeToolCall 置入、afterToolCall/onToolException
 * 清除，覆盖回调线程上的读取；</li>
 * <li>core 会话回查：core 0.1.17 起工具本体提交到共享线程池执行（AbilityManager.invokeWithTimeout），
 * 回调线程上置入的 ThreadLocal 在工具线程不可见；core 在工具线程上绑定本次调用的会话
 * （AbilityManager.invokeTool → SessionContextHolder），按其会话 id 回查任务入口建档的
 * {@link DaToolContextRegistry}。core 在工具体结束后还原会话绑定，窗口外读取仍为空。</li>
 * </ul>
 *
 * @since 0.1.1
 */
public final class DaToolContextHolder {
    private static final ThreadLocal<DaToolContext> CURRENT = new ThreadLocal<>();

    private DaToolContextHolder() {
    }

    /**
     * 置入当前线程的工具调用上下文。
     *
     * @param context 请求级工具上下文
     */
    public static void set(DaToolContext context) {
        CURRENT.set(context);
    }

    /**
     * 读取工具调用上下文：先读当前线程窗口，缺席时按 core 绑定的会话 id 回查注册表。
     *
     * @return 上下文（窗口外且无会话绑定时为空）
     */
    public static Optional<DaToolContext> get() {
        DaToolContext current = CURRENT.get();
        if (current != null) {
            return Optional.of(current);
        }
        String sessionId = SessionContextHolder.resolveSessionId(SessionContextHolder.getCurrentSession());
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return DaToolContextRegistry.resolve(sessionId);
    }

    /**
     * 清除当前线程的上下文（工具执行结束必须调用）。
     */
    public static void clear() {
        CURRENT.remove();
    }
}
