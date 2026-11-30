/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.budget;

import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.runbudget.RunBudgetConfig;
import com.openjiuwen.core.singleagent.runbudget.RunBudgetRail;
import com.openjiuwen.da.config.DaProperties;

import java.util.Optional;

/**
 * 弹性轮次预算接线器（宿主侧唯一裁决点）。
 *
 * <p>门控规则集中在此：弹性预算开启且 max-iterations 未被显式设置时才生效
 * （显式 max-iterations 恒优先——存量硬截断语义不动，兼容性铁律；"显式"判定
 * 口径为配置面存在该键，含随包 application.yml 的基线演示值，启用弹性预算的
 * 部署须移除该显式配置）；0 值可选项一律视为"未声明"回落 core 推导口径；
 * 非法值接线期 fail-fast。生效时 DeepAgentConfig.maxIterations 须改写为
 * fallbackMaxIterations（硬上限+1，为最终回答预留一轮），硬截断退化为兜底。</p>
 *
 * <p>建议轮数只走配置面（core RunBudgetRail 按 Agent 配置消费，无按任务通道）；
 * 宿主复杂度估算器的按任务建议轮数仍以事件产出（观测面），不注入预算配置。</p>
 *
 * @since 0.1.4
 */
public final class DaRunBudgetWirer {
    private static final int HARD_LIMIT_FLOOR = 200;

    private DaRunBudgetWirer() {
    }

    /**
     * 按门控规则解析预算配置。
     *
     * @param properties DA 宿主配置
     * @param isMaxIterationsExplicit max-iterations 是否被显式设置（配置面存在该键）
     * @return 预算配置；弹性未开启或被显式 max-iterations 压制时为空
     */
    public static Optional<RunBudgetConfig> resolve(DaProperties properties, boolean isMaxIterationsExplicit) {
        DaProperties.TurnBudget budget = properties.getTurnBudget();
        if (!budget.isElasticEnabled() || isMaxIterationsExplicit) {
            return Optional.empty();
        }
        try {
            RunBudgetConfig.Builder builder = RunBudgetConfig.builder()
                    .turnEnabled(true)
                    .defaultGuaranteedRounds(budget.getDefaultGuaranteedRounds());
            if (budget.getSuggestedRounds() > 0) {
                builder.suggestedRounds(budget.getSuggestedRounds());
            }
            if (budget.getHardLimit() > 0) {
                builder.hardLimit(budget.getHardLimit());
            }
            if (budget.getFirstCheckpoint() > 0) {
                builder.firstCheckpoint(budget.getFirstCheckpoint());
            }
            return Optional.of(builder.build());
        } catch (IllegalArgumentException error) {
            throw new IllegalStateException(
                    "deepanalyze.turn-budget configuration is invalid: " + error.getMessage(), error);
        }
    }

    /**
     * 弹性生效时的兜底轮次包络（预算硬上限 + 1，预留一轮产出最终回答）。
     *
     * @param config 已解析的预算配置
     * @return DeepAgentConfig.maxIterations 应取值
     */
    public static int fallbackMaxIterations(RunBudgetConfig config) {
        return hardLimitMax(config) + 1;
    }

    /**
     * 在 Agent 上挂载预算 Rail（每 Agent 实例新建）。
     *
     * @param agent 目标 Agent
     * @param config 预算配置
     */
    public static void registerRail(ReActAgent agent, RunBudgetConfig config) {
        agent.registerRail(new RunBudgetRail(config)).toCompletableFuture().join();
    }

    private static int hardLimitMax(RunBudgetConfig config) {
        if (config.getHardLimit() != null) {
            return config.getHardLimit();
        }
        int guarantee = config.getSuggestedRounds() != null
                ? config.getSuggestedRounds() : config.getDefaultGuaranteedRounds();
        return Math.max(guarantee * 2, HARD_LIMIT_FLOOR);
    }
}
