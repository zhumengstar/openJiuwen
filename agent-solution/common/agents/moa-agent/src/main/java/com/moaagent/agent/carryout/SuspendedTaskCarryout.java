/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.carryout;

import com.moaagent.agent.continuation.SuspendedTasks;
import com.moaagent.agent.interaction.EventEmitters;
import com.moaagent.agent.interaction.FrontendEventType;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 向前端展示已挂起任务，不提供主动恢复或选择执行能力。
 *
 * @since 0.1.0
 */
public final class SuspendedTaskCarryout {
    private static final String SHOWN_KEY = "__moa_suspended_tasks_shown__";

    /**
     * 判断当前场景是否需要展示挂起任务。
     *
     * @param query 本次用户请求文本
     * @return 是否满足所述条件
     */
    public boolean matches(String query) {
        return List.of("挂起任务", "查看挂起任务", "未完成任务").contains(query.trim());
    }

    /**
     * 仅展示已挂起任务，不提供任务恢复或选择入口。
     *
     * @param ctx 轨道回调上下文
     * @param explicit 是否由显式请求触发展示
     * @return 仅展示已挂起任务，不提供任务恢复或选择入口
     */
    public String present(AgentCallbackContext ctx, boolean explicit) {
        List<Map<String, Object>> items = SuspendedTasks.records(ctx.getSession()).stream()
                .filter(task -> "SUSPENDED".equals(task.status())).map(task -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", task.id());
                    item.put("query", task.query());
                    item.put("status", task.status());
                    item.put("plan_revision", task.revision());
                    item.put("execution_started", task.executionStarted());
                    item.put("suspended_at", task.suspendedAt());
                    item.put("name", task.name());
                    item.put("adapter", task.adapter());
                    item.put("intent", task.intent());
                    return item;
                }).toList();
        String text = items.isEmpty() ? "当前会话暂无挂起任务记录。" : "本会话记录的挂起任务："
                + items.stream().map(item -> String.valueOf(item.get("query")))
                        .reduce((first, second) -> first + "；" + second).orElse("");
        String fingerprint = Json.write(items);
        Object previous = ctx.getSession().getState(SHOWN_KEY);
        if (explicit || (!items.isEmpty() || previous != null) && !fingerprint.equals(previous)) {
            EventEmitters.emit(ctx, FrontendEventType.FINAL_ANSWER_CHUNK, Map.of("content", text));
            ctx.getSession().updateState(Map.of(SHOWN_KEY, fingerprint));
        }
        return text;
    }
}
