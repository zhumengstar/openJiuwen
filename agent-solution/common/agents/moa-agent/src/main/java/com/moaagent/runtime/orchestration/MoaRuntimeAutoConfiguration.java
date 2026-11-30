/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.orchestration;

import com.moaagent.agent.continuation.IntentSwitchPolicy;
import com.moaagent.agent.continuation.UnmatchedIntentHandler;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.CapabilityDiscovery;
import com.moaagent.agent.discovery.RequestCapabilityRail;
import com.moaagent.agent.execution.ExecutionEngine;
import com.moaagent.agent.execution.ExecutionResources;
import com.moaagent.agent.execution.OperationCompletionListener;
import com.moaagent.agent.execution.local.LocalDelegationRail;
import com.moaagent.agent.interaction.ConversationInteractionPublisher;
import com.moaagent.agent.interaction.ConversationInteractionRail;
import com.moaagent.agent.interaction.InterruptEventRail;
import com.moaagent.agent.interaction.ThinkingEventRail;
import com.moaagent.agent.interaction.narration.NarrationStage;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.interaction.narration.ProgressNarrationRail;
import com.moaagent.agent.leadout.ServiceLeadOutCoordinator;
import com.moaagent.agent.leadout.ServiceLeadOutResolver;
import com.moaagent.agent.leadout.ServiceLeadOutTextProvider;
import com.moaagent.agent.leadout.followup.ServiceLeadOutFollowUpCoordinator;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.planning.condition.ConditionEvaluator;
import com.moaagent.agent.planning.condition.ModelConditionEvaluator;
import com.moaagent.agent.rail.MoaAgentRailProvider;
import com.moaagent.agent.rail.MoaAgentRails;
import com.moaagent.agent.routing.IntentRouter;
import com.moaagent.agent.routing.IntentRoutingRail;
import com.moaagent.agent.routing.arbitration.IntentArbitration;
import com.moaagent.agent.routing.arbitration.ModelIntentArbitration;
import com.moaagent.agent.routing.cardinality.ModelTaskCardinalityAnalysis;
import com.moaagent.agent.routing.cardinality.TaskCardinalityAnalysis;
import com.moaagent.agent.routing.context.DefaultModelContextContributor;
import com.moaagent.agent.routing.context.ModelContextContributor;
import com.moaagent.agent.routing.policy.DefaultRequestRoutingPolicy;
import com.moaagent.agent.routing.policy.RequestRoutingPolicy;
import com.moaagent.agent.routing.recognition.IntentRecognition;
import com.moaagent.agent.routing.recognition.PackIntentRecognition;
import com.moaagent.agent.routing.selection.FastCandidateSelection;
import com.moaagent.runtime.interaction.ConversationInteractionConfiguration;
import com.moaagent.runtime.leadout.ServiceLeadOutFollowUpProperties;
import com.moaagent.runtime.skill.NativeSkillConfiguration;
import com.moaagent.runtime.skill.NativeSkillProperties;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.app.config.ServiceProperties;
import com.openjiuwen.service.app.config.llm.LlmConfigResolver;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 装配 MOA 的路由、规划、执行及交互组件。
 *
 * @since 0.1.0
 */
@AutoConfiguration(after = {IntentCandidateConfiguration.class, NativeSkillConfiguration.class,
        ConversationInteractionConfiguration.class},
        beforeName = "com.openjiuwen.service.adapters.agentcore.autoconfigure.AgentCoreAdaptersAutoConfiguration")
@EnableConfigurationProperties({MoaOrchestrationProperties.class, MoaProperties.class, NativeSkillProperties.class,
        ConditionEvaluationProperties.class, ServiceProperties.class, IntentSwitchPolicy.class})
public class MoaRuntimeAutoConfiguration {
    private final ProgressNarrationCoordinator progress;
    private final ServiceProperties service;
    private final String agentName;
    private final Environment environment;

    public MoaRuntimeAutoConfiguration(ServiceProperties service, Environment environment,
            org.springframework.beans.factory.ObjectProvider<ProgressNarrationCoordinator> progress) {
        this.service = service;
        this.environment = environment;
        this.agentName = environment.getProperty("spring.application.name");
        this.progress = progress.getIfAvailable(ProgressNarrationCoordinator::disabled);
    }

    @Bean
    @ConditionalOnMissingBean
    CapabilityDiscovery moaDiscovery(CandidatePack pack) {
        return CapabilityDiscovery.catalog(pack);
    }

