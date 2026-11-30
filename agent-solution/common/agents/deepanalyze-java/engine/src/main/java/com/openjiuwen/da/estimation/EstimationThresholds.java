/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.estimation;

/**
 * 复杂度估算档位阈值（宿主配置面可覆盖）。
 *
 * @param scoreMedium 总分达到该值进入中等档
 * @param scoreComplex 总分达到该值进入复杂档
 * @since 0.1.1
 */
public record EstimationThresholds(int scoreMedium, int scoreComplex) {

    /**
     * 默认阈值（2/4）。
     */
    public static final EstimationThresholds DEFAULT = new EstimationThresholds(2, 4);

    /**
     * 构造档位阈值。
     *
     * @param scoreMedium 中等档阈值（必须大于 0 且小于 scoreComplex）
     * @param scoreComplex 复杂档阈值（必须大于 scoreMedium）
     */
    public EstimationThresholds {
        if (scoreMedium <= 0 || scoreComplex <= scoreMedium) {
            throw new IllegalArgumentException("thresholds invalid: require 0 < scoreMedium < scoreComplex, got "
                    + scoreMedium + "/" + scoreComplex);
        }
    }
}
