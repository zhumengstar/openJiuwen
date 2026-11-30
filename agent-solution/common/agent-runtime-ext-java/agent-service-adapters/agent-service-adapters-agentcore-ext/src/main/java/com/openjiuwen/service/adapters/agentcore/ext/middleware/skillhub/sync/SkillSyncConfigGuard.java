/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;

/**
 * Logs once at startup when polling is configured while {@code skillhub.enabled} is false, so the
 * resulting idle sync service is explainable.
 *
 * @since 2026-10-23
 */
@AutoConfiguration
@ConditionalOnProperty(
        prefix = "openjiuwen.service.middleware.skillhub.sync", name = "poll-enabled", havingValue = "true")
public class SkillSyncConfigGuard {
    /**
     * Checks the SkillHub enable flag and warns when polling is configured anyway.
     *
     * @param environment Spring environment carrying the middleware properties
     */
    public SkillSyncConfigGuard(Environment environment) {
        if (!environment.getProperty("openjiuwen.service.middleware.skillhub.enabled", Boolean.class, false)) {
            LoggerFactory.getLogger(SkillSyncConfigGuard.class)
                    .warn("SkillHub polling ignored" + " because" + " skillhub.enabled is false");
        }
    }
}
