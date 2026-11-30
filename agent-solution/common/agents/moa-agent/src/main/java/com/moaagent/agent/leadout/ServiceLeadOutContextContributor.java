/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import java.util.Map;

/**
 * ServiceLeadOutContextContributor
 *
 * @since 2026-10-06
 */
@FunctionalInterface
public interface ServiceLeadOutContextContributor {
    /**
     * contribute
     *
     * @param context context
     * @return {@code Map<String,Object>}
     */
    Map<String, Object> contribute(ServiceLeadOutContext context);
}
