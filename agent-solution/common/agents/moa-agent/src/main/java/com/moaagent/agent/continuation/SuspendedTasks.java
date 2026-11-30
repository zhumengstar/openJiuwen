/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.continuation;

import com.fasterxml.jackson.core.type.TypeReference;
import com.moaagent.agent.carryout.SessionLedger;
import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.session.AgentSessionApi;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 将未完成任务标记为挂起，并在会话中保存可供前端展示的任务记录。
 *
 * @since 0.1.0
 */
public final class SuspendedTasks {
    /**
     * 会话持久化状态使用的字段键。
     */
    public static final String STATE_KEY = "__moa_suspended_tasks__";

    private SuspendedTasks() {
    }

    /**
     * 读取会话中保存的挂起任务清单。
     *
     * @param session 当前请求所属会话
     * @return 读取会话中保存的挂起任务清单
     */
    public static List<Task> records(AgentSessionApi session) {
        Object stored = session.getState(STATE_KEY);
        if (stored == null) {
            return new ArrayList<>();
        }
        if (!(stored instanceof String text)) {
            throw new IllegalStateException("持久化会话状态必须为 JSON 字符串");
        }
        try {
            return Json.MAPPER.readValue(text, new TypeReference<List<Task>>() { });
        } catch (IOException exception) {
            throw new IllegalStateException("挂起任务状态损坏", exception);
        }
    }

    /**
     * 将当前规划的未完成任务标记并记录为挂起状态。
     *
     * @param session 当前请求所属会话
     * @param plan 当前请求的任务规划
     */
    public static void suspend(AgentSessionApi session, StagePlan plan) {
        List<Task> tasks = records(session);
        for (StagePlan.Todo todo : plan.getTodos()) {
            if (!List.of(StagePlan.Status.DRAFT, StagePlan.Status.BOUND, StagePlan.Status.PENDING,
                    StagePlan.Status.RUNNING).contains(todo.getStatus())) {
                continue;
            }
            if (tasks.stream().noneMatch(task -> task.id().equals(todo.getId()))) {
                tasks.add(new Task(todo.getId(), plan.getRevision(), todo.getQuery(),
                        todo.getBinding() == null ? todo.getQuery() : todo.getBinding().name(),
                        todo.getBinding() == null ? "" : todo.getBinding().adapter(),
                        todo.getBinding() == null ? "" : todo.getBinding().intent(),
                        todo.getStatus() == StagePlan.Status.RUNNING, "SUSPENDED", System.currentTimeMillis()));
            }
            todo.setStatus(StagePlan.Status.SUSPENDED);
            SessionLedger.finished(session, todo.getId(), "SUSPENDED");
        }
        session.updateState(Map.of(STATE_KEY, Json.write(tasks)));
    }

    public record Task(String id, int revision, String query, String name, String adapter, String intent,
            boolean executionStarted, String status, long suspendedAt) {
    }
}
