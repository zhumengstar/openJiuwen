/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.CapabilityDiscovery;
import com.moaagent.agent.interaction.ConversationInteraction;
import com.moaagent.agent.interaction.ConversationInteractionListener;
import com.moaagent.agent.interaction.ConversationInteractionPublisher;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.planning.condition.ConditionDecision;
import com.moaagent.agent.planning.condition.ConditionEvaluator;
import com.moaagent.agent.planning.condition.ModelConditionEvaluator;
import com.moaagent.agent.routing.IntentRouter;
import com.moaagent.agent.routing.arbitration.IntentArbitration;
import com.moaagent.agent.routing.cardinality.TaskCardinalityAnalysis;
import com.moaagent.agent.routing.recognition.DefaultIntentCandidateResolver;
import com.moaagent.agent.routing.recognition.IntentCandidateResolver;
import com.moaagent.agent.routing.recognition.IntentRecognition;
import com.moaagent.agent.skill.LocalSkillDelegate;
import com.moaagent.agent.skill.SkillScriptRunner;
import com.moaagent.agent.skill.environment.ScriptEnvironmentProvider;
import com.moaagent.runtime.customrest.MoaCustomRestConfiguration;
import com.moaagent.runtime.interaction.ConversationInteractionConfiguration;
import com.moaagent.runtime.orchestration.IntentCandidateConfiguration;
import com.moaagent.runtime.orchestration.MoaRuntimeAutoConfiguration;
import com.moaagent.runtime.script.ScriptEnvironmentConfiguration;
import com.moaagent.runtime.skill.NativeSkillConfiguration;
import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 验证默认自动装配与业务 SPI 的替换优先级。
 *
 * @since 0.1.0
 */
