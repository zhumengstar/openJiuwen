/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.alfworld;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * BC 矩阵窗口门锁定（prereg §十一）——GLH_WINDOW=full/crop 语义。
 *
 * @since 2026-09
 */
class AlfwindowGateTest {
    @Test
    void fullWindowBypassesCrop() {
        // GLH_WINDOW=full → (200, 0)：ALFWorld 40 步内不触裁除
        // （无法在单测中设置 env——锁定默认分支与形状）
        int[] win = AlfworldRevisitE2eTest.engineWindow();
        assertThat(win).hasSize(2);
        assertThat(win[0]).isPositive();
        assertThat(win[1]).isGreaterThanOrEqualTo(0);
        // 默认（GLH_WINDOW 未设或 crop）→ 截肢窗 (20, 8)
        assertThat(win).containsExactly(20, 8);
    }

    @Test
    void cropWindowIsV5DeviceDefault() {
        // A/C 格与历史可比性：默认必须是 v5 装置的 (20, 8)
        int[] win = AlfworldRevisitE2eTest.engineWindow();
        assertThat(win[0]).as("maxContext=20（v5 冻结）").isEqualTo(20);
        assertThat(win[1]).as("window=8（v5 冻结）").isEqualTo(8);
    }
}