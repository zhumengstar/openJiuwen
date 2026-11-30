/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.assembly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.edp.EdpEngineConfiguration;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * 阶段二缺口: 实际 Spring Boot 双实例启动验证.
 *
 * <p>验证 Spring Boot ApplicationContext 在多实例配置下成功启动：
 * <ul>
 *     <li>双实例配置 → 上下文启动成功，EdpaAssemblyResult.isMultiInstance()=true</li>
 *     <li>双实例配置 → HostedAgentDefinitions Bean 存在</li>
 *     <li>双实例配置 → 实例数量和名称正确</li>
 *     <li>单实例（无 instances 配置）→ isMultiInstance()=false，无 HostedAgentDefinitions</li>
 *     <li>三实例配置 → 启动成功，3 个实例</li>
 * </ul>
 *
 * <p>使用 MockedStatic mock {@link EdpaExtHandler#performInit} 隔离底层依赖。
 * 使用 {@link ApplicationContextRunner} 进行 Spring Boot 切片测试。</p>
 *
 * <p>对应验收项：AC-1 双实例启动 / ER-1 多实例配置加载 / P2-1 双实例启动验证。</p>
 */
@DisplayName("实际 Spring Boot 双实例启动验证")
class DualInstanceStartupTest {
    // ===== 双实例启动成功 =====
    @Test
    @DisplayName("双实例配置 → 上下文启动成功")
    void dualInstances_contextStarts() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "alpha".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "beta".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);

            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(EdpEngineConfiguration.class))
                    .withPropertyValues(
                            "deep-agent.instances.alpha.scenario=scenarios/alpha",
                            "deep-agent.instances.beta.scenario=scenarios/beta")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                    });
        }
    }

    @Test
    @DisplayName("双实例配置 → EdpaAssemblyResult.isMultiInstance()=true")
    void dualInstances_isMultiInstanceTrue() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "alpha".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "beta".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);

            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(EdpEngineConfiguration.class))
                    .withPropertyValues(
                            "deep-agent.instances.alpha.scenario=scenarios/alpha",
                            "deep-agent.instances.beta.scenario=scenarios/beta")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        com.openjiuwen.edp.assembly.EdpaAssemblyResult result =
                                context.getBean(com.openjiuwen.edp.assembly.EdpaAssemblyResult.class);
                        assertThat(result.isMultiInstance()).isTrue();
                    });
        }
    }

    @Test
    @DisplayName("双实例配置 → HostedAgentDefinitions Bean 存在")
    void dualInstances_hostedAgentDefinitionsExists() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "alpha".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "beta".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);

            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(EdpEngineConfiguration.class))
                    .withPropertyValues(
                            "deep-agent.instances.alpha.scenario=scenarios/alpha",
                            "deep-agent.instances.beta.scenario=scenarios/beta")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        assertThat(context).hasBean("hostedAgentDefinitions");
                        HostedAgentDefinitions definitions =
                                context.getBean(HostedAgentDefinitions.class);
                        assertThat(definitions.entries()).hasSize(2);
                    });
        }
    }

    @Test
    @DisplayName("双实例配置 → 实例名称为 alpha 和 beta，默认为 alpha")
    void dualInstances_instanceNamesCorrect() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "alpha".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "beta".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);

            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(EdpEngineConfiguration.class))
                    .withPropertyValues(
                            "deep-agent.instances.alpha.scenario=scenarios/alpha",
                            "deep-agent.instances.beta.scenario=scenarios/beta")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        HostedAgentDefinitions definitions =
                                context.getBean(HostedAgentDefinitions.class);
                        assertThat(definitions.entries().get(0).agentId()).isEqualTo("alpha");
                        assertThat(definitions.entries().get(1).agentId()).isEqualTo("beta");
                        assertThat(definitions.defaultAgentId()).isEqualTo("alpha");
                    });
        }
    }

    @Test
    @DisplayName("非字母序实例名 zebra→alpha → 声明顺序保留，默认为 zebra")
    void nonAlphabeticalOrder_preserved() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "zebra".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "alpha".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);

            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(EdpEngineConfiguration.class))
                    .withPropertyValues(
                            "deep-agent.instances.zebra.scenario=scenarios/zebra",
                            "deep-agent.instances.alpha.scenario=scenarios/alpha")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        HostedAgentDefinitions definitions =
                                context.getBean(HostedAgentDefinitions.class);
                        assertThat(definitions.entries()).hasSize(2);
                        assertThat(definitions.entries().get(0).agentId()).isEqualTo("zebra");
                        assertThat(definitions.entries().get(1).agentId()).isEqualTo("alpha");
                        assertThat(definitions.defaultAgentId()).isEqualTo("zebra");
                    });
        }
    }

    // ===== 单实例（无 instances 配置）=====

    @Test
    @DisplayName("无 instances 配置 → isMultiInstance()=false")
    void noInstances_isMultiInstanceFalse() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    any(), any()))
                    .thenReturn(mockInitResult);

            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(EdpEngineConfiguration.class))
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        com.openjiuwen.edp.assembly.EdpaAssemblyResult result =
                                context.getBean(com.openjiuwen.edp.assembly.EdpaAssemblyResult.class);
                        assertThat(result.isMultiInstance()).isFalse();
                    });
        }
    }

    @Test
    @DisplayName("无 instances 配置 → HostedAgentDefinitions Bean 不存在")
    void noInstances_noHostedAgentDefinitions() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    any(), any()))
                    .thenReturn(mockInitResult);

            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(EdpEngineConfiguration.class))
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        assertThat(context).doesNotHaveBean("hostedAgentDefinitions");
                    });
        }
    }

    // ===== 三实例启动 =====

    @Test
    @DisplayName("三实例配置 → 上下文启动成功，3 个实例")
    void threeInstances_contextStarts() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "alpha".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "beta".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "gamma".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);

            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(EdpEngineConfiguration.class))
                    .withPropertyValues(
                            "deep-agent.instances.alpha.scenario=scenarios/alpha",
                            "deep-agent.instances.beta.scenario=scenarios/beta",
                            "deep-agent.instances.gamma.scenario=scenarios/gamma")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        HostedAgentDefinitions definitions =
                                context.getBean(HostedAgentDefinitions.class);
                        assertThat(definitions.entries()).hasSize(3);
                        assertThat(definitions.entries().get(0).agentId()).isEqualTo("alpha");
                        assertThat(definitions.entries().get(1).agentId()).isEqualTo("beta");
                        assertThat(definitions.entries().get(2).agentId()).isEqualTo("gamma");
                    });
        }
    }

    // ===== 守卫校验通过 =====

    @Test
    @DisplayName("双实例配置 + 无用户自定义 AgentHandler → 启动守卫通过")
    void dualInstances_noUserHandler_guardPasses() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "alpha".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "beta".equals(params.getAgentName())), any()))
                    .thenReturn(mockInitResult);

            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(EdpEngineConfiguration.class))
                    .withPropertyValues(
                            "deep-agent.instances.alpha.scenario=scenarios/alpha",
                            "deep-agent.instances.beta.scenario=scenarios/beta")
                    .run(context -> {
                        // 守卫通过 = 上下文未失败
                        assertThat(context).hasNotFailed();
                        // edpaExtHandler Bean 存在（EDPA 创建的默认 handler）
                        assertThat(context).hasBean("edpaExtHandler");
                    });
        }
    }

    /**
     * 创建 mock InitResult，包含 mock DeepAgent、AgentCard、DeepAgentConfig。
     *
     * @return 包含 mock DeepAgent、AgentCard、DeepAgentConfig 的 InitResult
     */
    private static EdpaExtHandler.InitResult createMockInitResult() {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        DeepAgent mockDeepAgent = mock(DeepAgent.class);
        AgentCard mockCard = mock(AgentCard.class);
        DeepAgentConfig mockConfig = mock(DeepAgentConfig.class);
        when(initResult.getDeepAgent()).thenReturn(mockDeepAgent);
        when(initResult.getAgentInstance()).thenReturn(new Object());
        when(mockDeepAgent.isInitialized()).thenReturn(true);
        when(mockDeepAgent.getCard()).thenReturn(mockCard);
        when(mockDeepAgent.getConfig()).thenReturn(mockConfig);
        return initResult;
    }
}
