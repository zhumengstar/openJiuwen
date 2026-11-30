/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.skill;

import com.moaagent.agent.routing.context.DefaultModelContextContributor;
import com.moaagent.agent.execution.OperationCompletionListener;
import com.moaagent.agent.rail.MoaAgentRailProvider;
import com.moaagent.agent.routing.context.ModelContextContributor;
import com.moaagent.agent.interaction.narration.NarrationOutput;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.skill.environment.ScriptEnvironmentProvider;
import com.moaagent.agent.skill.LocalSkillDelegate;
import com.moaagent.agent.skill.NativeSkillAgent;
import com.moaagent.agent.skill.SandboxScriptRunner;
import com.moaagent.agent.skill.SkillAssets;
import com.moaagent.agent.skill.SkillCompletionFactsProvider;
import com.moaagent.agent.skill.SkillScriptRunner;
import com.moaagent.runtime.orchestration.MoaModelFactory;
import com.moaagent.runtime.orchestration.MoaProperties;
import com.moaagent.runtime.script.ScriptEnvironmentConfiguration;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreSandboxClientFactory;
import com.openjiuwen.service.app.config.llm.LlmConfigResolver;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.nio.file.Path;
import java.util.function.BiFunction;
import java.util.LinkedHashMap;

/**
 * 装配本地 Skill 智能体、资源、沙箱及本地委派组件。
 *
 * @since 0.1.0
 */
@AutoConfiguration(after = ScriptEnvironmentConfiguration.class)
@ConditionalOnProperty(name = "moa.skill-agent.enabled", havingValue = "true")
@EnableConfigurationProperties({NativeSkillProperties.class, MoaProperties.class})
public class NativeSkillConfiguration {
    private final MoaProperties moa;
    private final ProgressNarrationCoordinator progress;
    private final String runtimeId;

    /**
     * 使用主智能体模型配置装配可选的 Skill 运行时。
     *
     * @param moa 模型及请求头配置
     * @param progress 可选统一进度服务
     * @param runtimeId 承载本地 Skill 的主智能体标识
     */
    public NativeSkillConfiguration(MoaProperties moa,
            org.springframework.beans.factory.ObjectProvider<ProgressNarrationCoordinator> progress,
            @org.springframework.beans.factory.annotation.Value("${openjiuwen.service.agent-id}") String runtimeId) {
        this.moa = moa;
        this.progress = progress.getIfAvailable(ProgressNarrationCoordinator::disabled);
        this.runtimeId = runtimeId;
    }

    @Bean
    @ConditionalOnMissingBean
    SkillScriptRunner nativeSkillScripts(NativeSkillProperties properties, ScriptEnvironmentProvider
            environmentProvider, AgentCoreSandboxClientFactory sandboxFactory) {
        SandboxGatewayConfig gateway = sandboxFactory.configFor(properties.sandboxServerId());
        if (gateway.getIsolation() == null || gateway.getIsolation().getContainerScope()
                != com.openjiuwen.core.sysop.config.ContainerScope.SESSION
                || gateway.getIsolation().getCustomId() != null && !gateway.getIsolation().getCustomId().isBlank()) {
            throw new IllegalArgumentException(
                    "Skill Agent 引用的 Runtime Sandbox 必须配置 SESSION 隔离且不指定固定容器 ID");
        }
        // Build the SysOperation per invocation.  The core operation caches its
        // gateway client, so retaining one instance would pin the first
        // session's resolved isolation key for every later request.
        return new SandboxScriptRunner(() -> new SysOperation(SysOperationCard.builder()
                .id(properties.agentId() + "-sandbox")
                .mode(OperationMode.SANDBOX)
                .gatewayConfig(gateway)
                .build()), properties.scriptTimeoutSeconds(), environmentProvider);
    }

    @Bean
    @ConditionalOnMissingBean(LocalSkillDelegate.class)
    LocalSkillDelegate localSkillDelegate(NativeSkillProperties properties, SkillScriptRunner scripts,
            LlmConfigResolver resolver, SkillExtensions extensions) throws java.io.IOException {
        var model = MoaModelFactory.buildModel(MoaModelFactory.resolveLlmConfig(resolver, moa), moa
                .effectiveLlmHeaders());
        String systemPrompt = moa.prompt("native-skill");
        var factories = new LinkedHashMap<String, BiFunction<String, NarrationOutput, DeepAgent>>();
        for (var deployment : properties.effectiveDefinitions().entrySet()) {
            String id = deployment.getKey();
            if (!id.matches("[A-Za-z0-9_-]+") || runtimeId.equals(id) || "moa-agent".equals(id)) {
                throw new IllegalArgumentException("本地 Skill 定义 ID 非法或与主智能体重复");
            }
            var definition = deployment.getValue();
            var assets = new SkillAssets(definition.root(), definition.entry());
            var operations = definition.operations().entrySet().stream().collect(
                    java.util.stream.Collectors.toUnmodifiableMap(java.util.Map.Entry::getKey,
                            entry -> entry.getValue().resolveContract(assets)));
            operations.forEach((name, operation) -> {
                if (operation.resultScript() != null) {
                    validateScript(assets, name, "result-script", operation.resultScript());
                }
                if (operation.beforeScript() != null) {
                    validateScript(assets, name, "before-script", operation.beforeScript());
                }
            });
            factories.put(id, (execution, output) -> NativeSkillAgent.create(
                    new NativeSkillAgent.Settings(runtimeId + ":" + id + "-" + execution,
                            Path.of(definition.workspace(), id, execution).toString(),
                            definition.maxIterations(), systemPrompt), model, assets, operations,
                    new NativeSkillAgent.ExecutionServices(scripts, progress, output,
                            extensions.completionListeners(), extensions.contextContributor(),
                                    extensions.railProviders())));
        }
        return new LocalSkillDelegate(factories, progress, extensions.completionFacts());
    }

    @Bean
    SkillExtensions nativeSkillExtensions(
            org.springframework.beans.factory.ObjectProvider<OperationCompletionListener>
                    completionListeners,
            org.springframework.beans.factory.ObjectProvider<SkillCompletionFactsProvider> completionFacts,
            ObjectProvider<ModelContextContributor> contributors,
            org.springframework.beans.factory.ObjectProvider<MoaAgentRailProvider> railProviders) {
        return new SkillExtensions(completionListeners.orderedStream().toList(),
                completionFacts.getIfAvailable(() -> (definition, operation, result) -> java.util.Map.of()),
                contributors.getIfAvailable(DefaultModelContextContributor::new),
                railProviders.orderedStream().toList());
    }

    record SkillExtensions(java.util.List<OperationCompletionListener> completionListeners,
            SkillCompletionFactsProvider completionFacts,
            ModelContextContributor contextContributor,
            java.util.List<MoaAgentRailProvider> railProviders) { }

    static void validateScript(SkillAssets assets, String operation, String field, String script) {
        try {
            assets.script(script);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Skill 操作脚本校验失败: operation=" + operation + ", field=" + field
                    + ", resource=" + script + ", realRoot=" + assets.root(), exception);
        }
    }
}
