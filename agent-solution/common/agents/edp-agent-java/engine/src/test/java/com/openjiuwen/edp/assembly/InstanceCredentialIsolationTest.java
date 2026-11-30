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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.util.LinkedHashMap;

/**
 * T-12: 凭据隔离 — apiKey 不跨实例泄露.
 *
 * <p>Phase 2 测试（FEAT-042），验证多实例场景下 apiKey 的隔离性：
 * <ul>
 *     <li>装配失败时异常消息不包含其他实例的 apiKey</li>
 *     <li>独立合并后的配置不包含其他实例的 apiKey</li>
 *     <li>不同实例的 apiKey 在合并后被正确保留</li>
 *     <li>回滚路径不泄露 apiKey</li>
 *     <li>三实例场景下失败实例不泄露已成功实例的 apiKey</li>
 * </ul>
 */
@DisplayName("T-12: 凭据隔离 — apiKey 不跨实例泄露")
class InstanceCredentialIsolationTest {
    private static final String TEST_API_KEY =
            System.getenv().getOrDefault("TEST_API_KEY", "test-api-key");

    // ===== 测试 1：装配失败异常不泄露其他实例 apiKey =====

    @Test
    @DisplayName("装配失败时 IllegalStateException 不包含其他实例的 apiKey")
    void credentialIsolation_assemblyError_doesNotLeakOtherInstanceApiKey() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg1 = createInstanceConfig("alpha-secret-key");
        InstanceConfig cfg2 = createInstanceConfig("beta-secret-key");

        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("instance-alpha", cfg1);
        instances.put("instance-beta", cfg2);

