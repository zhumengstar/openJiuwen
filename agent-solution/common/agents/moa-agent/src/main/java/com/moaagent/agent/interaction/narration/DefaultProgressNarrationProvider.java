/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction.narration;

import java.time.Duration;
import java.util.List;

/**
 * 基座默认的中性进度话术。业务可通过 ProgressNarrationOverride 局部替换，或直接提供
 * ProgressNarrationProvider 完全接管文案选择。
 *
 * @since 0.1.0
 */
public final class DefaultProgressNarrationProvider implements ProgressNarrationProvider {
    private static final Duration DISPLAY_BUDGET = Duration.ofSeconds(15);

    private final List<ProgressNarrationOverride> overrides;

    public DefaultProgressNarrationProvider(List<ProgressNarrationOverride> overrides) {
        this.overrides = List.copyOf(overrides);
    }

    @Override
    public java.util.Optional<NarrationPlan> resolve(NarrationContext context) {
        for (ProgressNarrationOverride override : overrides) {
            try {
                java.util.Optional<NarrationPlan> plan = override.resolve(context);
                if (plan != null && plan.isPresent()) {
                    return plan;
                }
            } catch (IllegalArgumentException | IllegalStateException ignored) {
                // 单个业务覆盖异常时继续使用下一个覆盖或基座默认话术。
            }
        }
        if (context.stage() == NarrationStage.SERVICE_LEAD_OUT) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(NarrationPlan.sentences(List.of(defaultSentence(context)), DISPLAY_BUDGET, 0));
    }

    private static String defaultSentence(NarrationContext context) {
        return switch (context.stage()) {
            case ROUTING_ANALYSIS -> "正在理解您的需求。";
            case ROUTING_ARBITRATION -> "正在核对相关服务。";
            case CAPABILITY_DISCOVERY -> "正在匹配可办理的服务。";
            case TASK_BINDING -> "正在匹配当前任务的服务。";
            case TASK_DISPATCH -> "正在办理当前任务。";
            case TASK_RESUME -> "正在继续处理当前任务。";
            case CONDITION_EVALUATE -> "正在核对执行条件。";
            case SCRIPT_BEFORE -> "正在核对操作前置条件。";
            case SCRIPT_RESULT -> "正在处理当前操作。";
            case MODEL_SKILL -> "正在处理您的办理需求。";
            case SERVICE_LEAD_OUT -> "正在查看可供您选择的后续服务。";
            case SKILL_PROGRESS -> skillSentence(context);
            case MODEL_MAIN -> modelSentence(context);
        };
    }

    private static String modelSentence(NarrationContext context) {
        return switch (context.attributes().getOrDefault("plan_phase", "")) {
            case "EMPTY" -> "正在梳理您的办理步骤。";
            case "BINDING" -> "正在整理当前任务。";
            case "BOUND" -> "正在核对任务顺序与办理要求。";
            case "READY" -> "正在准备下一项任务。";
            default -> "正在处理您的请求。";
        };
    }

    private static String skillSentence(NarrationContext context) {
        if ("prepare".equals(context.attributes().get("action"))) {
            String task = context.attributes().get("task_display_name");
            return task == null || task.isBlank() ? "正在为您准备办理。" : "正在为您准备「" + task + "」的办理。";
        }
        return "正在继续为您办理。";
    }
}
