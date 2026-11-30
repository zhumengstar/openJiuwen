/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.planning.condition;

/** 条件判断只决定执行分支，不授权或发起业务动作。 */
public record ConditionDecision(Action decision, String reason) {
    /** 可执行分支；无法判断时必须等待澄清。 */
    public enum Action {
        PROCEED, SKIP, NEEDS_CLARIFICATION
    }

    public ConditionDecision {
        if (decision == null || reason == null || reason.isBlank() || reason.length() > 2000) {
            throw new IllegalArgumentException("条件判断必须包含有效 decision 和非空 reason");
        }
    }

    /**
     * 创建不允许执行的条件判断。
     *
     * @param reason 无法可靠判断的原因
     * @return 需要澄清的决定
     */
    public static ConditionDecision blocked(String reason) {
        return new ConditionDecision(Action.NEEDS_CLARIFICATION, reason);
    }

    /**
     * 转换为前端兼容的三态结果。
     *
     * @return TRUE、FALSE 或 UNKNOWN
     */
    public String outcome() {
        return switch (decision) {
            case PROCEED -> "TRUE";
            case SKIP -> "FALSE";
            case NEEDS_CLARIFICATION -> "UNKNOWN";
        };
    }
}