    @Bean
    ExecutionEngine moaExecution(MoaOrchestrationProperties properties,
            NativeSkillProperties skillProperties,
            org.springframework.beans.factory.ObjectProvider<com.moaagent.agent.skill.LocalSkillDelegate> delegates) {
        var resources = new ExecutionResources(Path.of(properties.workspace(), ".resources"));
        var local = delegates.getIfAvailable();
        return local == null ? new ExecutionEngine(resources) : new ExecutionEngine(resources, skillProperties
                .effectiveDefinitions().keySet(), local);
    }

    @Bean
    @ConditionalOnMissingBean
    TaskCardinalityAnalysis moaTaskCardinalityAnalysis(LlmConfigResolver resolver, MoaProperties moa,
            MoaOrchestrationProperties properties) {
        return new ModelTaskCardinalityAnalysis(
                MoaModelFactory.buildModel(MoaModelFactory.resolveLlmConfig(resolver, moa), moa
                        .effectiveLlmHeaders(), properties.cardinalityThinkingEnabled()),
                properties.analysisTimeout(), properties.cardinalityMaxTokens(), moa.prompt("task-cardinality"));
    }

    @Bean
    @ConditionalOnMissingBean
    IntentRecognition moaIntentRecognition(CandidatePack pack) {
        return new PackIntentRecognition(pack);
    }

    @Bean
    @ConditionalOnMissingBean
    IntentArbitration moaIntentArbitration(LlmConfigResolver resolver, MoaProperties moa,
            MoaOrchestrationProperties properties) {
        var resolved = MoaModelFactory.resolveLlmConfig(resolver, moa);
        return new ModelIntentArbitration(MoaModelFactory.buildModel(resolved, moa.effectiveLlmHeaders(),
                properties.arbitrationThinkingEnabled()),
                properties.arbitrationTimeout(), properties.arbitrationMaxTokens(), moa.prompt("intent-arbitration"));
    }

    @Bean(destroyMethod = "close")
    IntentRouter moaIntentRouter(IntentRouter.Services services, CandidatePack pack,
            MoaOrchestrationProperties properties,
            RequestRoutingPolicy routingPolicy) {
        return new IntentRouter(services, pack,
                properties.analysisTimeout(), properties.arbitrationTimeout(), progress, routingPolicy);
    }

    @Bean
    IntentRouter.Services moaIntentServices(IntentRecognition recognition,
            TaskCardinalityAnalysis taskCardinality, IntentArbitration arbitration) {
        return new IntentRouter.Services(recognition, taskCardinality, arbitration);
    }

    @Bean
    @ConditionalOnMissingBean
    RequestRoutingPolicy moaRequestRoutingPolicy() {
        return new DefaultRequestRoutingPolicy();
    }

