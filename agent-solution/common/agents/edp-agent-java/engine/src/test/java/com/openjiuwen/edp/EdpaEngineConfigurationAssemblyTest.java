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

package com.openjiuwen.edp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.edp.assembly.EdpaAssemblyResult;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * T-06: EdpEngineConfiguration 单/多模式分流与 DFX Bean 来源测试.
 *
 * <p>验证设计文档 §4.2.2 的装配结果分流逻辑与验收项 P1-7：
 * <ul>
 *     <li>无 instances → 单实例路径 → {@code isMultiInstance()=false}，
 *         DFX Bean 来源=single InitResult</li>
 *     <li>有 instances → 多实例路径 → {@code isMultiInstance()=true}，
 *         DFX Bean 来源=首个实例 InitResult</li>
 *     <li>退让场景（用户自定义 AgentHandler Bean）→ EDPA 执行/DFX Bean 全部退让不注册</li>
 * </ul>
 *
 * <p>使用 {@link ApplicationContextRunner} 驱动 Spring 上下文，
 * 结合 {@link MockedStatic} mock {@link EdpaExtHandler#performInit} 静态方法，
 * 隔离 performInit 内部的 Governance 加载、HarnessFactory 创建等重依赖。</p>
 */
@DisplayName("T-06: EdpEngineConfiguration 单/多模式分流与 DFX Bean 来源")
class EdpaEngineConfigurationAssemblyTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(EdpEngineConfiguration.class));

    // ===== 单实例路径 =====

    @Test
    @DisplayName("无 instances → isMultiInstance()=false, DFX Bean 来源=single InitResult")
    void noInstances_singleInstancePath_dfxBeansFromSingleInitResult() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(any(), any()))
                    .thenReturn(mockInitResult);

            contextRunner.run(context -> {
                // edpaAssemblyResult 无条件注册
                assertThat(context).hasBean("edpaAssemblyResult");
                EdpaAssemblyResult result = context.getBean(EdpaAssemblyResult.class);
                assertThat(result.isMultiInstance()).isFalse();
                assertThat(result.getInstances()).isNull();
                assertThat(result.getDefaultInitResult()).isSameAs(mockInitResult);

                // edpaExtHandler Bean 存在（@ConditionalOnMissingBean 通过）
                assertThat(context).hasBean("edpaExtHandler");

                // DFX Bean 存在
                assertThat(context).hasBean("edpInitResult");
                assertThat(context).hasBean("edpAgentCard");
                assertThat(context).hasBean("edpDeepAgentConfig");

                // hostedAgentDefinitions 不存在（条件不匹配）
                assertThat(context).doesNotHaveBean("hostedAgentDefinitions");

                // DFX Bean 来源验证：edpInitResult = single InitResult
                EdpaExtHandler.InitResult dfxInitResult = context.getBean("edpInitResult",
                        EdpaExtHandler.InitResult.class);
                assertThat(dfxInitResult).isSameAs(mockInitResult);
            });
        }
    }

    // ===== 多实例路径 =====

    @Test
    @DisplayName("有 instances → isMultiInstance()=true, DFX Bean 来源=首个实例 InitResult")
    void withInstances_multiInstancePath_dfxBeansFromFirstInstance() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(any(), any()))
                    .thenReturn(mockInitResult);

            contextRunner
                    .withPropertyValues(
                            "deep-agent.instances.alpha.scenario=scenarios/alpha")
                    .run(context -> {
                        // edpaAssemblyResult 无条件注册
                        assertThat(context).hasBean("edpaAssemblyResult");
                        EdpaAssemblyResult result = context.getBean(EdpaAssemblyResult.class);
                        assertThat(result.isMultiInstance()).isTrue();
                        assertThat(result.getInstances()).hasSize(1);
                        assertThat(result.getInstances().get(0).getInstanceName())
                                .isEqualTo("alpha");

                        // edpaExtHandler Bean 存在（返回首个实例 handler）
                        assertThat(context).hasBean("edpaExtHandler");

                        // DFX Bean 存在
                        assertThat(context).hasBean("edpInitResult");
                        assertThat(context).hasBean("edpAgentCard");
                        assertThat(context).hasBean("edpDeepAgentConfig");

                        // hostedAgentDefinitions 存在（条件匹配）
                        assertThat(context).hasBean("hostedAgentDefinitions");

                        // DFX Bean 来源验证：edpInitResult = 首个实例 InitResult
                        EdpaExtHandler.InitResult dfxInitResult = context.getBean("edpInitResult",
                                EdpaExtHandler.InitResult.class);
                        assertThat(dfxInitResult).isSameAs(mockInitResult);
                    });
        }
    }

    // ===== 退让场景 =====

    @Test
    @DisplayName("用户自定义 AgentHandler Bean → EDPA 执行/DFX Bean 全部退让不注册")
    void userDefinedAgentHandler_edpaBeansBackoff() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(any(), any()))
                    .thenReturn(mockInitResult);

            // 用户配置在前，确保 @ConditionalOnMissingBean 评估时能发现用户 Bean
            new ApplicationContextRunner()
                    .withUserConfiguration(UserAgentHandlerConfig.class)
                    .withConfiguration(AutoConfigurations.of(EdpEngineConfiguration.class))
                    .run(context -> {
                        // edpaAssemblyResult 无条件注册
                        assertThat(context).hasBean("edpaAssemblyResult");

                        // 用户自定义 AgentHandler 存在
                        assertThat(context).hasBean("userAgentHandler");

                        // EDPA 执行 Bean 退让（@ConditionalOnMissingBean(AgentHandler.class) 不通过）
                        assertThat(context).doesNotHaveBean("edpaExtHandler");

                        // DFX Bean 退让
                        assertThat(context).doesNotHaveBean("edpInitResult");
                        assertThat(context).doesNotHaveBean("edpAgentCard");
                        assertThat(context).doesNotHaveBean("edpDeepAgentConfig");

                        // hostedAgentDefinitions 不存在（无 instances，条件不匹配）
                        assertThat(context).doesNotHaveBean("hostedAgentDefinitions");
                    });
        }
    }

    /** 用户自定义 AgentHandler 配置（模拟用户自带 handler 场景） */
    @Configuration(proxyBeanMethods = false)
    static class UserAgentHandlerConfig {
        @Bean
        AgentHandler userAgentHandler() {
            return mock(AgentHandler.class);
        }
    }

    /**
     * 创建 mock InitResult，包含 mock DeepAgent（isInitialized=true）、
     * mock AgentCard、mock DeepAgentConfig 和 mock agentInstance.
     *
     * @return mock InitResult 对象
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
