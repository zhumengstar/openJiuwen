/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.customizerverify;

import com.openjiuwen.agents.toolguardrail.ToolGuardrailPriorities;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.ext.extension.AgentInstanceCustomizer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;

/**
 * External customizers selected by {@code verify.customizer.mode}.
 *
 * <ul>
 * <li>{@code canary} (default): installs one canary rail; used for the healthy hosted A2A path.</li>
 * <li>{@code fail}: first customizer throws, second one records whether it was reached;
 *     used to verify fail-stop plus hosted startup failure.</li>
 * <li>{@code reserved}: installs a rail inside the guardrail reserved band; the request must fail
 *     at the guardrail install point instead of degrading to no guardrail.</li>
 * </ul>
 *
 * @since 0.1.2
 */
@Configuration(proxyBeanMethods = false)
public class ExternalInstanceCustomizers {
    /** Canary printed when the external rail fires inside the real execution chain. */
    public static final String CANARY = "VERIFY_EXTERNAL_RAIL_CANARY";

    /** Marker printed just before the failing customizer throws. */
    public static final String FAIL_MARKER = "VERIFY_FAILING_CUSTOMIZER";

    /** Marker that must never appear; printed only if a customizer after the failure is reached. */
    public static final String AFTER_FAILURE_MARKER = "VERIFY_AFTER_FAILURE_CUSTOMIZER";

    /** Marker printed when the reserved-band rail is installed. */
    public static final String RESERVED_MARKER = "VERIFY_RESERVED_RAIL_INSTALLED";

    private static final Logger LOG = LoggerFactory.getLogger(ExternalInstanceCustomizers.class);

    @Bean
    @ConditionalOnProperty(prefix = "verify.customizer", name = "mode", havingValue = "canary")
    AgentInstanceCustomizer canaryCustomizer() {
        return (agentId, actualAgent) -> {
            if (!(actualAgent instanceof DeepAgent deepAgent)) {
                return;
            }
            String instance = deepAgent.getCard().getId();
            deepAgent.getAgent().registerRail(new AgentRail() {
                @Override
                public void beforeInvoke(AgentCallbackContext ctx) {
                    LOG.info("{} fired agentId={} instance={}", CANARY, agentId, instance);
                }
            });
            LOG.info("VERIFY_CUSTOMIZER installed agentId={} instance={}", agentId, instance);
        };
    }

    @Bean
    @Order(1)
    @ConditionalOnProperty(prefix = "verify.customizer", name = "mode", havingValue = "fail")
    AgentInstanceCustomizer failingCustomizer() {
        return (agentId, actualAgent) -> {
            LOG.error("{} about to throw agentId={}", FAIL_MARKER, agentId);
            throw new IllegalStateException(FAIL_MARKER + " agentId=" + agentId);
        };
    }

    @Bean
    @Order(2)
    @ConditionalOnProperty(prefix = "verify.customizer", name = "mode", havingValue = "fail")
    AgentInstanceCustomizer afterFailureCustomizer() {
        return (agentId, actualAgent) -> LOG.error("{} called agentId={} (UNEXPECTED)",
                AFTER_FAILURE_MARKER, agentId);
    }

    @Bean
    @ConditionalOnProperty(prefix = "verify.customizer", name = "mode", havingValue = "reserved")
    AgentInstanceCustomizer reservedRailCustomizer() {
        return (agentId, actualAgent) -> {
            if (!(actualAgent instanceof DeepAgent deepAgent)) {
                return;
            }
            AgentRail rail = new AgentRail() {
            };
            rail.setPriority(ToolGuardrailPriorities.RESERVED_FLOOR);
            deepAgent.getAgent().registerRail(rail);
            LOG.info("{} agentId={} priority={} deepAgentRegisteredRails={}", RESERVED_MARKER, agentId,
                    ToolGuardrailPriorities.RESERVED_FLOOR, deepAgent.getRegisteredRails().size());
        };
    }
}
