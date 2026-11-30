/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.leadout;

import com.moaagent.agent.leadout.CompositeServiceLeadOutResolver;
import com.moaagent.agent.leadout.DefaultServiceLeadOutResolver;
import com.moaagent.agent.leadout.RuleServiceLeadOutResolver;
import com.moaagent.agent.leadout.ServiceLeadOutContextContributor;
import com.moaagent.agent.leadout.ServiceLeadOutResolver;
import com.moaagent.agent.leadout.ServiceLeadOutTextProvider;
import com.moaagent.agent.leadout.skill.LeadOutModelContext;
import com.moaagent.agent.leadout.skill.ServiceLeadOutInputProvider;
import com.moaagent.agent.leadout.skill.SkillServiceLeadOutResolver;
import com.moaagent.agent.skill.SkillAssets;
import com.moaagent.runtime.orchestration.MoaModelFactory;
import com.moaagent.runtime.orchestration.MoaProperties;
import com.moaagent.runtime.orchestration.MoaRuntimeAutoConfiguration;
import com.openjiuwen.service.app.config.llm.LlmConfigResolver;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ResourceLoader;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Map;

/**
 * ServiceLeadOutConfiguration
 *
 * @since 2026-10-06
 */
@AutoConfiguration(before = MoaRuntimeAutoConfiguration.class)
@EnableConfigurationProperties({ServiceLeadOutProperties.class, ServiceLeadOutFollowUpProperties.class,
        MoaProperties.class})
public class ServiceLeadOutConfiguration {
    @Bean
    @ConditionalOnMissingBean(ServiceLeadOutTextProvider.class)
    ServiceLeadOutTextProvider moaLeadOutTextProvider() {
        return new ServiceLeadOutTextProvider() { };
    }

    @Bean
    @ConditionalOnMissingBean(ServiceLeadOutContextContributor.class)
    ServiceLeadOutContextContributor moaLeadOutContextContributor() {
        return context -> Map.of();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean({ServiceLeadOutResolver.class, SkillServiceLeadOutResolver.class})
    @ConditionalOnProperty(name = "moa.service-lead-out.skill-enabled", havingValue = "true")
    SkillServiceLeadOutResolver moaLeadOutSkill(ServiceLeadOutProperties properties, MoaProperties moa,
            LlmConfigResolver resolver, ServiceLeadOutContextContributor contributor,
            ObjectProvider<ServiceLeadOutInputProvider> inputProvider) throws IOException {
        var businessInput = inputProvider.getIfAvailable();
        return new SkillServiceLeadOutResolver(MoaModelFactory.buildModel(
                MoaModelFactory.resolveLlmConfig(resolver, moa), moa.effectiveLlmHeaders(), false),
                new SkillAssets(properties.root(), properties.entry()),
                businessInput == null
                        ? new LeadOutModelContext(properties.metadataKeys(), properties.resultFields(), contributor,
                                properties.maxInputCharacters(), properties.policy())
                        : new LeadOutModelContext(businessInput, properties.maxInputCharacters()),
                new SkillServiceLeadOutResolver.Settings(properties.agentId(), properties.workspace(),
                        properties.maxIterations(), properties.timeout(), properties.concurrency()),
                moa.prompt("service-lead-out"));
    }

    @Bean
    @ConditionalOnMissingBean(ServiceLeadOutResolver.class)
    ServiceLeadOutResolver moaServiceLeadOutResolver(ServiceLeadOutProperties properties,
            ObjectProvider<SkillServiceLeadOutResolver> skill, ResourceLoader resources) {
        var resolvers = new ArrayList<ServiceLeadOutResolver>();
        resolvers.add(new DefaultServiceLeadOutResolver());
        skill.ifAvailable(service -> resolvers.add(service::resolve));
        var rules = new ArrayList<>(ServiceLeadOutRuleResource.load(properties.rulesResource(), resources));
        rules.addAll(properties.rules());
        resolvers.add(new RuleServiceLeadOutResolver(rules));
        return new CompositeServiceLeadOutResolver(resolvers, properties.policy());
    }
}
