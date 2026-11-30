/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.handoff.config;

import com.openjiuwen.service.adapters.versatile.agentfw.VersatileAgentHandler;
import com.openjiuwen.service.adapters.versatile.autoconfigure.VersatileProperties;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 当 handoff.enabled=false 时注册基线 VersatileAgentHandler，确保运行时
 * 有可用的 AgentHandler bean（"普通 Versatile 兼容" 回归场景）。
 *
 * <p>handoff.enabled=true 时 ControllerHandoffHandlerAutoConfiguration 注册
 * ControllerHandoffAgentHandler；本配置仅在 handoff.enabled=false 时生效。
 *
 * @since 2026-08-25
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "openjiuwen.service.versatile.handoff", name = "enabled",
        havingValue = "false")
@EnableConfigurationProperties(VersatileProperties.class)
public class HandoffDisabledVersatileConfiguration {
    private static final Logger log =
            LoggerFactory.getLogger(HandoffDisabledVersatileConfiguration.class);

    /**
     * 注册 baseline VersatileAgentHandler（handoff 关闭时的普通 Versatile 兼容）。
     *
     * @param properties
     *            Versatile 运行时属性
     * @return 基线 AgentHandler bean
     */
    @Bean
    @ConditionalOnMissingBean(AgentHandler.class)
    public AgentHandler baselineVersatileAgentHandler(VersatileProperties properties) {
        log.info("[HandoffDisabled] Registering baseline VersatileAgentHandler: "
                + "urlTemplate={}, resultNodeName={}",
                properties.getUrlTemplate(), properties.getResultNodeName());
        return new VersatileAgentHandler(properties);
    }
}