        EdpaExtHandler.InitResult initResult1 = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "instance-alpha".equals(params.getAgentName())), any()))
                    .thenReturn(initResult1);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "instance-beta".equals(params.getAgentName())), any()))
                    .thenThrow(new IllegalStateException("init failed for instance-beta"));

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> EdpaMultiInstanceAssembler.assemble(
                            globalConfig, globalDeepProps, instances, null));

            assertTrue(ex.getMessage().contains("EDPA_INSTANCE_ASSEMBLY_FAILED"));
            assertFalse(ex.getMessage().contains("alpha-secret-key"));
        }
    }

    // ===== 测试 2：合并后配置不包含其他实例 apiKey =====

    @Test
    @DisplayName("独立合并后的配置不包含其他实例的 apiKey")
    void credentialIsolation_mergedConfig_noOtherInstanceApiKey() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfgA = createInstanceConfig("alpha-key");
        InstanceConfig cfgB = createInstanceConfig("beta-key");

        InstanceConfigMerger.MergedConfig mergedA =
                InstanceConfigMerger.merge(globalConfig, globalDeepProps, "instance-a", cfgA);
        InstanceConfigMerger.MergedConfig mergedB =
                InstanceConfigMerger.merge(globalConfig, globalDeepProps, "instance-b", cfgB);

        assertNotNull(mergedA.getDeepProps().getBackend());
        assertNotNull(mergedB.getDeepProps().getBackend());

        // 实例 A 的合并配置不包含实例 B 的 apiKey
        String apiKeyA = mergedA.getDeepProps().getBackend().getApiKey();
        assertFalse(apiKeyA.contains("beta-key"));

        // 实例 B 的合并配置不包含实例 A 的 apiKey
        String apiKeyB = mergedB.getDeepProps().getBackend().getApiKey();
        assertFalse(apiKeyB.contains("alpha-key"));
    }

    // ===== 测试 3：不同实例 apiKey 在合并后正确保留 =====

    @Test
    @DisplayName("两个实例不同 apiKey 合并后被正确保留且互不相同")
    void credentialIsolation_twoInstances_differentApiKeys_preserved() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfgA = createInstanceConfig("alpha-key");
        InstanceConfig cfgB = createInstanceConfig("beta-key");

        InstanceConfigMerger.MergedConfig mergedA =
                InstanceConfigMerger.merge(globalConfig, globalDeepProps, "instance-a", cfgA);
        InstanceConfigMerger.MergedConfig mergedB =
                InstanceConfigMerger.merge(globalConfig, globalDeepProps, "instance-b", cfgB);

        String apiKeyA = mergedA.getDeepProps().getBackend().getApiKey();
        String apiKeyB = mergedB.getDeepProps().getBackend().getApiKey();

        assertEquals("alpha-key", apiKeyA);
        assertEquals("beta-key", apiKeyB);
        assertFalse(apiKeyA.equals(apiKeyB));
    }

    // ===== 测试 4：回滚路径不泄露 apiKey =====

    @Test
    @DisplayName("装配失败回滚时异常消息和 cause 消息均不包含其他实例 apiKey")
    void credentialIsolation_assemblyFailure_rollbackDoesNotLeakApiKey() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg1 = createInstanceConfig("alpha-secret-key");
        InstanceConfig cfg2 = createInstanceConfig("beta-secret-key");

        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("instance-alpha", cfg1);
        instances.put("instance-beta", cfg2);

        EdpaExtHandler.InitResult initResult1 = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "instance-alpha".equals(params.getAgentName())), any()))
                    .thenReturn(initResult1);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "instance-beta".equals(params.getAgentName())), any()))
                    .thenThrow(new IllegalStateException("init failed for instance-beta"));

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> EdpaMultiInstanceAssembler.assemble(
                            globalConfig, globalDeepProps, instances, null));

            // 异常消息不包含第一个实例的 apiKey
            assertFalse(ex.getMessage().contains("alpha-secret-key"));
            // cause 消息也不包含第一个实例的 apiKey
            assertNotNull(ex.getCause());
            assertFalse(ex.getCause().getMessage().contains("alpha-secret-key"));
        }
    }

    // ===== 测试 5：三实例场景失败不泄露已成功实例 apiKey =====

    @Test
    @DisplayName("三实例场景下第三个实例失败时不泄露前两个实例的 apiKey")
    void credentialIsolation_threeInstances_errorDoesNotLeakAnyApiKey() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg1 = createInstanceConfig("key-a");
        InstanceConfig cfg2 = createInstanceConfig("key-b");
        InstanceConfig cfg3 = createInstanceConfig("key-c");

        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("instance-a", cfg1);
        instances.put("instance-b", cfg2);
        instances.put("instance-c", cfg3);

        EdpaExtHandler.InitResult initResult1 = createMockInitResult();
        EdpaExtHandler.InitResult initResult2 = createMockInitResult();

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "instance-a".equals(params.getAgentName())), any()))
                    .thenReturn(initResult1);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "instance-b".equals(params.getAgentName())), any()))
                    .thenReturn(initResult2);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "instance-c".equals(params.getAgentName())), any()))
                    .thenThrow(new IllegalStateException("init failed for instance-c"));

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> EdpaMultiInstanceAssembler.assemble(
                            globalConfig, globalDeepProps, instances, null));

            // 异常消息不包含已成功装配实例的 apiKey
            assertFalse(ex.getMessage().contains("key-a"));
            assertFalse(ex.getMessage().contains("key-b"));
        }
    }

    // ===== 辅助方法 =====

    /**
     * 创建 mock InitResult，包含 mock DeepAgent（isInitialized=true）和 mock agentInstance.
     *
     * @return mock InitResult 对象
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
        EdpaSpringBootConfig.BackendConfig backend = new EdpaSpringBootConfig.BackendConfig();
        backend.setApiKey(TEST_API_KEY);
        backend.setApiBase("https://global.example.com");
        backend.setClientProvider("openai");
        config.setBackend(backend);
        return config;
    }

    /**
     * 创建全局 DeepAgentProperties，含全局 backend（apiKey=global-key）和 model.
     *
     * @return 全局 DeepAgentProperties 对象
     */
    private static DeepAgentProperties createGlobalDeepProps() {
        DeepAgentProperties props = new DeepAgentProperties();
        EdpaSpringBootConfig.BackendConfig backend = new EdpaSpringBootConfig.BackendConfig();
        backend.setApiKey(TEST_API_KEY);
        backend.setApiBase("https://global.example.com");
        backend.setClientProvider("openai");
        props.setBackend(backend);
        EdpaSpringBootConfig.ModelConfig model = new EdpaSpringBootConfig.ModelConfig();
        model.setModel("global-model");
        props.setModel(model);
        return props;
    }

    /**
     * 创建 InstanceConfig，包含指定 apiKey 的 backend.
     *
     * @param apiKey 凭据密钥
     * @return 包含指定 apiKey 的 InstanceConfig
     */
    private static InstanceConfig createInstanceConfig(String apiKey) {
        InstanceConfig cfg = new InstanceConfig();
        EdpaSpringBootConfig.BackendConfig backend = new EdpaSpringBootConfig.BackendConfig();
        backend.setApiKey(apiKey);
        cfg.setBackend(backend);
        return cfg;
    }
}
