/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout.skill;

import com.moaagent.agent.leadout.ServiceLeadOutContext;

import java.util.Map;

/**
 * Supplies the complete, business-owned input contract for a lead-out Skill.
 *
 * @since 2026-10-06
 */
@FunctionalInterface
public interface ServiceLeadOutInputProvider {
    /**
     * input
     *
     * @param context context
     * @return {@code Map<String,Object>}
     */
    Map<String, Object> input(ServiceLeadOutContext context);
}
