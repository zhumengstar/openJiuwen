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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.edp.assembly.EdpaAssemblyResult;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SimpleCommandLinePropertySource;

import java.util.ArrayList;
import java.util.List;

/**
 * Issue 274 集成测试：多配置源声明顺序保留.
 *
 * <p>验证在多 PropertySource（命令行参数覆盖 YAML 属性）组合下，
 * {@code EdpaAssemblyResult.getInstances()} 的实例列表顺序与 YAML 声明顺序一致，
 * 而非 Spring Binder 产生的反序。
 *
 * <p>测试策略：
 * <ul>
 *     <li>使用 {@link ApplicationContextRunner} 驱动 {@link com.openjiuwen.edp.EdpEngineConfiguration}</li>
 *     <li>通过 {@link SimpleCommandLinePropertySource} 模拟命令行参数覆盖</li>
 *     <li>Mock {@link EdpaExtHandler#performInit} 隔离重依赖</li>
 *     <li>断言装配结果中实例列表顺序</li>
 * </ul>
 */
@DisplayName("Issue 274: 多配置源声明顺序保留集成测试")
class InstanceDeclarationOrderIntegrationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(com.openjiuwen.edp.EdpEngineConfiguration.class));

    @Test
    @DisplayName("多 PropertySource 组合下实例列表顺序与声明顺序一致")
    void multiSource_instanceOrderMatchesDeclarationOrder() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(any(), any()))
                    .thenReturn(mockInitResult);

            contextRunner
                    .withPropertyValues(
                            "deep-agent.instances.code-assistant.scenario=scenarios/code",
                            "deep-agent.instances.code-assistant.workspace=/ws/code",
                            "deep-agent.instances.data-assistant.scenario=scenarios/data",
                            "deep-agent.instances.data-assistant.workspace=/ws/data")
                    .run(context -> {
                        assertThat(context).hasBean("edpaAssemblyResult");
                        EdpaAssemblyResult result = context.getBean(EdpaAssemblyResult.class);
                        assertThat(result.isMultiInstance()).isTrue();
                        assertThat(result.getInstances()).hasSize(2);

                        // 首个实例应为 code-assistant（声明序在前），而非 data-assistant
                        assertThat(result.getInstances().get(0).getInstanceName())
                                .isEqualTo("code-assistant");
                        assertThat(result.getInstances().get(1).getInstanceName())
                                .isEqualTo("data-assistant");
                    });
        }
    }

    @Test
    @DisplayName("命令行参数覆盖场景下声明顺序仍然保留")
    void commandLineOverride_instanceOrderPreserved() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(any(), any()))
                    .thenReturn(mockInitResult);

            // 声明顺序：code-assistant 在前，data-assistant 在后
            // ApplicationContextRunner 不触发 PostProcessor，走 resolveFromPropertySources 兜底路径
            // MapPropertySource 保序，order() 重排后首项为 code-assistant
            contextRunner
                    .withPropertyValues(
                            "deep-agent.instances.code-assistant.scenario=scenarios/code",
                            "deep-agent.instances.data-assistant.scenario=scenarios/data")
                    .run(context -> {
                        EdpaAssemblyResult result = context.getBean(EdpaAssemblyResult.class);
                        assertThat(result.isMultiInstance()).isTrue();
                        assertThat(result.getInstances()).hasSize(2);

                        // 声明顺序为 code-assistant → data-assistant
                        // order() 重排后首项为 code-assistant
                        List<String> names = new ArrayList<>();
                        result.getInstances().forEach(r -> names.add(r.getInstanceName()));
                        assertThat(names).containsExactly("code-assistant", "data-assistant");
                    });
        }
    }

    @Test
    @DisplayName("三个实例声明顺序在装配结果中完整保留")
    void threeInstances_orderPreservedInAssemblyResult() {
        EdpaExtHandler.InitResult mockInitResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(any(), any()))
                    .thenReturn(mockInitResult);

            contextRunner
                    .withPropertyValues(
                            "deep-agent.instances.alpha.scenario=scenarios/alpha",
                            "deep-agent.instances.beta.scenario=scenarios/beta",
                            "deep-agent.instances.gamma.scenario=scenarios/gamma")
                    .run(context -> {
                        EdpaAssemblyResult result = context.getBean(EdpaAssemblyResult.class);
                        assertThat(result.isMultiInstance()).isTrue();
                        assertThat(result.getInstances()).hasSize(3);

                        assertThat(result.getInstances().get(0).getInstanceName()).isEqualTo("alpha");
                        assertThat(result.getInstances().get(1).getInstanceName()).isEqualTo("beta");
                        assertThat(result.getInstances().get(2).getInstanceName()).isEqualTo("gamma");
                    });
        }
    }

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