    @Bean
    @ConditionalOnMissingBean
    ModelContextContributor moaModelContextContributor() {
        return new DefaultModelContextContributor();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(ConditionEvaluator.class)
    ModelConditionEvaluator moaConditionEvaluator(LlmConfigResolver resolver, MoaProperties moa,
            ConditionEvaluationProperties properties) {
        return new ModelConditionEvaluator(
                MoaModelFactory.buildModel(MoaModelFactory.resolveLlmConfig(resolver, moa), moa.effectiveLlmHeaders(),
                        properties.thinkingEnabled()),
                properties.timeout(), properties.maxTokens(), properties.maxInputCharacters(),
                moa.prompt("condition-evaluation"));
    }

    @Bean
    ServiceLeadOutFollowUpCoordinator moaLeadOutFollowUp(ServiceLeadOutFollowUpProperties properties) {
        return new ServiceLeadOutFollowUpCoordinator(
                new ServiceLeadOutFollowUpCoordinator.Settings(properties.enabled(), properties.ttl()));
    }

    @Bean
    ServiceLeadOutCoordinator moaServiceLeadOutCoordinator(CandidatePack pack, ServiceLeadOutResolver resolver,
            com.moaagent.runtime.leadout.ServiceLeadOutProperties properties,
            ServiceLeadOutTextProvider textProvider, ServiceLeadOutFollowUpCoordinator followUp) {
        if (properties.delivery() == ServiceLeadOutCoordinator.Delivery.RESPONSE_METADATA
                && !environment.getProperty("openjiuwen.service.agentcore.response-metadata.enabled",
                        Boolean.class, false)) {
            throw new IllegalArgumentException("元数据带出模式要求启用 runtime response-metadata");
        }
        return new ServiceLeadOutCoordinator(pack, resolver, progress, properties.delivery(), textProvider,
                properties.policy(), followUp);
    }

    @Bean
    StagePlanningRail.Services moaPlanningServices(ConditionEvaluator conditionEvaluator,
            ServiceLeadOutCoordinator leadOut,
            org.springframework.beans.factory.ObjectProvider<OperationCompletionListener>
                    completionListeners) {
        return new StagePlanningRail.Services(conditionEvaluator, progress,
                leadOut, completionListeners.orderedStream().toList());
    }

    @Bean
    StagePlanningRail moaPlanning(CapabilityDiscovery discovery, ExecutionEngine engine,
            StagePlanningRail.Services services) {
        return new StagePlanningRail(discovery, engine, services);
    }

    @Bean
    @ConditionalOnMissingBean(UnmatchedIntentHandler.class)
    UnmatchedIntentHandler moaUnmatchedIntentHandler() {
        return UnmatchedIntentHandler.propagate();
    }

    @Bean
    RoutingOptions moaRoutingOptions(ServiceLeadOutFollowUpCoordinator followUp,
            IntentSwitchPolicy switchPolicy, UnmatchedIntentHandler unmatchedHandler) {
        return new RoutingOptions(followUp, switchPolicy, unmatchedHandler);
    }

    @Bean
    IntentRoutingRail moaRouting(IntentRouter router, CapabilityDiscovery discovery, StagePlanningRail planning,
            ExecutionEngine engine, RoutingOptions options) {
        return new IntentRoutingRail(router, discovery, planning, engine, progress,
                options.followUp(), options.switchPolicy(), options.unmatchedHandler());
    }

    @Bean
    AgentHandler moaAgentHandler(LlmConfigResolver resolver, MoaProperties moa, MoaOrchestrationProperties properties,
            MainAgentExtensions extensions, ConversationInteractionPublisher interactions) {
        String agentId = service.getAgentId();
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("openjiuwen.service.agent-id 必须配置为稳定且区分业务智能体的标识");
        }
        var resolved = MoaModelFactory.resolveLlmConfig(resolver, moa);
        var model = MoaModelFactory.buildModel(resolved, moa.effectiveLlmHeaders());
        List<Object> tools = new ArrayList<>(StagePlanningRail.tools());
        tools.add(IntentRoutingRail.fastTool());
        tools.add(FastCandidateSelection.tool());
        var rails = MoaAgentRails.assemble(MoaAgentRailProvider.Role.MAIN,
                List.of(new ConversationInteractionRail(interactions, agentId),
                        new ProgressNarrationRail(progress, NarrationStage.MODEL_MAIN,
                        com.moaagent.agent.planning.PlanningNarrationContext::model),
                        new LocalDelegationRail(), extensions.routing(), extensions.planning(),
                        new RequestCapabilityRail(extensions.contextContributor()),
                        new ThinkingEventRail(progress.enabled()), new InterruptEventRail()),
                extensions.railProviders());
        DeepAgentConfig config = DeepAgentConfig.builder().systemPrompt(moa.prompt("orchestration"))
                .maxIterations(properties.maxIterations()).language("zh-CN").workspacePath(properties.workspace())
                .tools(tools).rails(new ArrayList<>(rails))
                .model(model).restrictToWorkDir(true).enableTaskPlanning(false).enableTaskLoop(true)
                .maxParallelToolCalls(1).addGeneralPurposeAgent(false).build();
        AgentCard card = AgentCard.builder().id(agentId)
                .name(agentName == null || agentName.isBlank() ? agentId : agentName)
                .description("MOA：并发意图分流、逐阶段规划、A2A执行、任务接续、会话服务带出").build();
        Workspace workspace = Workspace.builder().rootPath(properties.workspace()).language("zh-CN").build();
        return new JiuwenCoreAgentExtHandler(HarnessFactory.createDeepAgent(card, config, workspace));
    }

    @Bean
    MainAgentExtensions moaMainAgentExtensions(IntentRoutingRail routing, StagePlanningRail planning,
            ModelContextContributor contextContributor,
            org.springframework.beans.factory.ObjectProvider<MoaAgentRailProvider> railProviders) {
        return new MainAgentExtensions(routing, planning, contextContributor, railProviders.orderedStream().toList());
    }

    record MainAgentExtensions(IntentRoutingRail routing, StagePlanningRail planning,
            ModelContextContributor contextContributor,
            List<MoaAgentRailProvider> railProviders) { }

    record RoutingOptions(ServiceLeadOutFollowUpCoordinator followUp, IntentSwitchPolicy switchPolicy,
            UnmatchedIntentHandler unmatchedHandler) { }
}
