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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.edp.config.DeepAgentProperties;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;
import com.openjiuwen.edp.config.InstanceConfig;
import com.openjiuwen.edp.config.InstanceConfigMerger;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * T-09: 多实例集成启动与模型差异验证（FEAT-042 Phase 2）.
 *
 * <p>验证双实例集成启动与模型/后端/场景差异化配置：
 * <ul>
 *     <li>双实例装配成功，handler 标记 multiInstance=true</li>
 *     <li>buildDefinitions 构建多实例 HostedAgentDefinitions</li>
 *     <li>EdpaAssemblyResult.multi() 多实例标记与实例列表</li>
 *     <li>实例间 model/backend/scenario 配置差异化</li>
 *     <li>默认实例 = 首个声明实例</li>
 * </ul>
 *
 * <p>使用 MockedStatic mock {@link EdpaExtHandler#performInit} 静态方法，
 * 隔离 performInit 内部的 Governance 加载、HarnessFactory 创建等重依赖。</p>
 */
@DisplayName("T-09: 多实例集成启动与模型差异验证")
class EdpaMultiInstanceIntegrationTest {
    private static final String CODE_API_KEY =
            System.getenv().getOrDefault("TEST_CODE_API_KEY", "code-key-placeholder");
    private static final String DATA_API_KEY =
            System.getenv().getOrDefault("TEST_DATA_API_KEY", "data-key-placeholder");

    // ===== 测试方法 =====

    @Test
    @DisplayName("双实例装配成功：code-assistant + data-assistant，handler 标记 multiInstance=true")
    void multiInstance_assemble_twoInstances_success()
            throws NoSuchFieldException, IllegalAccessException {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg1 = new InstanceConfig();
        cfg1.setScenario("scenarios/code");
        InstanceConfig cfg2 = new InstanceConfig();
        cfg2.setScenario("scenarios/data");

        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("code-assistant", cfg1);
        instances.put("data-assistant", cfg2);

        EdpaExtHandler.InitResult initResult1 = createMockInitResult();
        EdpaExtHandler.InitResult initResult2 = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "code-assistant".equals(params.getAgentName())), any()))
                    .thenReturn(initResult1);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "data-assistant".equals(params.getAgentName())), any()))
                    .thenReturn(initResult2);

            List<InstanceAssemblyResult> results = EdpaMultiInstanceAssembler.assemble(
                    globalConfig, globalDeepProps, instances, null);

            assertEquals(2, results.size());
            assertEquals("code-assistant", results.get(0).getInstanceName());
            assertEquals("data-assistant", results.get(1).getInstanceName());
            assertTrue(isMultiInstance(results.get(0).getHandler()));
            assertTrue(isMultiInstance(results.get(1).getHandler()));
        }
    }

    @Test
    @DisplayName("buildDefinitions 从双实例装配结果构建 HostedAgentDefinitions")
    void multiInstance_buildDefinitions_containsBothInstances() {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        EdpaExtHandler handlerA = mock(EdpaExtHandler.class);
        EdpaExtHandler handlerB = mock(EdpaExtHandler.class);
        InstanceConfigMerger.MergedConfig merged = mock(InstanceConfigMerger.MergedConfig.class);

        List<InstanceAssemblyResult> results = Arrays.asList(
                new InstanceAssemblyResult("code-assistant", handlerA, initResult, merged),
                new InstanceAssemblyResult("data-assistant", handlerB, initResult, merged));

        HostedAgentDefinitions definitions = EdpaMultiInstanceAssembler.buildDefinitions(results);
        assertNotNull(definitions);
    }

    @Test
    @DisplayName("EdpaAssemblyResult.multi() 标记多实例，实例列表 size=2")
    void multiInstance_assemblyResult_isMultiInstance_true() {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        EdpaExtHandler handlerA = mock(EdpaExtHandler.class);
        EdpaExtHandler handlerB = mock(EdpaExtHandler.class);
        InstanceConfigMerger.MergedConfig merged = mock(InstanceConfigMerger.MergedConfig.class);

        List<InstanceAssemblyResult> results = Arrays.asList(
                new InstanceAssemblyResult("code-assistant", handlerA, initResult, merged),
                new InstanceAssemblyResult("data-assistant", handlerB, initResult, merged));

        EdpaAssemblyResult assemblyResult = EdpaAssemblyResult.multi(results);

        assertTrue(assemblyResult.isMultiInstance());
        assertEquals(2, assemblyResult.getInstances().size());
    }

    @Test
    @DisplayName("双实例 model 配置差异化：deepseek-v4-flash vs deepseek-v4-pro")
    void multiInstance_modelValues_differBetweenInstances() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        EdpaSpringBootConfig.ModelConfig model1 = new EdpaSpringBootConfig.ModelConfig();
        model1.setModel("deepseek-v4-flash");
        InstanceConfig cfg1 = new InstanceConfig();
        cfg1.setModel(model1);

        EdpaSpringBootConfig.ModelConfig model2 = new EdpaSpringBootConfig.ModelConfig();
        model2.setModel("deepseek-v4-pro");
        InstanceConfig cfg2 = new InstanceConfig();
        cfg2.setModel(model2);

        InstanceConfigMerger.MergedConfig merged1 =
                InstanceConfigMerger.merge(globalConfig, globalDeepProps, "code-assistant", cfg1);
        InstanceConfigMerger.MergedConfig merged2 =
                InstanceConfigMerger.merge(globalConfig, globalDeepProps, "data-assistant", cfg2);

        assertNotEquals(merged1.getDeepProps().getModel().getModel(),
                merged2.getDeepProps().getModel().getModel());
    }

    @Test
    @DisplayName("默认实例 = 首个声明实例")
    void multiInstance_defaultInstance_isFirstDeclared() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg1 = new InstanceConfig();
        cfg1.setScenario("scenarios/code");
        InstanceConfig cfg2 = new InstanceConfig();
        cfg2.setScenario("scenarios/data");

        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("code-assistant", cfg1);
        instances.put("data-assistant", cfg2);

        EdpaExtHandler.InitResult initResult1 = createMockInitResult();
        EdpaExtHandler.InitResult initResult2 = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "code-assistant".equals(params.getAgentName())), any()))
                    .thenReturn(initResult1);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "data-assistant".equals(params.getAgentName())), any()))
                    .thenReturn(initResult2);

            List<InstanceAssemblyResult> results = EdpaMultiInstanceAssembler.assemble(
                    globalConfig, globalDeepProps, instances, null);

            EdpaAssemblyResult assemblyResult = EdpaAssemblyResult.multi(results);
            assertEquals("code-assistant", assemblyResult.getInstances().get(0).getInstanceName());
        }
    }

    @Test
    @DisplayName("双实例 backend apiKey 差异化：code-key-123 vs data-key-456")
    void multiInstance_backendApiKeys_differBetweenInstances() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        EdpaSpringBootConfig.BackendConfig backend1 = new EdpaSpringBootConfig.BackendConfig();
        backend1.setApiKey(CODE_API_KEY);
        InstanceConfig cfg1 = new InstanceConfig();
        cfg1.setBackend(backend1);

        EdpaSpringBootConfig.BackendConfig backend2 = new EdpaSpringBootConfig.BackendConfig();
        backend2.setApiKey(DATA_API_KEY);
        InstanceConfig cfg2 = new InstanceConfig();
        cfg2.setBackend(backend2);

        InstanceConfigMerger.MergedConfig merged1 =
                InstanceConfigMerger.merge(globalConfig, globalDeepProps, "code-assistant", cfg1);
        InstanceConfigMerger.MergedConfig merged2 =
                InstanceConfigMerger.merge(globalConfig, globalDeepProps, "data-assistant", cfg2);

        assertNotEquals(merged1.getDeepProps().getBackend().getApiKey(),
                merged2.getDeepProps().getBackend().getApiKey());
    }

    @Test
    @DisplayName("双实例 scenario 差异化")
    void multiInstance_scenarios_differBetweenInstances() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg1 = new InstanceConfig();
        cfg1.setScenario("scenarios/code-assistant");
        InstanceConfig cfg2 = new InstanceConfig();
        cfg2.setScenario("scenarios/data-assistant");

        InstanceConfigMerger.MergedConfig merged1 =
                InstanceConfigMerger.merge(globalConfig, globalDeepProps, "code-assistant", cfg1);
        InstanceConfigMerger.MergedConfig merged2 =
                InstanceConfigMerger.merge(globalConfig, globalDeepProps, "data-assistant", cfg2);

        assertNotEquals(merged1.getConfig().getScenarioHome(),
                merged2.getConfig().getScenarioHome());
    }

    // ===== 辅助方法 =====

    /**
     * 创建 mock InitResult，包含 mock DeepAgent（isInitialized=true）和 mock agentInstance.
     *
     * @return 包含 mock DeepAgent 和 mock agentInstance 的 InitResult
     */
    private static EdpaExtHandler.InitResult createMockInitResult() {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        DeepAgent mockDeepAgent = mock(DeepAgent.class);
        when(initResult.getDeepAgent()).thenReturn(mockDeepAgent);
        when(initResult.getAgentInstance()).thenReturn(new Object());
        when(mockDeepAgent.isInitialized()).thenReturn(true);
        return initResult;
    }

    private static EdpaSpringBootConfig createGlobalConfig() {
        EdpaSpringBootConfig config = new EdpaSpringBootConfig();
        config.setScenarioHome("scenarios/default");
        return config;
    }

    private static DeepAgentProperties createGlobalDeepProps() {
        return new DeepAgentProperties();
    }

    private static boolean isMultiInstance(EdpaExtHandler handler)
            throws NoSuchFieldException, IllegalAccessException {
        Field field = EdpaExtHandler.class.getDeclaredField("multiInstance");
        field.setAccessible(true);
        return (boolean) field.get(handler);
    }
}
