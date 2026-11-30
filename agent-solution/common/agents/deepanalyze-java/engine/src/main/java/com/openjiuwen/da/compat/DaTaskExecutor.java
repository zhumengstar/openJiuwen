/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

/**
 * DA 任务执行桥：把一次 run-stream（或中断回答续跑）的执行接到事件翻译泵与缓冲上。
 *
 * <p>生产实现桥接 AgentHandler.streamQuery（与 A2A 入口同一 Handler 实例）；
 * 测试实现可注入脚本化 chunk 源。调用为阻塞语义，由调用方放入任务执行器。
 * 实现须遵守：返回前保证缓冲完成标记与注册表终态落定（待答场景除外——
 * 待答不落终态、不标完成，任务保持可续跑）。</p>
 *
 * @since 0.1.1
 */
public interface DaTaskExecutor {
    /**
     * 执行任务并把翻译产物推入缓冲。
     *
     * @param execution 执行上下文
     */
    void execute(DaTaskExecution execution);
}
