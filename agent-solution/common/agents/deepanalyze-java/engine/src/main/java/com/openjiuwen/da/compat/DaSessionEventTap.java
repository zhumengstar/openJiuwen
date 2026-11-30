/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * 会话当前任务的 SSE 旁路写入口。
 *
 * <p>编排成员（workflow_run 的成员、delegate_task 的执行体）在自己的线程里产生进度事件，不经 core 的流：这里按会话
 * 找到正在执行的任务，直接写进它的事件缓冲，与翻译泵写出的事件在同一条 SSE 里（断线重放同样可见）。任务开始执行时
 * 登记（{@link DaHandlerTaskExecutor#execute}），落终态时注销（{@link DaHandlerTaskExecutor#settle}）；同会话的任务
 * 串行，一个会话同时只有一个登记，后登记的覆盖先登记的。会话没有执行中的任务时（例如委托任务在发起它的那次回答结束后
 * 还在跑）写入被丢弃。</p>
 *
 * @since 0.1.3
 */
public final class DaSessionEventTap {
    private static final ConcurrentHashMap<String, Target> TARGETS = new ConcurrentHashMap<>();

    private DaSessionEventTap() {
    }

    /**
     * 登记会话正在执行的任务。
     *
     * @param sessionId 会话 id
     * @param taskId 任务 id
     * @param buffer 任务的事件缓冲
     */
    public static void open(String sessionId, String taskId, DaTaskEventBuffer buffer) {
        if (sessionId != null && !sessionId.isBlank() && taskId != null && buffer != null) {
            TARGETS.put(sessionId, new Target(taskId, buffer));
        }
    }

    /**
     * 注销（只注销同一任务的登记）。
     *
     * @param sessionId 会话 id
     * @param taskId 任务 id
     */
    public static void close(String sessionId, String taskId) {
        if (sessionId != null) {
            TARGETS.computeIfPresent(sessionId, (key, target) -> target.taskId().equals(taskId) ? null : target);
        }
    }

    /**
     * 写进会话当前任务的 SSE。
     *
     * @param sessionId 会话 id
     * @param event SSE 事件名
     * @param dataForTask 当前任务 id → 要按序写入的事件载荷（可按任务 id 决定是否先补发前导事件）
     * @return 写入的任务 id；会话没有执行中的任务时为空
     */
    public static Optional<String> push(String sessionId, String event, Function<String, List<?>> dataForTask) {
        Target target = sessionId == null ? null : TARGETS.get(sessionId);
        if (target == null || target.buffer().isCompleted(target.taskId())) {
            return Optional.empty();
        }
        synchronized (target) {
            for (Object data : dataForTask.apply(target.taskId())) {
                target.buffer().push(target.taskId(), event, data);
            }
        }
        return Optional.of(target.taskId());
    }

    /** 登记项。 */
    private record Target(String taskId, DaTaskEventBuffer buffer) {
    }
}