class MoaAutoConfigurationDiscoveryTest {
    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withUserConfiguration(PlainHost.class)
                .withPropertyValues("openjiuwen.service.agent-id=discovery-test",
                        "openjiuwen.service.llm.api-key=dummy",
                        "openjiuwen.service.llm.api-base=http://127.0.0.1:9",
                        "openjiuwen.service.llm.model-name=dummy",
                        "openjiuwen.service.a2a.remote-agents=",
                        "openjiuwen.service.custom-rest.query-path=/query")
                .withBean(IntentRecognition.class, () -> mock(IntentRecognition.class))
                .withBean(TaskCardinalityAnalysis.class, () -> mock(TaskCardinalityAnalysis.class))
                .withBean(IntentArbitration.class, () -> mock(IntentArbitration.class));
    }

    @Test
    void frameworkAdvertisesAllFunctionalAutoConfigurations() {
        assertThat(ImportCandidates.load(AutoConfiguration.class, getClass().getClassLoader()).getCandidates())
                .filteredOn(name -> name.startsWith("com.moaagent."))
                .containsExactlyInAnyOrder(IntentCandidateConfiguration.class.getName(),
                        ScriptEnvironmentConfiguration.class.getName(), NativeSkillConfiguration.class.getName(),
                        MoaRuntimeAutoConfiguration.class.getName(), MoaCustomRestConfiguration.class.getName(),
                        com.moaagent.runtime.narration.ProgressNarrationConfiguration.class.getName(),
                        com.moaagent.runtime.leadout.ServiceLeadOutConfiguration.class.getName(),
                        ConversationInteractionConfiguration.class.getName());
    }

    @Test
    void plainBootHostDiscoversFrameworkWithoutImportOrPackageScanning() {
        runner().run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(IntentRouter.class).hasSingleBean(CandidatePack.class)
                    .hasSingleBean(AgentHandler.class).hasSingleBean(CustomRestProtocolAdapter.class)
                    .hasSingleBean(ConversationInteractionPublisher.class)
                    .doesNotHaveBean(LocalSkillDelegate.class).doesNotHaveBean(ScriptEnvironmentProvider.class);
            assertThat(context.getBean(IntentCandidateResolver.class))
                    .isExactlyInstanceOf(DefaultIntentCandidateResolver.class);
            AgentHandler handler = context.getBean(AgentHandler.class);
            assertThat(handler).isExactlyInstanceOf(
                    com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler.class);
            assertThat(handler).isSameAs(context.getBean("moaAgentHandler"));
        });
    }

    @Test
    void interactionListenerRegistrationKeepsTheNativeHandler() {
        List<ConversationInteraction> events = new ArrayList<>();
        runner().withBean(ConversationInteractionListener.class, () -> events::add).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(AgentHandler.class)
                    .hasSingleBean(ConversationInteractionPublisher.class);
            assertThat(context.getBean(AgentHandler.class)).isExactlyInstanceOf(
                    com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler.class);
            assertThat(context).doesNotHaveBean("conversationInteractionHandlers");
            assertThat(events).isEmpty();
        });
    }

    @Test
    void businessStarterReplacesDefaultSpisWithoutMatchingBeanNames() {
        runner().withConfiguration(AutoConfigurations.of(BusinessSpi.class)).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(IntentCandidateResolver.class)
                    .hasSingleBean(CustomRestProtocolAdapter.class);
            assertThat(context.getBean(IntentCandidateResolver.class)).isSameAs(context.getBean("businessResolver"));
            assertThat(context.getBean(CustomRestProtocolAdapter.class)).isSameAs(context.getBean("businessProtocol"));
            assertThat(context).doesNotHaveBean("moaIntentCandidateResolver").doesNotHaveBean("moaCustomRestAdapter");
        });
    }

    @Test
    void applicationBeanTakesPrecedenceOverBusinessAndFrameworkDefaults() {
        var applicationResolver = mock(IntentCandidateResolver.class);
        runner().withConfiguration(AutoConfigurations.of(BusinessSpi.class))
                .withBean("applicationResolver", IntentCandidateResolver.class, () -> applicationResolver)
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(IntentCandidateResolver.class)
                            .doesNotHaveBean("businessResolver").doesNotHaveBean("moaIntentCandidateResolver");
                    assertThat(context.getBean(IntentCandidateResolver.class)).isSameAs(applicationResolver);
                });
    }

    @Test
    void businessSkillSpisPrecedeFrameworkDefaultsWhenSkillIsEnabled() {
        runner().withPropertyValues("moa.skill-agent.enabled=true")
                .withConfiguration(AutoConfigurations.of(BusinessSkillSpi.class)).run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(LocalSkillDelegate.class)
                            .hasSingleBean(SkillScriptRunner.class).hasSingleBean(ScriptEnvironmentProvider.class);
                    assertThat(context.getBean(ScriptEnvironmentProvider.class))
                            .isSameAs(context.getBean("businessEnvironment"));
                    assertThat(context).doesNotHaveBean("scriptEnvironmentProvider")
                            .doesNotHaveBean("nativeSkillScripts").doesNotHaveBean("localSkillDelegate");
                });
    }

    @Test
    void wiresBusinessDiscoveryIntoPlanning() {
        var discovery = mock(CapabilityDiscovery.class);
        runner().withBean(CapabilityDiscovery.class, () -> discovery).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(CapabilityDiscovery.class)
                    .doesNotHaveBean("moaDiscovery");
            assertThat(org.springframework.test.util.ReflectionTestUtils.getField(
                    context.getBean(StagePlanningRail.class), "discovery")).isSameAs(discovery);
            assertThat(context.getBean(IntentRecognition.class)).isNotNull();
            assertThat(context.getBean(ConditionEvaluator.class)).isExactlyInstanceOf(ModelConditionEvaluator.class);
        });
    }

    @Test
    void conditionEvaluatorCanBeReplacedWithoutChangingThePlanningRail() {
        runner().withConfiguration(AutoConfigurations.of(BusinessConditions.class)).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(ConditionEvaluator.class)
                    .doesNotHaveBean("moaConditionEvaluator");
            assertThat(org.springframework.test.util.ReflectionTestUtils.getField(
                    context.getBean(StagePlanningRail.class), "conditionEvaluator"))
                    .isSameAs(context.getBean("businessConditions"));
        });
        ConditionEvaluator evaluator = (request, session) -> ConditionDecision.blocked("app override");
        runner().withConfiguration(AutoConfigurations.of(BusinessConditions.class))
                .withBean(ConditionEvaluator.class, () -> evaluator).run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(ConditionEvaluator.class)
                            .doesNotHaveBean("moaConditionEvaluator").doesNotHaveBean("businessConditions");
                    assertThat(context.getBean(ConditionEvaluator.class)).isSameAs(evaluator);
                });
    }

    @Test
    void invalidConditionBudgetsFailAtStartup() {
        for (String property : java.util.List.of("timeout=0s", "max-tokens=0", "max-input-characters=0")) {
            runner().withPropertyValues("moa.orchestration.condition." + property).run(context ->
                    assertThat(context).hasFailed());
        }
    }

    @AutoConfiguration(before = MoaRuntimeAutoConfiguration.class)
    static class BusinessConditions {
        @Bean
        @ConditionalOnMissingBean(ConditionEvaluator.class)
        ConditionEvaluator businessConditions() {
            return (request, session) -> ConditionDecision.blocked("business override");
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class PlainHost {
    }

    @AutoConfiguration(before = {IntentCandidateConfiguration.class, MoaCustomRestConfiguration.class})
    static class BusinessSpi {
        @Bean
        @ConditionalOnMissingBean(IntentCandidateResolver.class)
        IntentCandidateResolver businessResolver() {
            return mock(IntentCandidateResolver.class);
        }

        @Bean
        @ConditionalOnMissingBean(CustomRestProtocolAdapter.class)
        CustomRestProtocolAdapter businessProtocol() {
            return mock(CustomRestProtocolAdapter.class);
        }
    }

    @AutoConfiguration(before = {ScriptEnvironmentConfiguration.class, NativeSkillConfiguration.class})
    static class BusinessSkillSpi {
        @Bean
        ScriptEnvironmentProvider businessEnvironment() {
            return request -> Map.of();
        }

        @Bean
        SkillScriptRunner businessScripts() {
            return mock(SkillScriptRunner.class);
        }

        @Bean
        LocalSkillDelegate businessDelegate() {
            return mock(LocalSkillDelegate.class);
        }
    }
}
