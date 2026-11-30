/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.leadout.CompositeServiceLeadOutResolver;
import com.moaagent.agent.leadout.ServiceLeadOutContextContributor;
import com.moaagent.agent.leadout.ServiceLeadOutResolver;
import com.moaagent.agent.leadout.skill.SkillServiceLeadOutResolver;
import com.moaagent.runtime.leadout.ServiceLeadOutConfiguration;
import com.moaagent.runtime.leadout.ServiceLeadOutProperties;
import com.moaagent.runtime.skill.NativeSkillProperties;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.util.Optional;

/**
 * ServiceLeadOutConfigurationTest
 *
 * @since 2026-10-06
 */
class ServiceLeadOutConfigurationTest {
    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path resources;

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ServiceLeadOutConfiguration.class));

    @Test
    void disabledSkillDoesNotRequireModelSandboxOrAssets() {
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(ServiceLeadOutResolver.class)
                    .doesNotHaveBean(SkillServiceLeadOutResolver.class);
            assertThat(context.getBean(ServiceLeadOutResolver.class))
                    .isInstanceOf(CompositeServiceLeadOutResolver.class);
            assertThat(context.getBean(ServiceLeadOutProperties.class).rules()).isEmpty();
        });
    }

    @Test
    void businessBeanReplacesWholePipelineWithoutNameOrPrimary() {
        ServiceLeadOutResolver business = context -> Optional.empty();
        runner.withPropertyValues("moa.service-lead-out.skill-enabled=true")
                .withBean("businessResolver", ServiceLeadOutResolver.class, () -> business)
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(ServiceLeadOutResolver.class)
                            .doesNotHaveBean(SkillServiceLeadOutResolver.class);
                    assertThat(context.getBean(ServiceLeadOutResolver.class)).isSameAs(business);
                    assertThat(context).hasSingleBean(ServiceLeadOutContextContributor.class);
                });
    }

    @Test
    void skillWorkerDoesNotCompeteWithBusinessResolverBeanType() {
        runner.withBean(SkillServiceLeadOutResolver.class,
                () -> org.mockito.Mockito.mock(SkillServiceLeadOutResolver.class))
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(ServiceLeadOutResolver.class));
    }

    @Test
    void loadsExternalRulesAndFailsFastForMissingResource() throws Exception {
        var file = resources.resolve("rules.yml");
        java.nio.file.Files.writeString(file, """
                rules:
                  - completed-capability-id: cap.done
                    items:
                      - capability-id: cap.next
                        hint: follow-up
                """);
        var loaded = com.moaagent.runtime.leadout.ServiceLeadOutRuleResource.load(file.toUri().toString(),
                new org.springframework.core.io.DefaultResourceLoader());
        assertThat(loaded).hasSize(1);
        assertThat(loaded.get(0).items().get(0).capabilityId()).isEqualTo("cap.next");
        runner.withPropertyValues("moa.service-lead-out.rules-resource=" + file.toUri())
                .run(context -> assertThat(context).hasNotFailed());
        runner.withPropertyValues("moa.service-lead-out.rules-resource=file:missing-lead-out.yml")
                .run(context -> assertThat(context).hasFailed());
        assertThatThrownBy(() -> com.moaagent.runtime.leadout.ServiceLeadOutRuleResource
                .load("https://example.com/rules",
                new org.springframework.core.io.DefaultResourceLoader())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void businessProvidersReplaceDefaultsWithoutBeanNamesOrPrimary() {
        ServiceLeadOutContextContributor contributor = context -> java.util.Map.of("channel", "test");
        var text = new com.moaagent.agent.leadout.ServiceLeadOutTextProvider() { };
        runner.withBean("businessContext", ServiceLeadOutContextContributor.class, () -> contributor)
                .withBean("businessText", com.moaagent.agent.leadout.ServiceLeadOutTextProvider.class, () -> text)
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(ServiceLeadOutContextContributor.class)
                            .hasSingleBean(com.moaagent.agent.leadout.ServiceLeadOutTextProvider.class);
                    assertThat(context.getBean(ServiceLeadOutContextContributor.class)).isSameAs(contributor);
                    assertThat(context.getBean(com.moaagent.agent.leadout.ServiceLeadOutTextProvider.class))
                            .isSameAs(text);
                });
    }

    @Test
    void bindsMultipleSkillsAndRejectsMixedConfiguration() {
        new ApplicationContextRunner().withUserConfiguration(SkillPropertiesHost.class)
                .withPropertyValues("moa.skill-agent.definitions.first.root=assets/first",
                        "moa.skill-agent.definitions.first.entry=entry",
                        "moa.skill-agent.definitions.second.root=assets/second",
                        "moa.skill-agent.definitions.second.entry=entry")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var properties = context.getBean(NativeSkillProperties.class);
                    assertThat(properties.effectiveDefinitions()).containsOnlyKeys("first", "second");
                    assertThat(properties.effectiveDefinitions().get("first").maxIterations()).isEqualTo(100);
                    var mixed = new NativeSkillProperties("skill-agent", "workspace", "legacy", "entry", 100, 30,
                            java.util.Map.of(), "default", properties.definitions());
                    assertThatThrownBy(mixed::effectiveDefinitions).isInstanceOf(IllegalArgumentException.class);
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(NativeSkillProperties.class)
    static class SkillPropertiesHost { }
}
