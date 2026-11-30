/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.planning;

import com.moaagent.agent.discovery.CandidateCard;
import com.openjiuwen.core.session.AgentSessionApi;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 只读规划展示上下文；不透传任务原文、应答、metadata 或持久化快照。
 *
 * @since 0.1.0
 */
public final class PlanningNarrationContext {
    private PlanningNarrationContext() { }

    /**
     * 从当前会话规划状态构建模型等待阶段的展示属性。
     *
     * @param session 当前运行时会话
     * @return 脱敏的展示属性
     */
    public static Map<String, String> model(AgentSessionApi session) {
        StagePlan plan = StagePlanningRail.load(session);
        StagePlan.Status target = switch (plan.getPhase()) {
            case BINDING -> StagePlan.Status.DRAFT;
            case READY -> StagePlan.Status.PENDING;
            case EXECUTING -> StagePlan.Status.RUNNING;
            default -> null;
        };
        StagePlan.Todo todo = target == null ? null : plan.getTodos().stream()
                .filter(item -> item.getStatus() == target).findFirst().orElse(null);
        return operation(plan, todo, "model_wait");
    }

    /**
     * 构建指定任务操作的脱敏展示属性。
     *
     * @param plan 当前规划
     * @param todo 当前任务，可为空
     * @param action 操作名称
     * @return 脱敏的展示属性
     */
    public static Map<String, String> operation(StagePlan plan, StagePlan.Todo todo, String action) {
        Map<String, String> attributes = new LinkedHashMap<>();
        attributes.put("agent_role", "main");
        attributes.put("plan_phase", plan.getPhase().name());
        attributes.put("plan_revision", String.valueOf(plan.getRevision()));
        attributes.put("task_count", String.valueOf(plan.getTodos().size()));
        attributes.put("action", action);
        if (todo != null) {
            attributes.put("todo_id", todo.getId());
            attributes.put("task_index", String.valueOf(plan.getTodos().indexOf(todo) + 1));
            // 只使用能力资产的名称；多候选或未知任务不从用户原文猜测展示标题。
            CandidateCard candidate = todo.getBinding() != null ? todo.getBinding()
                    : todo.getCandidates().size() == 1 ? todo.getCandidates().get(0) : null;
            if (candidate != null) {
                String name = displayName(candidate.name());
                if (!name.isBlank()) {
                    attributes.put("task_display_name", name);
                    attributes.put("candidate_name", name);
                }
                attributes.put("candidate_id", candidate.id());
            }
        }
        return Map.copyOf(attributes);
    }

    private static String displayName(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.replaceAll("[\\p{Cc}\\p{Cf}\\p{Z}\\s]+", " ").strip();
        int length = normalized.codePointCount(0, normalized.length());
        return length <= 48 ? normalized : normalized.substring(0, normalized.offsetByCodePoints(0, 48)) + "…";
    }
}
