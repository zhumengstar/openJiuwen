/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.ext.skill;

/**
 * Optional handler contract for transports that can reject before accepting a skill task.
 *
 * @since 2026-10-23
 */
public interface SkillInvocationReadiness {
    /**
     * Throws a retryable AgentExecutionException with code SKILLS_NOT_READY if unavailable.
     */
    void requireSkillsReady();
}
