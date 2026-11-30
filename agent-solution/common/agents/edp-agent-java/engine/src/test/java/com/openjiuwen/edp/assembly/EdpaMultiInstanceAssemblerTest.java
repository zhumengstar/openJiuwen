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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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
 * T-04: EdpaMultiInstanceAssembler 装配/回滚/默认实例/装配顺序/标记多实例测试.
 *
 * <p>验证设计文档 §4.1.3 的核心装配行为：
 * <ul>
 *     <li>按声明顺序逐实例装配</li>
 *     <li>任一实例失败 → 全量回滚 + EDPA_INSTANCE_ASSEMBLY_FAILED</li>
 *     <li>首个声明实例 = 默认实例</li>
 *     <li>handler 标记 multiInstance=true</li>
 *     <li>handler.applyInitResult 正确应用初始化产物</li>
 * </ul>
 *
 * <p>使用 MockedStatic mock {@link EdpaExtHandler#performInit} 静态方法，
 * 隔离 performInit 内部的 Governance 加载、HarnessFactory 创建等重依赖。</p>
 */
@DisplayName("T-04: EdpaMultiInstanceAssembler 装配/回滚/默认实例")
class EdpaMultiInstanceAssemblerTest {
    // ===== 装配成功 =====
    @Test
    @DisplayName("两个实例按声明顺序装配成功，结果列表保持顺序")
    void assemble_twoInstances_returnsResultsInOrder() {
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
            assertSame(initResult1, results.get(0).getInitResult());
            assertSame(initResult2, results.get(1).getInitResult());
        }
    }

    @Test
    @DisplayName("单个实例装配成功，返回含 1 个结果的列表")
    void assemble_singleInstance_returnsOneResult() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg = new InstanceConfig();
        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("solo-agent", cfg);

        EdpaExtHandler.InitResult initResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "solo-agent".equals(params.getAgentName())), any()))
                    .thenReturn(initResult);

            List<InstanceAssemblyResult> results = EdpaMultiInstanceAssembler.assemble(
                    globalConfig, globalDeepProps, instances, null);

            assertEquals(1, results.size());
            assertEquals("solo-agent", results.get(0).getInstanceName());
            assertSame(initResult, results.get(0).getInitResult());
        }
    }

    @Test
    @DisplayName("空 instances Map 返回空列表（不触发校验异常）")
    void assemble_emptyInstances_returnsEmptyList() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();
        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            List<InstanceAssemblyResult> results = EdpaMultiInstanceAssembler.assemble(
                    globalConfig, globalDeepProps, instances, null);

            assertTrue(results.isEmpty());
        }
    }

    // ===== 装配失败与回滚 =====

    @Test
    @DisplayName("第二个实例装配失败时抛出 IllegalStateException 含 EDPA_INSTANCE_ASSEMBLY_FAILED")
    void assemble_secondInstanceFails_throwsAssemblyFailed() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg1 = new InstanceConfig();
        InstanceConfig cfg2 = new InstanceConfig();

        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("alpha", cfg1);
        instances.put("beta", cfg2);

        EdpaExtHandler.InitResult initResult1 = createMockInitResult();
        IllegalStateException failureCause = new IllegalStateException("init beta failed");

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "alpha".equals(params.getAgentName())), any()))
                    .thenReturn(initResult1);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "beta".equals(params.getAgentName())), any()))
                    .thenThrow(failureCause);

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> EdpaMultiInstanceAssembler.assemble(
                            globalConfig, globalDeepProps, instances, null));

            assertTrue(ex.getMessage().contains("EDPA_INSTANCE_ASSEMBLY_FAILED"));
            assertSame(failureCause, ex.getCause());
        }
    }

    @Test
    @DisplayName("装配失败时已装配实例的 DeepAgent.destroy() 被调用（回滚）")
    void assemble_failure_rollback_callsDestroy() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg1 = new InstanceConfig();
        InstanceConfig cfg2 = new InstanceConfig();

        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("alpha", cfg1);
        instances.put("beta", cfg2);

        // 为第一个实例创建 mock DeepAgent（isInitialized=true → destroy 应被调用）
        DeepAgent mockDeepAgent1 = mock(DeepAgent.class);
        EdpaExtHandler.InitResult initResult1 = mock(EdpaExtHandler.InitResult.class);
        when(initResult1.getDeepAgent()).thenReturn(mockDeepAgent1);
        when(initResult1.getAgentInstance()).thenReturn(new Object());
        when(mockDeepAgent1.isInitialized()).thenReturn(true);

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "alpha".equals(params.getAgentName())), any()))
                    .thenReturn(initResult1);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "beta".equals(params.getAgentName())), any()))
                    .thenThrow(new IllegalStateException("beta init failure"));

            assertThrows(IllegalStateException.class,
                    () -> EdpaMultiInstanceAssembler.assemble(
                            globalConfig, globalDeepProps, instances, null));

            // 回滚应调用 destroy（stop() 在 try-catch 中，即使抛异常也不阻止外层异常传播）
            // 注意：stop() 和 destroy() 在同一 try 块中，stop() 不抛时 destroy() 必被调用
            verify(mockDeepAgent1).destroy();
        }
    }

    @Test
    @DisplayName("装配失败时未装配实例的 DeepAgent 不被调用")
    void assemble_failure_rollback_doesNotCallDestroyForUnassembled() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg1 = new InstanceConfig();
        InstanceConfig cfg2 = new InstanceConfig();
        InstanceConfig cfg3 = new InstanceConfig();

        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("alpha", cfg1);
        instances.put("beta", cfg2);
        instances.put("gamma", cfg3);

        EdpaExtHandler.InitResult initResult1 = createMockInitResult();
        DeepAgent mockDeepAgent1 = initResult1.getDeepAgent();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "alpha".equals(params.getAgentName())), any()))
                    .thenReturn(initResult1);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "beta".equals(params.getAgentName())), any()))
                    .thenThrow(new IllegalStateException("beta failed"));
            // gamma 的 performInit 不应被调用

            assertThrows(IllegalStateException.class,
                    () -> EdpaMultiInstanceAssembler.assemble(
                            globalConfig, globalDeepProps, instances, null));

            // gamma 实例未装配，performInit 不应被调用
            mocked.verify(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "gamma".equals(params.getAgentName())), any()), never());
        }
    }

    // ===== markMultiInstance 标记 =====

    @Test
    @DisplayName("装配后 handler 的 multiInstance 标记为 true")
    void assemble_marksHandlerMultiInstance()
            throws NoSuchFieldException, IllegalAccessException {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg = new InstanceConfig();
        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("marked-agent", cfg);

        EdpaExtHandler.InitResult initResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "marked-agent".equals(params.getAgentName())), any()))
                    .thenReturn(initResult);

            List<InstanceAssemblyResult> results = EdpaMultiInstanceAssembler.assemble(
                    globalConfig, globalDeepProps, instances, null);

            assertTrue(isMultiInstance(results.get(0).getHandler()));
        }
    }

    // ===== applyInitResult 应用 =====

    @Test
    @DisplayName("装配后 handler.getDeepAgent() 返回 InitResult 中的 DeepAgent")
    void assemble_appliesInitResultToHandler() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg = new InstanceConfig();
        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("init-check", cfg);

        DeepAgent mockDeepAgent = mock(DeepAgent.class);
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        when(initResult.getDeepAgent()).thenReturn(mockDeepAgent);
        when(initResult.getAgentInstance()).thenReturn(new Object());

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "init-check".equals(params.getAgentName())), any()))
                    .thenReturn(initResult);

            List<InstanceAssemblyResult> results = EdpaMultiInstanceAssembler.assemble(
                    globalConfig, globalDeepProps, instances, null);

            assertSame(mockDeepAgent, results.get(0).getHandler().getDeepAgent());
        }
    }

    // ===== MergedConfig 透传 =====

    @Test
    @DisplayName("装配结果包含 InstanceConfigMerger.MergedConfig")
    void assemble_resultContainsMergedConfig() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg = new InstanceConfig();
        cfg.setScenario("scenarios/custom");
        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("merged-check", cfg);

        EdpaExtHandler.InitResult initResult = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "merged-check".equals(params.getAgentName())), any()))
                    .thenReturn(initResult);

            List<InstanceAssemblyResult> results = EdpaMultiInstanceAssembler.assemble(
                    globalConfig, globalDeepProps, instances, null);

            InstanceConfigMerger.MergedConfig merged = results.get(0).getMergedConfig();
            assertNotNull(merged);
            // 实例声明 scenario 覆盖全局
            assertEquals("scenarios/custom", merged.getConfig().getScenarioHome());
            // workspace 未声明 → 推导 workspaces/<实例名>
            assertEquals("workspaces/merged-check", merged.getWorkspacePath());
        }
    }

    @Test
    @DisplayName("buildDefinitions 从装配结果构建 HostedAgentDefinitions（不抛异常）")
    void buildDefinitions_returnsNonNull() {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        EdpaExtHandler handlerA = mock(EdpaExtHandler.class);
        EdpaExtHandler handlerB = mock(EdpaExtHandler.class);
        InstanceConfigMerger.MergedConfig merged = mock(InstanceConfigMerger.MergedConfig.class);

        List<InstanceAssemblyResult> results = Arrays.asList(
                new InstanceAssemblyResult("agent-a", handlerA, initResult, merged),
                new InstanceAssemblyResult("agent-b", handlerB, initResult, merged));

        assertNotNull(EdpaMultiInstanceAssembler.buildDefinitions(results));
    }

    @Test
    @DisplayName("buildDefinitions 空列表抛 IllegalArgumentException（至少需要一个实例）")
    void buildDefinitions_emptyList_throwsIllegalArgument() {
        assertThrows(IllegalArgumentException.class,
                () -> EdpaMultiInstanceAssembler.buildDefinitions(List.of()));
    }

    // ===== ER-11: 实例重复构建防御 =====

    @Test
    @DisplayName("HostedAgentDefinitions.Builder.add() 重复 ID 抛 IllegalArgumentException（防御性校验）")
    void builder_add_duplicateId_throwsIllegalArgument() {
        EdpaExtHandler handlerA = mock(EdpaExtHandler.class);
        EdpaExtHandler handlerB = mock(EdpaExtHandler.class);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> HostedAgentDefinitions.builder()
                        .add("dup-agent", handlerA)
                        .add("dup-agent", handlerB));

        assertTrue(ex.getMessage().contains("Duplicate hosted agent ID: dup-agent"));
    }

    @Test
    @DisplayName("buildDefinitions 重复实例 ID 抛 IllegalArgumentException（防御性校验）")
    void buildDefinitions_duplicateId_throwsIllegalArgument() {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        EdpaExtHandler handlerA = mock(EdpaExtHandler.class);
        EdpaExtHandler handlerB = mock(EdpaExtHandler.class);
        InstanceConfigMerger.MergedConfig merged = mock(InstanceConfigMerger.MergedConfig.class);

        List<InstanceAssemblyResult> results = Arrays.asList(
                new InstanceAssemblyResult("dup-agent", handlerA, initResult, merged),
                new InstanceAssemblyResult("dup-agent", handlerB, initResult, merged));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> EdpaMultiInstanceAssembler.buildDefinitions(results));

        assertTrue(ex.getMessage().contains("Duplicate hosted agent ID: dup-agent"));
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
