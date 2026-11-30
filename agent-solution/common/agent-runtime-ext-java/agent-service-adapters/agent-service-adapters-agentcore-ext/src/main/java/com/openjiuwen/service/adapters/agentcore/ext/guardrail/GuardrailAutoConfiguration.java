/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import com.openjiuwen.agents.toolguardrail.ToolGuardrailOptions;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailAuditListener;
import com.openjiuwen.agents.toolguardrail.config.ToolGuardrailConfig;
import com.openjiuwen.agents.toolguardrail.rail.RiskHintResolver;
import com.openjiuwen.service.adapters.agentcore.ext.autoconfigure.AgentCoreExtAutoConfiguration;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Brings up the tool safety guardrail for any agent on this runtime.
 *
 * <p>The whole thing is gated on one property. Off means none of these beans exist and the guardrail
 * chain is never installed — the whitelist gate included, because the gate is one link of that chain
 * rather than a separate capability. A deployment that wants a whitelist without three-state
 * decisions expresses it in configuration (allow as the default action), not with a second switch.</p>
 *
 * <p>Every bean backs off when the host defines its own, which is how an agent replaces the audit
 * sink or the confirmation wording without touching this class.</p>
 *
 * @since 0.1.1
 */
@AutoConfiguration(after = AgentCoreExtAutoConfiguration.class)
@EnableConfigurationProperties(RuntimeGuardrailProperties.class)
@ConditionalOnProperty(prefix = "openjiuwen.service.guardrail", name = "enabled", havingValue = "true")
public class GuardrailAutoConfiguration {
    private static final Logger LOGGER = LoggerFactory.getLogger(GuardrailAutoConfiguration.class);

    /**
     * Builds the guardrail configuration from the bound properties.
     *
     * @param properties bound properties
     * @return guardrail configuration
     * @since 0.1.1
     */
    @Bean
    @ConditionalOnMissingBean
    public ToolGuardrailConfig toolGuardrailConfig(RuntimeGuardrailProperties properties) {
        return RuntimeGuardrailConfigFactory.create(properties);
    }

    /**
     * Resolves the runtime identity stamped onto every audit record.
     *
     * @param carrier trace carrier when the trajectory chain is active
     * @return identity resolver
     * @since 0.1.1
     */
    @Bean
    @ConditionalOnMissingBean
    public GuardrailAuditIdentity guardrailAuditIdentity(ObjectProvider<TraceContextCarrier> carrier) {
        return new SessionGuardrailAuditIdentity(carrier.getIfAvailable());
    }

    /**
     * Default audit sink.
     *
     * @return sink writing to the runtime log channel
     * @since 0.1.1
     */
    @Bean
    @ConditionalOnMissingBean
    public GuardrailAuditSink guardrailAuditSink() {
        return new LoggingGuardrailAuditSink();
    }

    /**
     * Audit inbound point: enriches on the calling thread, delivers asynchronously.
     *
     * @param identity identity resolver
     * @param sink where records land
     * @return dispatcher, also the listener handed to the guardrail
     * @since 0.1.1
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public GuardrailAuditDispatcher guardrailAuditDispatcher(GuardrailAuditIdentity identity,
            GuardrailAuditSink sink) {
        return new GuardrailAuditDispatcher(identity, sink);
    }

    /**
     * Installer hung off the per-execution hook.
     *
     * @param config guardrail configuration
     * @param auditListener audit inbound point
     * @param riskHintResolver risk grading; the plugin's default is used when the host provides none
     * @return installer
     * @since 0.1.1
     */
    @Bean
    @ConditionalOnMissingBean
    public GuardrailDeepAgentInstaller guardrailDeepAgentInstaller(ToolGuardrailConfig config,
            GuardrailAuditListener auditListener, ObjectProvider<RiskHintResolver> riskHintResolver) {
        // Logged at startup, not at the first install: the deployment checklist reads the effective
        // configuration from the startup log. An allowed-tools count of 0 means the gate is unconstrained.
        LOGGER.info("Tool guardrail enabled: defaults={}, tools={}, rules={}, fileGuard={}, allowedTools={}",
                config.defaults(), config.tools().size(), config.rules().size(), config.fileGuard().size(),
                config.allowedTools().size());
        return new GuardrailDeepAgentInstaller(ToolGuardrailOptions.builder(config)
                .auditListener(auditListener).riskHintResolver(riskHintResolver.getIfAvailable()).build());
    }
}
