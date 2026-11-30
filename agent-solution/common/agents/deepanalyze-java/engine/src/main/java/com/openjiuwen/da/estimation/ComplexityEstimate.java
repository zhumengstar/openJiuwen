/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.estimation;

import java.util.Map;

/**
 * 复杂度估算结果。
 *
 * @param tier 档位（SIMPLE / MEDIUM / COMPLEX）
 * @param suggestedRounds 建议轮次（默认 15/30/60，宿主配置面可覆盖）
 * @param factors 打分因子明细（输入长度、关键词命中、句数），供事件载荷与排障
 * @since 0.1.1
 */
public record ComplexityEstimate(Tier tier, int suggestedRounds, Map<String, Integer> factors) {

    /**
     * 复杂度档位。
     *
     * @since 0.1.1
     */
    public enum Tier {
        /**
         * 简单任务。
         */
        SIMPLE,

        /**
         * 中等任务。
         */
        MEDIUM,

        /**
         * 复杂任务。
         */
        COMPLEX
    }
}
