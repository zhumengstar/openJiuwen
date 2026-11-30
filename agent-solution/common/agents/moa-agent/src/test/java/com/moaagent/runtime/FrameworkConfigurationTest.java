/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.CapabilityDiscovery;
import com.moaagent.agent.execution.ExecutionEngine;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.rail.MoaAgentRailProvider;
import com.moaagent.agent.routing.IntentRouter;
import com.moaagent.agent.routing.IntentRoutingRail;
import com.moaagent.agent.routing.arbitration.IntentArbitration;
import com.moaagent.agent.routing.cardinality.TaskCardinalityAnalysis;
import com.moaagent.agent.routing.recognition.IntentCandidateResolver;
import com.moaagent.agent.routing.recognition.IntentRecognition;
import com.moaagent.agent.skill.LocalSkillDelegate;
import com.moaagent.agent.skill.SkillScriptRunner;
import com.moaagent.agent.skill.environment.ScriptEnvironmentProvider;
import com.moaagent.agent.support.AgentSessions;
import com.moaagent.runtime.customrest.MoaCustomRestConfiguration;
import com.moaagent.runtime.interaction.ConversationInteractionConfiguration;
import com.moaagent.runtime.leadout.ServiceLeadOutConfiguration;
import com.moaagent.runtime.narration.ProgressNarrationConfiguration;
import com.moaagent.runtime.orchestration.IntentCandidateConfiguration;
import com.moaagent.runtime.orchestration.MoaRuntimeAutoConfiguration;
import com.moaagent.runtime.script.ScriptEnvironmentConfiguration;
import com.moaagent.runtime.skill.NativeSkillConfiguration;
import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.app.config.llm.LlmConfigResolver;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 验证框架配置及独立 Skill 装配边界。
 *
 * @since 0.1.0
 */
class FrameworkConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(IntentCandidateConfiguration.class,
                    ScriptEnvironmentConfiguration.class, ServiceLeadOutConfiguration.class,
                            NativeSkillConfiguration.class,
                    MoaRuntimeAutoConfiguration.class, MoaCustomRestConfiguration.class,
                    ConversationInteractionConfiguration.class));

    private ApplicationContextRunner businessRunner() {
        LlmConfigResolver resolver = mock(LlmConfigResolver.class);
        when(resolver.resolve()).thenReturn(ResolvedLlmConfig.builder().provider("OpenAI").apiKey("dummy")
                .apiBase("http://127.0.0.1:9").modelName("dummy").timeout(Duration.ofSeconds(30))
                .temperature(0.0).topP(0.8).sslVerify(true).build());
        return runner.withPropertyValues("openjiuwen.service.agent-id=framework-test")
                .withBean(IntentRecognition.class, () -> mock(IntentRecognition.class))
                .withBean(TaskCardinalityAnalysis.class, () -> mock(TaskCardinalityAnalysis.class))
                .withBean(IntentArbitration.class, () -> mock(IntentArbitration.class))
                .withBean(LlmConfigResolver.class, () -> resolver);
    }

    @Test
    void switchLimitBindsWithoutDomainMode() {
        businessRunner().withPropertyValues("moa.intent-switch.max-switches=3").run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(com.moaagent.agent.continuation.IntentSwitchPolicy.class))
                            .isEqualTo(new com.moaagent.agent.continuation.IntentSwitchPolicy(3));
                });
    }

    @Test
    void unmatchedHandlerDefaultsAndBusinessBeanCanOverride() {
        businessRunner().run(context -> {
            assertThat(context).hasNotFailed();
            var handler = context.getBean(com.moaagent.agent.continuation.UnmatchedIntentHandler.class);
            assertThat(handler.reply(new com.moaagent.agent.continuation.UnmatchedIntentHandler.Request(
                    "预订火车票", "", 0, null))).isEmpty();
            assertThat(ReflectionTestUtils.getField(context.getBean(IntentRoutingRail.class), "unmatchedHandler"))
                    .isSameAs(handler);
        });
        com.moaagent.agent.continuation.UnmatchedIntentHandler custom = request -> java.util.Optional.of("暂不支持该业务。");
        businessRunner().withBean(com.moaagent.agent.continuation.UnmatchedIntentHandler.class, () -> custom)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(com.moaagent.agent.continuation.UnmatchedIntentHandler.class);
                    Object handler = ReflectionTestUtils.getField(context.getBean(IntentRoutingRail.class),
                            "unmatchedHandler");
                    assertThat(handler)
                            .isSameAs(custom);
                });
    }

    @Test
    void mainAgentCollectsOrderedRailProvidersWithoutReplacingBuiltIns() {
        var calls = new java.util.ArrayList<String>();
        businessRunner()
                .withBean("lateRails", MoaAgentRailProvider.class, () -> new OrderedRailProvider(20, calls))
                .withBean("earlyRails", MoaAgentRailProvider.class, () -> new OrderedRailProvider(10, calls))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var agent = assertInstanceOf(DeepAgent.class,
                            ReflectionTestUtils.getField(context.getBean(AgentHandler.class), "agent"));
                    var config = assertInstanceOf(com.openjiuwen.harness.schema.config.DeepAgentConfig.class,
                            ReflectionTestUtils.getField(agent, "config"));
                    assertThat(calls).containsExactly("10:MAIN", "20:MAIN");
                    assertThat(config.getRails())
                            .contains(context.getBean(IntentRoutingRail.class),
                                    context.getBean(StagePlanningRail.class));
                    assertThat(config.getRails()).filteredOn(BusinessRail.class::isInstance).hasSize(2);
                });
    }

    private record OrderedRailProvider(int order, List<String> calls)
            implements MoaAgentRailProvider, org.springframework.core.Ordered {
        @Override
        public int getOrder() {
            return order;
        }

        @Override
        public List<com.openjiuwen.core.singleagent.rail.AgentRail> createRails(Role role) {
            calls.add(order + ":" + role);
            return List.of(new BusinessRail());
        }
    }

    private static final class BusinessRail extends com.openjiuwen.core.singleagent.rail.AgentRail { }

    @Test
    void completionListenersAreWiredIntoPlanningServices() {
        var listener = mock(com.moaagent.agent.execution.OperationCompletionListener.class);
        businessRunner().withBean(com.moaagent.agent.execution.OperationCompletionListener.class, () -> listener)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(StagePlanningRail.Services.class).completionListeners())
                            .containsExactly(listener);
                });
    }

    @Test
    void enabledNarrationIsSharedByRoutingAndPlanning() {
        businessRunner().withConfiguration(AutoConfigurations.of(ProgressNarrationConfiguration.class))
                .withPropertyValues("moa.narration.enabled=true").run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(ProgressNarrationCoordinator.class);
                    var progress = context.getBean(ProgressNarrationCoordinator.class);
                    assertThat(progress.enabled()).isTrue();
                    assertThat(ReflectionTestUtils.getField(context.getBean(IntentRouter.class), "progress"))
                            .isSameAs(progress);
                    assertThat(ReflectionTestUtils.getField(context.getBean(StagePlanningRail.class), "progress"))
                            .isSameAs(progress);
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"moa-agent", "venue-l1", "support-l2"})
    void handlerAndCheckpointUseConfiguredRuntimeIdentity(String agentId) {
        businessRunner().withPropertyValues("openjiuwen.service.agent-id=" + agentId,
                "spring.application.name=shared-display-name").run(context -> {
            assertThat(context).hasNotFailed();
            var agent = assertInstanceOf(DeepAgent.class,
                    ReflectionTestUtils.getField(context.getBean(AgentHandler.class), "agent"));
            assertThat(agent).isNotNull();
            assertThat(agent.getCard().getId()).isEqualTo(agentId);
            assertThat(agent.getCard().getName()).isEqualTo("shared-display-name");
            var session = AgentSessions.create("shared-conversation", Map.of(), agent.getCard(), List.of());
            assertThat(session.getAgentId()).isEqualTo(agentId);
            String key = Checkpointer.buildKeyWithNamespace(session.getSessionId(),
                    Checkpointer.SESSION_NAMESPACE_AGENT, String.valueOf(session.getAgentId()), "agent_state_blobs");
            assertThat(key).isEqualTo(Checkpointer.buildKeyWithNamespace("shared-conversation",
                    Checkpointer.SESSION_NAMESPACE_AGENT, agentId, "agent_state_blobs"))
                    .isNotEqualTo(Checkpointer.buildKeyWithNamespace("shared-conversation",
                            Checkpointer.SESSION_NAMESPACE_AGENT, "another-agent", "agent_state_blobs"));
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void blankRuntimeIdentityFailsInsteadOfSharingDefaultCheckpoints(String agentId) {
        businessRunner().withPropertyValues("openjiuwen.service.agent-id=" + agentId).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .hasStackTraceContaining("openjiuwen.service.agent-id");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"工作区服务入口", "配额支持"})
    void applicationNameCustomizesDisplayWithoutChangingIdentity(String name) {
        businessRunner().withPropertyValues("spring.application.name=" + name).run(context -> {
            assertThat(context).hasNotFailed();
            var agent = assertInstanceOf(DeepAgent.class,
                    ReflectionTestUtils.getField(context.getBean(AgentHandler.class), "agent"));
            assertThat(agent.getCard().getName()).isEqualTo(name);
            assertThat(agent.getCard().getId()).isEqualTo("framework-test");
        });
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void absentApplicationNameFallsBackToRuntimeIdentity(String name) {
        var configured = businessRunner();
        if (name != null) {
            configured = configured.withPropertyValues("spring.application.name=" + name);
        }
        configured.run(context -> {
            assertThat(context).hasNotFailed();
            var agent = assertInstanceOf(DeepAgent.class,
                    ReflectionTestUtils.getField(context.getBean(AgentHandler.class), "agent"));
            assertThat(agent.getCard().getName()).isEqualTo("framework-test");
        });
    }

    @Test
    void businessServicesReplaceDefaultsWithoutReplacingMainHandler() {
        IntentCandidateResolver resolver = mock(IntentCandidateResolver.class);
        CapabilityDiscovery discovery = mock(CapabilityDiscovery.class);
        CandidatePack catalog = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        businessRunner().withBean(IntentCandidateResolver.class, () -> resolver)
                .withBean(CapabilityDiscovery.class, () -> discovery)
                .withBean(CandidatePack.class, () -> catalog).run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(IntentRouter.class)
                            .hasSingleBean(StagePlanningRail.class).hasSingleBean(ExecutionEngine.class)
                            .hasSingleBean(AgentHandler.class).hasSingleBean(IntentRecognition.class)
                            .hasSingleBean(TaskCardinalityAnalysis.class).hasSingleBean(IntentArbitration.class)
                            .doesNotHaveBean(LocalSkillDelegate.class).doesNotHaveBean(SkillScriptRunner.class)
                            .doesNotHaveBean(ScriptEnvironmentProvider.class);
                    assertThat(context.getBean(IntentCandidateResolver.class)).isSameAs(resolver);
                    assertThat(context.getBean(CapabilityDiscovery.class)).isSameAs(discovery);
                    assertThat(context.getBean(CandidatePack.class)).isSameAs(catalog);
                    assertThat(context.getBean(AgentHandler.class)).isExactlyInstanceOf(
                            com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler.class);
                    var engine = context.getBean(ExecutionEngine.class);
                    assertThat(engine).isSameAs(context.getBean("moaExecution"));
                    assertThat(ReflectionTestUtils.getField(context.getBean(StagePlanningRail.class), "engine"))
                            .isSameAs(engine);
                    assertThat(ReflectionTestUtils.getField(context.getBean(IntentRoutingRail.class), "engine"))
                            .isSameAs(engine);
                });
    }

    @Test
    void sameNameHandlerCannotOverrideMainEntry() {
        businessRunner().withBean("moaAgentHandler", AgentHandler.class, () -> mock(AgentHandler.class))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasMessageContaining("moaAgentHandler");
                });
    }

    @Test
    void additionalEngineIsRejectedInsteadOfReplacingCoreExecution() {
        businessRunner().withBean("businessEngine", ExecutionEngine.class, () -> mock(ExecutionEngine.class))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining("businessEngine")
                            .hasStackTraceContaining("moaExecution");
                });
    }

    @Test
    void sameNameEngineCannotOverrideCoreExecution() {
        businessRunner().withBean("moaExecution", ExecutionEngine.class, () -> mock(ExecutionEngine.class))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasMessageContaining("moaExecution");
                });
    }

    @Test
    void disablingSkillLeavesMainFlowAndProtocolAvailable() {
        businessRunner().withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues("moa.skill-agent.enabled=false",
                        "openjiuwen.service.custom-rest.query-path=/query").run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(CandidatePack.class)
                            .hasSingleBean(IntentRouter.class).hasSingleBean(AgentHandler.class)
                            .doesNotHaveBean(LocalSkillDelegate.class).doesNotHaveBean(SkillScriptRunner.class)
                            .doesNotHaveBean(ScriptEnvironmentProvider.class)
                            .hasSingleBean(CustomRestProtocolAdapter.class);
                });
    }

    @Test
    void explicitSkillAndProtocolImplementationsAreNotRecreated() {
        SkillScriptRunner scripts = mock(SkillScriptRunner.class);
        LocalSkillDelegate delegate = mock(LocalSkillDelegate.class);
        ScriptEnvironmentProvider provider = mock(ScriptEnvironmentProvider.class);
        CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
        businessRunner().withPropertyValues("moa.skill-agent.enabled=true",
                        "openjiuwen.service.custom-rest.query-path=/query")
                .withBean(SkillScriptRunner.class, () -> scripts)
                .withBean(LocalSkillDelegate.class, () -> delegate)
                .withBean(ScriptEnvironmentProvider.class, () -> provider)
                .withBean(CustomRestProtocolAdapter.class, () -> adapter).run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(LocalSkillDelegate.class)
                            .hasSingleBean(SkillScriptRunner.class).hasSingleBean(ScriptEnvironmentProvider.class)
                            .hasSingleBean(CustomRestProtocolAdapter.class);
                    assertThat(context.getBean(LocalSkillDelegate.class)).isSameAs(delegate);
                    assertThat(context.getBean(SkillScriptRunner.class)).isSameAs(scripts);
                    assertThat(context.getBean(ScriptEnvironmentProvider.class)).isSameAs(provider);
                    assertThat(context.getBean(CustomRestProtocolAdapter.class)).isSameAs(adapter);
                });
    }

    @Test
    void defaultProtocolAdapterIsAvailableOnlyWithConfiguredEndpoint() {
        businessRunner().withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues("openjiuwen.service.custom-rest.query-path=/query").run(context ->
                        assertThat(context).hasNotFailed().hasSingleBean(CustomRestProtocolAdapter.class));
    }
}
