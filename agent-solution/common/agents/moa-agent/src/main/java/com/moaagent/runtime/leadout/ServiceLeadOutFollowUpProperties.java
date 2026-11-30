/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.leadout;

import com.moaagent.agent.leadout.followup.ServiceLeadOutFollowUpCoordinator;

import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties("moa.service-lead-out.follow-up")
public record ServiceLeadOutFollowUpProperties(@DefaultValue("true") boolean enabled,
        @DefaultValue("5m") Duration ttl) {
    public ServiceLeadOutFollowUpProperties {
        new ServiceLeadOutFollowUpCoordinator.Settings(enabled, ttl);
    }
}
