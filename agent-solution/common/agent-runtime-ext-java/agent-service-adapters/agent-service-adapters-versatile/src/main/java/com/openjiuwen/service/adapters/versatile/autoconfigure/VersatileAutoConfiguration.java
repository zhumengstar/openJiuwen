/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.autoconfigure;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * Auto-configuration for the Versatile service adapter.
 *
 * <p>Backfills the service-level agent id
 * ({@code openjiuwen.service.agent-id}) into {@link VersatileProperties#setAgentId}
 * when it is not configured under the versatile prefix — the
 * {@code conversation-id-prefix-agent-id} rewrite uses the same agent identity
 * the service registers with, so deployments configure it once.
 *
 * @since 2026-06-30
 */
@AutoConfiguration
@EnableConfigurationProperties(VersatileProperties.class)
public class VersatileAutoConfiguration implements InitializingBean {
    private final VersatileProperties properties;
    private final String agentId;

    public VersatileAutoConfiguration(VersatileProperties properties,
            @Value("${openjiuwen.service.agent-id:}") String agentId) {
        this.properties = properties;
        this.agentId = agentId;
    }

    @Override
    public void afterPropertiesSet() {
        if (isBlank(properties.getAgentId()) && !isBlank(agentId)) {
            properties.setAgentId(agentId);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
