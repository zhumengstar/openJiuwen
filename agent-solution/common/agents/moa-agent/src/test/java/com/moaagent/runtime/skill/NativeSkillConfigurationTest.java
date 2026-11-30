/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.skill;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import com.moaagent.agent.routing.context.ModelContextContributor;
import com.moaagent.agent.skill.SkillAssets;
import com.moaagent.agent.skill.NativeSkillAgent;
import com.moaagent.agent.skill.SkillOperation;
import com.moaagent.agent.skill.SkillScriptRunner;
import com.moaagent.agent.skill.SkillCompletionFactsProvider;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.runtime.orchestration.MoaModelFactory;
import com.moaagent.runtime.orchestration.MoaProperties;
import com.openjiuwen.service.app.config.llm.LlmConfigResolver;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * 验证 NativeSkillConfiguration 的行为及回归场景。
 *
 * @since 0.1.0
 */
class NativeSkillConfigurationTest {
    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(strings = {"venue-l1", "support-l2"})
    void localSkillCheckpointIdentityIncludesHostingAgent(String runtimeId) throws Exception {
        Files.createDirectories(root.resolve("entry"));
        Files.writeString(root.resolve("entry/SKILL.md"), "---\nname: entry\n---\nentry");
        Files.writeString(root.resolve("result.py"), "processor");
        var schema = Map.<String, Object>of("type", "object", "properties", Map.of(),
                "additionalProperties", false, "required", java.util.List.of());
        var operation = new SkillOperation(SkillOperation.Type.SCRIPT, "测试", null, null, null,
                null, "result.py", schema, schema, Map.of(), false, true, 1);
        var properties = new NativeSkillProperties("skill-agent", "target/workspace", root.toString(),
                "entry", 20, 30, Map.of("test", operation), "default", Map.of());
        Files.writeString(root.resolve("prompt.md"), "配置的 Skill 提示词");
        var moa = new MoaProperties(null, Map.of("native-skill", root.resolve("prompt.md").toUri().toString()));
        var configuration = new NativeSkillConfiguration(moa,
                new DefaultListableBeanFactory().getBeanProvider(ProgressNarrationCoordinator.class), runtimeId);
        var listeners = new DefaultListableBeanFactory();
        var listener = mock(com.moaagent.agent.execution.OperationCompletionListener.class);
        listeners.registerSingleton("businessCompletion", listener);
        var provider = mock(com.moaagent.agent.rail.MoaAgentRailProvider.class);
        listeners.registerSingleton("businessRails", provider);
        try (var models = mockStatic(MoaModelFactory.class); var agents = mockStatic(NativeSkillAgent.class)) {
            var extensions = configuration.nativeSkillExtensions(
                    listeners.getBeanProvider(
                            com.moaagent.agent.execution.OperationCompletionListener.class),
                    new DefaultListableBeanFactory().getBeanProvider(SkillCompletionFactsProvider.class),
                    new DefaultListableBeanFactory()
                            .getBeanProvider(ModelContextContributor.class),
                    listeners.getBeanProvider(com.moaagent.agent.rail.MoaAgentRailProvider.class));
            var delegate = configuration.localSkillDelegate(properties, mock(SkillScriptRunner.class),
                    mock(LlmConfigResolver.class), extensions);
            Object factories = ReflectionTestUtils.getField(delegate, "factories");
            Object factory = ReflectionTestUtils.invokeMethod(factories, "apply", "skill-agent");
            ReflectionTestUtils.invokeMethod(factory, "apply", "same-execution", null);
            agents.verify(() -> NativeSkillAgent.create(argThat(settings -> settings.id()
                    .equals(runtimeId + ":skill-agent-same-execution")
                    && "配置的 Skill 提示词".equals(settings.systemPrompt())), any(), any(), any(),
                    argThat((NativeSkillAgent.ExecutionServices services) ->
                            services.completionListeners().equals(java.util.List.of(listener))
                            && services.railProviders().equals(java.util.List.of(provider)))));
            org.mockito.Mockito.verifyNoInteractions(provider);
        }
    }

    @Test
    void startupValidationNamesTheOperationAndScriptField() throws Exception {
        Files.createDirectories(root.resolve("entry"));
        Files.writeString(root.resolve("entry/SKILL.md"), "---\nname: entry\n---\nentry");
        var assets = new SkillAssets(root.toString(), "entry");
        assertThatThrownBy(() -> NativeSkillConfiguration.validateScript(assets, "recommend", "result-script",
                "missing.py"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("operation=recommend")
                .hasMessageContaining("field=result-script").hasMessageContaining("resource=missing.py")
                .hasMessageContaining("realRoot=" + root.toRealPath()).hasCauseInstanceOf(IllegalArgumentException
                        .class);
    }
}
