/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.leadout.ServiceLeadOutCoordinator;
import com.moaagent.agent.leadout.ServiceLeadOutResolver;
import com.moaagent.agent.leadout.skill.SkillServiceLeadOutResolver;
import com.moaagent.runtime.leadout.ServiceLeadOutConfiguration;
import com.moaagent.runtime.leadout.ServiceLeadOutProperties;
import com.moaagent.support.ApplicationTestProperties;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * ServiceLeadOutPropertiesTest
 *
 * @since 2026-10-06
 */
class ServiceLeadOutPropertiesTest {
    @Test
    void applicationDeclaresNeutralDefaultsWithoutBusinessAssets() {
        var environment = ApplicationTestProperties.environment();
        for (String key : List.of("delivery", "skill-enabled", "agent-id", "workspace", "root", "entry",
                "max-iterations", "timeout", "concurrency", "max-input-characters", "metadata-keys",
                "result-fields", "rules-resource", "rules")) {
            assertThat(environment.containsProperty("moa.service-lead-out." + key)).as(key).isTrue();
        }
        var properties = Binder.get(environment).bind("moa.service-lead-out", ServiceLeadOutProperties.class).get();
        assertThat(properties.skillEnabled()).isFalse();
        assertThat(properties.delivery()).isEqualTo(ServiceLeadOutCoordinator.Delivery.FRONTEND);
        assertThat(properties.agentId()).isEqualTo("lead-out-agent");
        assertThat(properties.workspace()).isEqualTo("lead-out-workspace");
        assertThat(properties.root()).isEmpty();
        assertThat(properties.entry()).isEmpty();
        assertThat(properties.rulesResource()).isEmpty();
        assertThat(properties.maxIterations()).isEqualTo(6);
        assertThat(properties.timeout()).isEqualTo(Duration.ofSeconds(8));
        assertThat(properties.concurrency()).isEqualTo(2);
        assertThat(properties.maxInputCharacters()).isEqualTo(64000);
        assertThat(properties.metadataKeys()).isEmpty();
        assertThat(properties.resultFields()).isEmpty();
        assertThat(properties.rules()).isEmpty();
    }

    @Test
    void deploymentCanOverrideFrameworkSettingsAndSupplyBusinessResources() {
        var environment = ApplicationTestProperties.environment();
        environment.getPropertySources().addFirst(new MapPropertySource("deployment", Map.ofEntries(
                Map.entry("MOA_SERVICE_LEAD_OUT_SKILL_ENABLED", "true"),
                Map.entry("MOA_SERVICE_LEAD_OUT_DELIVERY", "RESPONSE_METADATA"),
                Map.entry("MOA_SERVICE_LEAD_OUT_AGENT_ID", "business-advice"),
                Map.entry("MOA_SERVICE_LEAD_OUT_WORKSPACE", "target/business-advice"),
                Map.entry("MOA_SERVICE_LEAD_OUT_SKILL_ROOT", "assets/advice"),
                Map.entry("MOA_SERVICE_LEAD_OUT_SKILL_ENTRY", "entry"),
                Map.entry("MOA_SERVICE_LEAD_OUT_MAX_ITERATIONS", "8"),
                Map.entry("MOA_SERVICE_LEAD_OUT_TIMEOUT", "12s"),
                Map.entry("MOA_SERVICE_LEAD_OUT_CONCURRENCY", "3"),
                Map.entry("MOA_SERVICE_LEAD_OUT_MAX_INPUT_CHARACTERS", "32000"),
                Map.entry("MOA_SERVICE_LEAD_OUT_RULES_RESOURCE", "classpath:business/rules.yml"),
                Map.entry("moa.service-lead-out.metadata-keys[0]", "body.channel"),
                Map.entry("moa.service-lead-out.result-fields[0]", "data.status"))));
        var properties = Binder.get(environment).bind("moa.service-lead-out", ServiceLeadOutProperties.class).get();
        assertThat(properties.skillEnabled()).isTrue();
        assertThat(properties.delivery()).isEqualTo(ServiceLeadOutCoordinator.Delivery.RESPONSE_METADATA);
        assertThat(properties.agentId()).isEqualTo("business-advice");
        assertThat(properties.workspace()).isEqualTo("target/business-advice");
        assertThat(properties.root()).isEqualTo("assets/advice");
        assertThat(properties.entry()).isEqualTo("entry");
        assertThat(properties.maxIterations()).isEqualTo(8);
        assertThat(properties.timeout()).isEqualTo(Duration.ofSeconds(12));
        assertThat(properties.concurrency()).isEqualTo(3);
        assertThat(properties.maxInputCharacters()).isEqualTo(32000);
        assertThat(properties.rulesResource()).isEqualTo("classpath:business/rules.yml");
        assertThat(properties.metadataKeys()).containsExactly("body.channel");
        assertThat(properties.resultFields()).containsExactly("data.status");
    }

    @Test
    void applicationDefaultsAssembleWithoutModelSandboxOrSkillAssets() {
        new ApplicationContextRunner().withInitializer(context ->
                context.setEnvironment(ApplicationTestProperties.environment()))
                .withConfiguration(AutoConfigurations.of(ServiceLeadOutConfiguration.class))
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(ServiceLeadOutResolver.class)
                        .doesNotHaveBean(SkillServiceLeadOutResolver.class));
    }
}
