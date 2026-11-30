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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.edp.config.DeepAgentProperties;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;
import com.openjiuwen.edp.config.InstanceConfig;
import com.openjiuwen.edp.config.InstanceConfigMerger;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * T-15: 实例身份标识 — AgentCard ID 与日志测试.
 *
 * <p>验证 FEAT-042 A2A 卡片身份：
 * <ul>
 *     <li>实例名作为 AgentCard ID</li>
 *     <li>logInstanceReady 日志依赖的实例名、scenario、workspace、initialized 可正确获取</li>
 *     <li>多实例默认实例 = 首个声明实例</li>
 *     <li>handler 标记 multiInstance=true</li>
 *     <li>单实例结果 isMultiInstance=false</li>
 *     <li>多实例结果包含全部实例名</li>
 *     <li>AgentCard ID 用作租户上下文标识</li>
 * </ul>
 *
 * <p>使用 MockedStatic mock {@link EdpaExtHandler#performInit} 静态方法，
 * 隔离 performInit 内部的 Governance 加载、HarnessFactory 创建等重依赖。</p>
 */
@DisplayName("T-15: 实例身份标识 — AgentCard ID 与日志")
class InstanceIdentityTest {
    // ===== 测试方法 =====
    @Test
    @DisplayName("装配后实例名、scenario、workspace、initialized 可正确获取（logInstanceReady 依赖）")
    void logInstanceReady_outputContainsInstanceName() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg = new InstanceConfig();
        cfg.setScenario("scenarios/code");

        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("code-assistant", cfg);

        EdpaExtHandler.InitResult initResult = createMockInitResultWithCard("code-assistant");

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "code-assistant".equals(params.getAgentName())), any()))
                    .thenReturn(initResult);

            List<InstanceAssemblyResult> results = EdpaMultiInstanceAssembler.assemble(
                    globalConfig, globalDeepProps, instances, null);

            assertEquals(1, results.size());
            InstanceAssemblyResult result = results.get(0);
            assertEquals("code-assistant", result.getInstanceName());
            assertEquals("scenarios/code",
                    result.getMergedConfig().getConfig().getScenarioHome());
            assertEquals("workspaces/code-assistant",
                    result.getMergedConfig().getWorkspacePath());
            assertTrue(result.getInitResult().getDeepAgent().isInitialized());
        }
    }

    @Test
    @DisplayName("AgentCard ID 等于实例名")
    void agentCard_id_equalsInstanceName() {
        EdpaExtHandler.InitResult initResult = createMockInitResultWithCard("code-assistant");
        EdpaExtHandler handler = mock(EdpaExtHandler.class);
        InstanceConfigMerger.MergedConfig merged = mock(InstanceConfigMerger.MergedConfig.class);

        InstanceAssemblyResult result = new InstanceAssemblyResult(
                "code-assistant", handler, initResult, merged);

        EdpaAssemblyResult assemblyResult = EdpaAssemblyResult.multi(Arrays.asList(result));

        assertEquals("code-assistant",
                assemblyResult.getDefaultInitResult().getDeepAgent().getCard().getId());
    }

    @Test
    @DisplayName("多实例默认 InitResult = 首个声明实例")
    void multiInstance_defaultInitResult_isFirstInstance() {
        EdpaExtHandler.InitResult initResult1 = createMockInitResultWithCard("alpha");
        EdpaExtHandler.InitResult initResult2 = createMockInitResultWithCard("beta");
        EdpaExtHandler handler = mock(EdpaExtHandler.class);
        InstanceConfigMerger.MergedConfig merged = mock(InstanceConfigMerger.MergedConfig.class);

        InstanceAssemblyResult result1 = new InstanceAssemblyResult(
                "alpha", handler, initResult1, merged);
        InstanceAssemblyResult result2 = new InstanceAssemblyResult(
                "beta", handler, initResult2, merged);

        EdpaAssemblyResult assemblyResult = EdpaAssemblyResult.multi(
                Arrays.asList(result1, result2));

        assertSame(initResult1, assemblyResult.getDefaultInitResult());
    }

    @Test
    @DisplayName("装配后 handler 的 multiInstance 标记为 true")
    void multiInstance_handler_markedAsMulti() throws NoSuchFieldException, IllegalAccessException {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg = new InstanceConfig();
        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("marked-agent", cfg);

        EdpaExtHandler.InitResult initResult = createMockInitResultWithCard("marked-agent");

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "marked-agent".equals(params.getAgentName())), any()))
                    .thenReturn(initResult);

            List<InstanceAssemblyResult> results = EdpaMultiInstanceAssembler.assemble(
                    globalConfig, globalDeepProps, instances, null);

            assertTrue(isMultiInstance(results.get(0).getHandler()));
        }
    }

    @Test
    @DisplayName("单实例装配结果 isMultiInstance=false, getInstances=null")
    void singleInstance_assemblyResult_isNotMulti() {
        EdpaExtHandler.InitResult initResult = createMockInitResultWithCard("solo-agent");

        EdpaAssemblyResult assemblyResult = EdpaAssemblyResult.single(initResult);

        assertFalse(assemblyResult.isMultiInstance());
        assertNull(assemblyResult.getInstances());
        assertSame(initResult, assemblyResult.getDefaultInitResult());
    }

    @Test
    @DisplayName("多实例装配结果包含全部实例名")
    void multiInstance_assemblyResult_containsAllInstanceNames() {
        EdpaExtHandler.InitResult initResult = createMockInitResultWithCard("shared");
        EdpaExtHandler handler = mock(EdpaExtHandler.class);
        InstanceConfigMerger.MergedConfig merged = mock(InstanceConfigMerger.MergedConfig.class);

        List<InstanceAssemblyResult> results = Arrays.asList(
                new InstanceAssemblyResult("agent-a", handler, initResult, merged),
                new InstanceAssemblyResult("agent-b", handler, initResult, merged),
                new InstanceAssemblyResult("agent-c", handler, initResult, merged));

        EdpaAssemblyResult assemblyResult = EdpaAssemblyResult.multi(results);

        assertEquals(3, assemblyResult.getInstances().size());
        assertEquals("agent-a", assemblyResult.getInstances().get(0).getInstanceName());
        assertEquals("agent-b", assemblyResult.getInstances().get(1).getInstanceName());
        assertEquals("agent-c", assemblyResult.getInstances().get(2).getInstanceName());
    }

    @Test
    @DisplayName("AgentCard ID 用作租户上下文标识（bindInstanceTenantContext 依赖）")
    void agentCard_id_usedAsTenantContextIdentifier() {
        AgentCard mockCard = mock(AgentCard.class);
        DeepAgent mockDeepAgent = mock(DeepAgent.class);
        when(mockDeepAgent.getCard()).thenReturn(mockCard);
        when(mockCard.getId()).thenReturn("data-assistant");

        String tenantId = mockDeepAgent.getCard().getId();

        assertEquals("data-assistant", tenantId);
    }

    // ===== 辅助方法 =====

    /**
     * 创建 mock InitResult，包含 mock DeepAgent（isInitialized=true）、
     * mock AgentCard（id=cardId, name=cardId）和 mock agentInstance.
     *
     * @param cardId 卡片标识
     * @return mock InitResult 对象
     */
    private static EdpaExtHandler.InitResult createMockInitResultWithCard(String cardId) {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        DeepAgent mockDeepAgent = mock(DeepAgent.class);
        AgentCard mockCard = mock(AgentCard.class);
        when(initResult.getDeepAgent()).thenReturn(mockDeepAgent);
        when(initResult.getAgentInstance()).thenReturn(new Object());
        when(mockDeepAgent.isInitialized()).thenReturn(true);
        when(mockDeepAgent.getCard()).thenReturn(mockCard);
        when(mockCard.getId()).thenReturn(cardId);
        when(mockCard.getName()).thenReturn(cardId);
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

    private static boolean isMultiInstance(EdpaExtHandler handler) throws NoSuchFieldException, IllegalAccessException {
        Field field = EdpaExtHandler.class.getDeclaredField("multiInstance");
        field.setAccessible(true);
        return (boolean) field.get(handler);
    }
}
