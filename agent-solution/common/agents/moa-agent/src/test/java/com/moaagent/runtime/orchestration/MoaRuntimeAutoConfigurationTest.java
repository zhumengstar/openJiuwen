/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.moaagent.agent.discovery.CapabilityDiscovery;
import com.moaagent.runtime.skill.NativeSkillConfiguration;
import com.moaagent.agent.execution.ExecutionEngine;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.routing.IntentRouter;
import com.moaagent.support.ApplicationTestProperties;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.Map;

/**
 * 验证运行时组件拆分装配时保留既有依赖实例。
 *
 * @since 0.1.0
 */
class MoaRuntimeAutoConfigurationTest {
    @Test
    void renamedTypesKeepAutoConfigurationAndPropertyBindingContracts() {
        var configuration = MoaRuntimeAutoConfiguration.class.getAnnotation(AutoConfiguration.class);
        assertThat(configuration).isNotNull();
        assertThat(configuration.after()).contains(IntentCandidateConfiguration.class, NativeSkillConfiguration.class);
        assertThat(configuration.beforeName())
                .contains("com.openjiuwen.service.adapters.agentcore.autoconfigure.AgentCoreAdaptersAutoConfiguration");
        assertThat(MoaOrchestrationProperties.class.getAnnotation(ConfigurationProperties.class).prefix())
                .isEqualTo("moa.orchestration");
    }

    @Test
    void arbitrationTimeoutDefaultsToThirtySecondsAndAllowsOverride() {
        var environment = ApplicationTestProperties.environment();
        assertThat(Binder.get(environment).bind("moa.orchestration", MoaOrchestrationProperties.class)
                .get().arbitrationTimeout())
                .isEqualTo(Duration.ofSeconds(30));
        environment.getPropertySources().addFirst(new MapPropertySource("test-override",
                Map.of("MOA_ARBITRATION_TIMEOUT", "7s")));
        assertThat(Binder.get(environment).bind("moa.orchestration", MoaOrchestrationProperties.class)
                .get().arbitrationTimeout())
                .isEqualTo(Duration.ofSeconds(7));
    }

    @Test
    void routingFactoryUsesSuppliedRuntimeComponents() {
        var router = mock(IntentRouter.class);
        var discovery = mock(CapabilityDiscovery.class);
        var planning = mock(StagePlanningRail.class);
        var engine = mock(ExecutionEngine.class);
        var followUp = com.moaagent.agent.leadout.followup.ServiceLeadOutFollowUpCoordinator.disabled();
        var configuration = new MoaRuntimeAutoConfiguration(new com.openjiuwen.service.app.config.ServiceProperties(),
                new org.springframework.mock.env.MockEnvironment(),
                new org.springframework.beans.factory.support.DefaultListableBeanFactory()
                        .getBeanProvider(com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.class));
        var options = configuration.moaRoutingOptions(followUp,
                com.moaagent.agent.continuation.IntentSwitchPolicy.defaults(),
                com.moaagent.agent.continuation.UnmatchedIntentHandler.propagate());
        var routing = configuration.moaRouting(router, discovery, planning, engine, options);
        assertThat(ReflectionTestUtils.getField(routing, "followUp")).isSameAs(followUp);
        assertThat(ReflectionTestUtils.getField(routing, "router")).isSameAs(router);
        assertThat(ReflectionTestUtils.getField(routing, "discovery")).isSameAs(discovery);
        assertThat(ReflectionTestUtils.getField(routing, "planning")).isSameAs(planning);
        assertThat(ReflectionTestUtils.getField(routing, "engine")).isSameAs(engine);
    }
}
