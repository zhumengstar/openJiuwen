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
 * T-07: 用户自定义 AgentHandler Bean 退让/冲突测试.
 *
 * <p>验证设计文档 §4.2.2 的退让机制与验收项 P1-8：
 * <ul>
 *     <li>用户 AgentHandler Bean + 无 instances → 用户 handler 存在、EDPA 执行/DFX Bean 退让不注册</li>
 *     <li>用户 AgentHandler Bean + 有 instances → 启动失败 {@code EDPA_HOSTED_CONFIG_CONFLICT}</li>
 * </ul>
 *
 * <p>退让机制：EDPA 的 {@code edpaExtHandler}、DFX Bean 均标注
 * {@code @ConditionalOnMissingBean(AgentHandler.class)}，当用户自定义 AgentHandler Bean 存在时退让。
 * 冲突检测：{@code edpaMultiInstanceGuard} 在 instances 非空时检测
 * 用户自定义 AgentHandler（非 EdpaExtHandler）→ fail-fast。</p>
 */
@DisplayName("T-07: 用户自定义 AgentHandler Bean 退让/冲突")
class EdpaBackoffInteractionTest {
    // ===== 退让场景：用户 AgentHandler + 无 instances =====
    @Test
    @DisplayName("用户 AgentHandler + 无 instances → 用户 handler 存在, EDPA 执行/DFX Bean 退让")
    void userHandler_noInstances_edpaBeansBackoff() {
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
                        EdpaAssemblyResult result = context.getBean(EdpaAssemblyResult.class);
                        assertThat(result.isMultiInstance()).isFalse();

                        // 用户自定义 AgentHandler 存在
                        assertThat(context).hasBean("userAgentHandler");
                        assertThat(context.getBean("userAgentHandler")).isInstanceOf(AgentHandler.class);

                        // EDPA 执行 Bean 退让
                        assertThat(context).doesNotHaveBean("edpaExtHandler");

                        // DFX Bean 退让
                        assertThat(context).doesNotHaveBean("edpInitResult");
                        assertThat(context).doesNotHaveBean("edpAgentCard");
                        assertThat(context).doesNotHaveBean("edpDeepAgentConfig");

                        // hostedAgentDefinitions 不存在（无 instances）
                        assertThat(context).doesNotHaveBean("hostedAgentDefinitions");
                    });
        }
    }

    // ===== 冲突场景：用户 AgentHandler + 有 instances =====

    @Test
    @DisplayName("用户 AgentHandler + 有 instances → 启动失败 EDPA_HOSTED_CONFIG_CONFLICT")
    void userHandler_withInstances_startupFailsWithConflict() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(any(), any()))
                    .thenReturn(mockInitResult);

            new ApplicationContextRunner()
                    .withUserConfiguration(UserAgentHandlerConfig.class)
                    .withConfiguration(AutoConfigurations.of(EdpEngineConfiguration.class))
                    .withPropertyValues(
                            "deep-agent.instances.alpha.scenario=scenarios/alpha")
                    .run(context -> {
                        // 上下文启动失败
                        assertThat(context).hasFailed();
                        assertThat(context.getStartupFailure())
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("EDPA_HOSTED_CONFIG_CONFLICT");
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
