/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.controller.handoff.autoconfigure;

import com.openjiuwen.service.adapters.versatile.controller.handoff.ForwardContextIdRemoteAgentCaller;
import com.openjiuwen.service.adapters.versatile.controller.handoff.gateway.A2AGatewayCardResolver;
import com.openjiuwen.service.adapters.versatile.controller.handoff.gateway.A2AGatewayRemoteAgentCaller;
import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCardResolver;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Auto-configuration that activates the A2A gateway routing mode when
 * {@code openjiuwen.service.a2a-gateway.enabled=true}: outbound handoff calls
 * route through {@code base-url + json-rpc-path}
 * ({@code POST http://{gateway-host}:8080/a2a/{agentName}}) instead of the
 * per-agent direct URLs registered via
 * {@code openjiuwen.service.a2a.remote-agents}.
 *
 * <p>Declared to load <em>before</em> both {@link A2AAutoConfiguration} (so
 * the gateway beans win the {@code @ConditionalOnMissingBean} slot over the
 * runtime's {@code Default*} beans) and
 * {@link ControllerHandoffHandlerAutoConfiguration} (so the gateway caller
 * claims the {@code RemoteAgentCaller} slot before the handoff forward
 * caller — same order-sensitive pattern as the example deployment module;
 * ordering is load-bearing).
 *
 * <p>When {@code openjiuwen.service.versatile.handoff.forward.context-id-prefix-target}
 * is {@code true}, the gateway caller is registered wrapped in
 * {@link ForwardContextIdRemoteAgentCaller} so outbound contextId rewrite
 * ({@code <目标agentId>-<原contextId>}) keeps applying in gateway mode; the
 * handoff configuration's own forward caller then backs off via
 * {@code @ConditionalOnMissingBean} instead of double-registering.
 *
 * <p>When the property is {@code false} or absent, the runtime core module's
 * {@code DefaultRemoteAgentCaller} / {@code DefaultCardResolver} beans remain
 * active for non-gateway deployments.
 *
 * @since 0.1.0
 */
@AutoConfiguration(before = {A2AAutoConfiguration.class, ControllerHandoffHandlerAutoConfiguration.class})
@ConditionalOnProperty(prefix = "openjiuwen.service.a2a-gateway", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(A2AGatewayProperties.class)
public class A2AGatewayAutoConfiguration {
    /**
     * Registers the gateway card resolver bean.
     *
     * @param properties the gateway properties
     * @return the gateway card resolver
     */
    @Bean
    @ConditionalOnMissingBean(RemoteAgentCardResolver.class)
    public A2AGatewayCardResolver a2aGatewayCardResolver(A2AGatewayProperties properties) {
        return new A2AGatewayCardResolver(properties);
    }

    /**
     * Registers the gateway caller bean, optionally decorated with the
     * contextId-prefix rewriter.
     *
     * @param properties the gateway properties
     * @param cardResolver the gateway card resolver (for URL construction)
     * @param contextIdPrefixTarget whether {@code forward.context-id-prefix-target}
     *         is enabled (decorates the caller with
     *         {@link ForwardContextIdRemoteAgentCaller})
     * @return the gateway remote caller (plain or contextId-prefix decorated)
     */
    @Bean
    @ConditionalOnMissingBean(RemoteAgentCaller.class)
    public RemoteAgentCaller a2aGatewayRemoteAgentCaller(A2AGatewayProperties properties,
            RemoteAgentCardResolver cardResolver,
            @Value("${openjiuwen.service.versatile.handoff.forward.context-id-prefix-target:false}")
            boolean contextIdPrefixTarget) {
        A2AGatewayRemoteAgentCaller gatewayCaller = new A2AGatewayRemoteAgentCaller(properties, cardResolver);
        return contextIdPrefixTarget ? new ForwardContextIdRemoteAgentCaller(gatewayCaller) : gatewayCaller;
    }
}
