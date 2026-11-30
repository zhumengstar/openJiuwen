/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.planning.condition;

import com.openjiuwen.core.session.AgentSessionApi;

/**
 * 业务可替换的只读条件判断 SPI，不得调用业务执行工具、修改规划或将用户确认当作结果事实。
 * 实现应有明确超时；无法判断时返回 NEEDS_CLARIFICATION，不得退化为无条件执行。
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface ConditionEvaluator {
    /**
     * 仅使用请求中显式依赖的实际结果判断条件。
     *
     * @param request 冻结任务及依赖结果
     * @param session 当前执行会话
     * @return 非空判断；信息不足时返回 NEEDS_CLARIFICATION
     */
    ConditionDecision evaluate(ConditionEvaluationRequest request, AgentSessionApi session);
}
