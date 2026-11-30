/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.selection;

import com.moaagent.agent.interaction.CandidateSelection;
import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.planning.StagePlanningRail;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.rails.interrupt.AskUserRail.AskUserRequest;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 维护快路径的候选选择状态，避免为单任务消歧启动完整规划。
 *
 * @since 0.1.0
 */
public final class FastCandidateSelection {
    /**
     * 快路径候选选择工具名称。
     */
    public static final String TOOL = "moa_fast_select";

    private FastCandidateSelection() {
    }

    /**
     * 创建快路径候选选择工具定义。
     *
     * @return 创建快路径候选选择工具定义
     */
    public static LocalFunction tool() {
        return new LocalFunction(ToolCard.builder().name(TOOL).description("仅供运行时恢复单任务候选选择")
                .inputParams(Map.of("type", "object", "properties", Map.of())).build(), inputs -> {
                    throw new IllegalStateException("禁止由模型直接调用快路径选择工具");
                });
    }

    /**
     * 生成候选选择中断，不调用规划模型。
     *
     * @param session 当前请求所属会话
     * @return 生成候选选择中断，不调用规划模型
     */
    public static AskUserRequest start(AgentSessionApi session) {
        return start(session, 2, 3);
    }

    /**
     * startHandoff
     *
     * @param session session
     * @return AskUserRequest
     */
    public static AskUserRequest startHandoff(AgentSessionApi session) {
        return start(session, 1, 32);
    }

    private static AskUserRequest start(AgentSessionApi session, int minimum, int maximum) {
        StagePlan plan = StagePlanningRail.load(session);
        if (plan.getPhase() != StagePlan.Phase.EMPTY || plan.getRecalled().size() < minimum || plan.getRecalled().size()
                > maximum) {
            throw new IllegalStateException("候选选择仅接受新请求且数量必须在 " + minimum + " 到 " + maximum + " 之间");
        }
        plan.setPhase(StagePlan.Phase.SELECTING);
        plan.setPendingCall("moa-choice-" + UUID.randomUUID());
        plan.setPendingTool(TOOL);
        StagePlanningRail.save(session, plan);
        return question(plan);
    }

    /**
     * 生成包含编号、名称和业务描述的候选选择问题。
     *
     * @param plan 当前请求的任务规划
     * @return 生成包含编号、名称和业务描述的候选选择问题
     */
    public static AskUserRequest question(StagePlan plan) {
        List<Map<String, Object>> options = CandidateSelection.options(plan.getRecalled());
        String title = "为请求「" + plan.getRequest() + "」选择业务（回复编号或完整名称；选定后交由对应服务办理）：";
        AskUserRequest request = new AskUserRequest();
        request.setMessage(title + "\n\n" + options.stream().map(option -> option.get("label")
                + "\n   说明：" + option.get("description")).collect(Collectors.joining("\n\n")));
        request.setQuestions(List.of(Map.of("question", title, "options", options)));
        request.getExtraFields().putAll(Map.of("stage_kind", "fast_candidate_selection"));
        request.setPayloadSchema(Map.of("type", "object", "properties", Map.of("answer", Map.of("type", "string"))));
        request.putExtraField("interrupt_id", plan.getPendingCall());
        return request;
    }
}
