/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction.narration;

import java.util.Optional;

/**
 * 业务局部话术覆盖 SPI。返回 empty 时继续使用基座默认话术，因此只需声明需要调整的阶段或场景。
 * 实现必须是本地、快速且无副作用的，不得参与业务执行或状态判断。
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface ProgressNarrationOverride {
    /**
     * 选择需要覆盖的本次进度话术。
     *
     * @param context 脱敏的执行上下文
     * @return 本次覆盖话术；不覆盖时返回 empty
     */
    Optional<NarrationPlan> resolve(NarrationContext context);
}
