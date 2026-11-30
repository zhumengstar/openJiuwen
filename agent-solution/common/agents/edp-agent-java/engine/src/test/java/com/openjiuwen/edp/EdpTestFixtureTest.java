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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.openjiuwen.edp.config.DeepAgentProperties;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;
import com.openjiuwen.edp.config.InstanceConfig;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@link EdpTestFixture} 单元测试.
 *
 * <p>逐方法验证每个 Mock 数据/配置构建器的返回值字段正确性和对象独立性，
 * 确保共享 fixture 不引入跨测试耦合。</p>
 */
@DisplayName("EdpTestFixture: 共享 Mock 数据构建器")
class EdpTestFixtureTest {
    // ===== 装配层 Mock =====
    @Nested
    @DisplayName("mockInitResult()")
    class MockInitResultTest {
        @Test
        @DisplayName("返回非 null InitResult，含 mock DeepAgent（isInitialized=true）")
        void returnsInitResultWithMockDeepAgent() {
            EdpaExtHandler.InitResult result = EdpTestFixture.mockInitResult();

            assertNotNull(result);
            assertNotNull(result.getDeepAgent());
            assertTrue(result.getDeepAgent().isInitialized());
        }

        @Test
        @DisplayName("返回非 null agentInstance")
        void returnsAgentInstance() {
            EdpaExtHandler.InitResult result = EdpTestFixture.mockInitResult();

            assertNotNull(result.getAgentInstance());
        }

        @Test
        @DisplayName("每次调用返回新对象（无共享状态）")
        void returnsNewInstanceEachCall() {
            EdpaExtHandler.InitResult r1 = EdpTestFixture.mockInitResult();
            EdpaExtHandler.InitResult r2 = EdpTestFixture.mockInitResult();

            assertNotSame(r1, r2);
            assertNotSame(r1.getDeepAgent(), r2.getDeepAgent());
        }
    }

    @Nested
    @DisplayName("mockInitResult(DeepAgent)")
    class MockInitResultWithDeepAgentTest {
        @Test
        @DisplayName("使用指定 DeepAgent 创建 InitResult")
        void usesProvidedDeepAgent() {
            DeepAgent deepAgent = mock(DeepAgent.class);

            EdpaExtHandler.InitResult result = EdpTestFixture.mockInitResult(deepAgent);

            assertSame(deepAgent, result.getDeepAgent());
        }

        @Test
        @DisplayName("返回非 null agentInstance")
        void returnsAgentInstance() {
            DeepAgent deepAgent = mock(DeepAgent.class);

            EdpaExtHandler.InitResult result = EdpTestFixture.mockInitResult(deepAgent);

            assertNotNull(result.getAgentInstance());
        }
    }

    @Nested
    @DisplayName("globalConfig()")
    class GlobalConfigTest {
        @Test
        @DisplayName("scenarioHome = scenarios/default")
        void defaultScenarioHome() {
            EdpaSpringBootConfig config = EdpTestFixture.globalConfig();

            assertEquals("scenarios/default", config.getScenarioHome());
        }

        @Test
        @DisplayName("每次调用返回新对象")
        void returnsNewInstance() {
            EdpaSpringBootConfig c1 = EdpTestFixture.globalConfig();
            EdpaSpringBootConfig c2 = EdpTestFixture.globalConfig();

            assertNotSame(c1, c2);
        }
    }

    @Nested
    @DisplayName("globalConfig(String)")
    class GlobalConfigWithScenarioTest {
        @Test
        @DisplayName("scenarioHome = 指定值")
        void customScenarioHome() {
            EdpaSpringBootConfig config = EdpTestFixture.globalConfig("scenarios/custom");

            assertEquals("scenarios/custom", config.getScenarioHome());
        }
    }

    @Nested
    @DisplayName("globalDeepProps()")
    class GlobalDeepPropsTest {
        @Test
        @DisplayName("返回新 DeepAgentProperties，backend/model 为 null")
        void returnsEmptyDeepProps() {
            DeepAgentProperties props = EdpTestFixture.globalDeepProps();

            assertNotNull(props);
            assertNull(props.getBackend());
            assertNull(props.getModel());
        }

        @Test
        @DisplayName("每次调用返回新对象")
        void returnsNewInstance() {
            DeepAgentProperties p1 = EdpTestFixture.globalDeepProps();
            DeepAgentProperties p2 = EdpTestFixture.globalDeepProps();

            assertNotSame(p1, p2);
        }
    }

    // ===== 校验层 Mock（完整有效配置）=====

    @Nested
    @DisplayName("validBackend()")
    class ValidBackendTest {
        @Test
        @DisplayName("clientProvider = deepseek, apiBase = https://api.deepseek.com, apiKey = test-api-key")
        void backendFieldsCorrect() {
            EdpaSpringBootConfig.BackendConfig backend = EdpTestFixture.validBackend();

            assertEquals("deepseek", backend.getClientProvider());
            assertEquals("https://api.deepseek.com", backend.getApiBase());
            assertEquals("test-api-key", backend.getApiKey());
        }

        @Test
        @DisplayName("timeout = 120.0（默认值）")
        void timeoutDefault() {
            EdpaSpringBootConfig.BackendConfig backend = EdpTestFixture.validBackend();

            assertEquals(120.0, backend.getTimeout());
        }

        @Test
        @DisplayName("每次调用返回新对象")
        void returnsNewInstance() {
            EdpaSpringBootConfig.BackendConfig b1 = EdpTestFixture.validBackend();
            EdpaSpringBootConfig.BackendConfig b2 = EdpTestFixture.validBackend();

            assertNotSame(b1, b2);
        }
    }

    @Nested
    @DisplayName("validBackend(String)")
    class ValidBackendWithApiKeyTest {
        @Test
        @DisplayName("apiKey = 指定值，其他字段保持默认")
        void customApiKey() {
            EdpaSpringBootConfig.BackendConfig backend = EdpTestFixture.validBackend("custom-key");

            assertEquals("custom-key", backend.getApiKey());
            assertEquals("deepseek", backend.getClientProvider());
            assertEquals("https://api.deepseek.com", backend.getApiBase());
        }
    }

    @Nested
    @DisplayName("validModel()")
    class ValidModelTest {
        @Test
        @DisplayName("model = deepseek-chat")
        void modelFieldCorrect() {
            EdpaSpringBootConfig.ModelConfig model = EdpTestFixture.validModel();

            assertEquals("deepseek-chat", model.getModel());
        }

        @Test
        @DisplayName("每次调用返回新对象")
        void returnsNewInstance() {
            EdpaSpringBootConfig.ModelConfig m1 = EdpTestFixture.validModel();
            EdpaSpringBootConfig.ModelConfig m2 = EdpTestFixture.validModel();

            assertNotSame(m1, m2);
        }
    }

    @Nested
    @DisplayName("validModel(String)")
    class ValidModelWithNameTest {
        @Test
        @DisplayName("model = 指定值")
        void customModelName() {
            EdpaSpringBootConfig.ModelConfig model = EdpTestFixture.validModel("gpt-4o");

            assertEquals("gpt-4o", model.getModel());
        }
    }

    @Nested
    @DisplayName("validDeepProps()")
    class ValidDeepPropsTest {
        @Test
        @DisplayName("含有效 backend 和 model")
        void containsValidBackendAndModel() {
            DeepAgentProperties props = EdpTestFixture.validDeepProps();

            assertNotNull(props.getBackend());
            assertNotNull(props.getModel());
            assertEquals("deepseek", props.getBackend().getClientProvider());
            assertEquals("deepseek-chat", props.getModel().getModel());
        }

        @Test
        @DisplayName("每次调用返回新对象")
        void returnsNewInstance() {
            DeepAgentProperties p1 = EdpTestFixture.validDeepProps();
            DeepAgentProperties p2 = EdpTestFixture.validDeepProps();

            assertNotSame(p1, p2);
            assertNotSame(p1.getBackend(), p2.getBackend());
            assertNotSame(p1.getModel(), p2.getModel());
        }
    }

    // ===== 实例配置 Mock =====

    @Nested
    @DisplayName("instanceConfig()")
    class InstanceConfigEmptyTest {
        @Test
        @DisplayName("返回空 InstanceConfig（所有字段未声明）")
        void returnsEmptyInstanceConfig() {
            InstanceConfig cfg = EdpTestFixture.instanceConfig();

            assertNotNull(cfg);
            assertNull(cfg.getWorkspace());
            assertNull(cfg.getScenario());
            assertFalse(cfg.hasWorkspace());
            assertFalse(cfg.hasScenario());
            assertFalse(cfg.hasBackend());
            assertFalse(cfg.hasModel());
        }

        @Test
        @DisplayName("每次调用返回新对象")
        void returnsNewInstance() {
            InstanceConfig c1 = EdpTestFixture.instanceConfig();
            InstanceConfig c2 = EdpTestFixture.instanceConfig();

            assertNotSame(c1, c2);
        }
    }

    @Nested
    @DisplayName("instanceConfigWithWorkspace(String)")
    class InstanceConfigWithWorkspaceTest {
        @Test
        @DisplayName("workspace = 指定值，hasWorkspace=true")
        void workspaceSet() {
            InstanceConfig cfg = EdpTestFixture.instanceConfigWithWorkspace("workspaces/test");

            assertEquals("workspaces/test", cfg.getWorkspace());
            assertTrue(cfg.hasWorkspace());
        }

        @Test
        @DisplayName("scenario 未设置")
        void scenarioNotSet() {
            InstanceConfig cfg = EdpTestFixture.instanceConfigWithWorkspace("workspaces/test");

            assertNull(cfg.getScenario());
            assertFalse(cfg.hasScenario());
        }
    }

    @Nested
    @DisplayName("instanceConfigWithScenario(String)")
    class InstanceConfigWithScenarioTest {
        @Test
        @DisplayName("scenario = 指定值，hasScenario=true")
        void scenarioSet() {
            InstanceConfig cfg = EdpTestFixture.instanceConfigWithScenario("scenarios/custom");

            assertEquals("scenarios/custom", cfg.getScenario());
            assertTrue(cfg.hasScenario());
        }

        @Test
        @DisplayName("workspace 未设置")
        void workspaceNotSet() {
            InstanceConfig cfg = EdpTestFixture.instanceConfigWithScenario("scenarios/custom");

            assertNull(cfg.getWorkspace());
            assertFalse(cfg.hasWorkspace());
        }
    }

    @Nested
    @DisplayName("instanceConfig(String, String)")
    class InstanceConfigWithWorkspaceAndScenarioTest {
        @Test
        @DisplayName("workspace 和 scenario 均设置")
        void bothFieldsSet() {
            InstanceConfig cfg = EdpTestFixture.instanceConfig("workspaces/ws", "scenarios/sc");

            assertEquals("workspaces/ws", cfg.getWorkspace());
            assertEquals("scenarios/sc", cfg.getScenario());
            assertTrue(cfg.hasWorkspace());
            assertTrue(cfg.hasScenario());
        }
    }

    @Nested
    @DisplayName("instanceConfig(ModelConfig, BackendConfig)")
    class InstanceConfigWithModelAndBackendTest {
        @Test
        @DisplayName("model 和 backend 均设置")
        void bothFieldsSet() {
            EdpaSpringBootConfig.ModelConfig model = EdpTestFixture.validModel();
            EdpaSpringBootConfig.BackendConfig backend = EdpTestFixture.validBackend();

            InstanceConfig cfg = EdpTestFixture.instanceConfig(model, backend);

            assertSame(model, cfg.getModel());
            assertSame(backend, cfg.getBackend());
            assertTrue(cfg.hasModel());
            assertTrue(cfg.hasBackend());
        }

        @Test
        @DisplayName("workspace 和 scenario 未设置")
        void workspaceAndScenarioNotSet() {
            InstanceConfig cfg = EdpTestFixture.instanceConfig(
                    EdpTestFixture.validModel(), EdpTestFixture.validBackend());

            assertNull(cfg.getWorkspace());
            assertNull(cfg.getScenario());
        }
    }

    // ===== 多实例场景 Mock =====

    @Nested
    @DisplayName("dualInstances(String, String)")
    class DualInstancesTest {
        @Test
        @DisplayName("返回 2 个条目，key 正确")
        void containsTwoEntries() {
            LinkedHashMap<String, InstanceConfig> instances =
                    EdpTestFixture.dualInstances("code-assistant", "data-assistant");

            assertEquals(2, instances.size());
            assertTrue(instances.containsKey("code-assistant"));
            assertTrue(instances.containsKey("data-assistant"));
        }

        @Test
        @DisplayName("每个 InstanceConfig workspace 未声明")
        void workspaceNotDeclared() {
            LinkedHashMap<String, InstanceConfig> instances =
                    EdpTestFixture.dualInstances("a", "b");

            for (InstanceConfig cfg : instances.values()) {
                assertFalse(cfg.hasWorkspace());
            }
        }

        @Test
        @DisplayName("返回 LinkedHashMap（保持插入顺序）")
        void returnsLinkedHashMap() {
            LinkedHashMap<String, InstanceConfig> instances =
                    EdpTestFixture.dualInstances("first", "second");

            // LinkedHashMap 迭代顺序 = 插入顺序
            Map.Entry<String, InstanceConfig>[] entries =
                    instances.entrySet().toArray(new Map.Entry[0]);
            assertEquals("first", entries[0].getKey());
            assertEquals("second", entries[1].getKey());
        }

        @Test
        @DisplayName("每次调用返回新对象")
        void returnsNewInstance() {
            LinkedHashMap<String, InstanceConfig> m1 =
                    EdpTestFixture.dualInstances("a", "b");
            LinkedHashMap<String, InstanceConfig> m2 =
                    EdpTestFixture.dualInstances("a", "b");

            assertNotSame(m1, m2);
        }
    }

    @Nested
    @DisplayName("dualInstancesWithWorkspace(...)")
    class DualInstancesWithWorkspaceTest {
        @Test
        @DisplayName("每个 InstanceConfig workspace 正确设置")
        void workspaceCorrect() {
            LinkedHashMap<String, InstanceConfig> instances =
                    EdpTestFixture.dualInstancesWithWorkspace(
                            "code", "workspaces/code-ws",
                            "data", "workspaces/data-ws");

            assertEquals("workspaces/code-ws", instances.get("code").getWorkspace());
            assertEquals("workspaces/data-ws", instances.get("data").getWorkspace());
            assertTrue(instances.get("code").hasWorkspace());
            assertTrue(instances.get("data").hasWorkspace());
        }

        @Test
        @DisplayName("两个 workspace 不同")
        void workspacesDifferent() {
            LinkedHashMap<String, InstanceConfig> instances =
                    EdpTestFixture.dualInstancesWithWorkspace(
                            "a", "workspaces/a", "b", "workspaces/b");

            assertNotEquals(
                    instances.get("a").getWorkspace(),
                    instances.get("b").getWorkspace());
        }
    }

    @Nested
    @DisplayName("dualInstancesWithScenario(...)")
    class DualInstancesWithScenarioTest {
        @Test
        @DisplayName("每个 InstanceConfig scenario 正确设置")
        void scenarioCorrect() {
            LinkedHashMap<String, InstanceConfig> instances =
                    EdpTestFixture.dualInstancesWithScenario(
                            "code", "scenarios/code-sc",
                            "data", "scenarios/data-sc");

            assertEquals("scenarios/code-sc", instances.get("code").getScenario());
            assertEquals("scenarios/data-sc", instances.get("data").getScenario());
            assertTrue(instances.get("code").hasScenario());
            assertTrue(instances.get("data").hasScenario());
        }
    }

    @Nested
    @DisplayName("singleInstance(String, InstanceConfig)")
    class SingleInstanceTest {
        @Test
        @DisplayName("返回 1 个条目，key 和 value 正确")
        void containsSingleEntry() {
            InstanceConfig cfg = EdpTestFixture.instanceConfigWithWorkspace("workspaces/test");

            LinkedHashMap<String, InstanceConfig> instances =
                    EdpTestFixture.singleInstance("test-agent", cfg);

            assertEquals(1, instances.size());
            assertSame(cfg, instances.get("test-agent"));
        }

        @Test
        @DisplayName("返回 LinkedHashMap")
        void returnsLinkedHashMap() {
            LinkedHashMap<String, InstanceConfig> instances =
                    EdpTestFixture.singleInstance("x", EdpTestFixture.instanceConfig());

            assertNotNull(instances);
            assertEquals(1, instances.size());
        }

        @Test
        @DisplayName("每次调用返回新对象")
        void returnsNewInstance() {
            InstanceConfig cfg = EdpTestFixture.instanceConfig();

            LinkedHashMap<String, InstanceConfig> m1 =
                    EdpTestFixture.singleInstance("x", cfg);
            LinkedHashMap<String, InstanceConfig> m2 =
                    EdpTestFixture.singleInstance("x", cfg);

            assertNotSame(m1, m2);
        }
    }

    @Nested
    @DisplayName("emptyInstances()")
    class EmptyInstancesTest {
        @Test
        @DisplayName("返回空 LinkedHashMap")
        void returnsEmptyMap() {
            LinkedHashMap<String, InstanceConfig> instances = EdpTestFixture.emptyInstances();

            assertNotNull(instances);
            assertTrue(instances.isEmpty());
        }

        @Test
        @DisplayName("每次调用返回新对象")
        void returnsNewInstance() {
            LinkedHashMap<String, InstanceConfig> m1 = EdpTestFixture.emptyInstances();
            LinkedHashMap<String, InstanceConfig> m2 = EdpTestFixture.emptyInstances();

            assertNotSame(m1, m2);
        }
    }

    // ===== 边界条件与默认值 =====

    @Nested
    @DisplayName("边界条件与默认值")
    class BoundaryAndDefaultsTest {
        // --- BackendConfig 默认值 ---
        @Test
        @DisplayName("validBackend() maxRetries = 5（类默认值）")
        void backendMaxRetriesDefault() {
            EdpaSpringBootConfig.BackendConfig backend = EdpTestFixture.validBackend();

            assertEquals(5, backend.getMaxRetries());
        }

        @Test
        @DisplayName("validBackend() verifySsl = false（类默认值）")
        void backendVerifySslDefault() {
            EdpaSpringBootConfig.BackendConfig backend = EdpTestFixture.validBackend();

            assertFalse(backend.isVerifySsl());
        }

        @Test
        @DisplayName("validBackend() headers = 空 LinkedHashMap（类默认值）")
        void backendHeadersDefaultEmpty() {
            EdpaSpringBootConfig.BackendConfig backend = EdpTestFixture.validBackend();

            assertNotNull(backend.getHeaders());
            assertTrue(backend.getHeaders().isEmpty());
        }

        @Test
        @DisplayName("validBackend() llmRetryMax = 3, llmRetryBackoffBase = 1.0（类默认值）")
        void backendLlmRetryDefaults() {
            EdpaSpringBootConfig.BackendConfig backend = EdpTestFixture.validBackend();

            assertEquals(3, backend.getLlmRetryMax());
            assertEquals(1.0, backend.getLlmRetryBackoffBase());
        }

        @Test
        @DisplayName("validBackend() sslCert = null, clientId = null（类默认值）")
        void backendNullDefaults() {
            EdpaSpringBootConfig.BackendConfig backend = EdpTestFixture.validBackend();

            assertNull(backend.getSslCert());
            assertNull(backend.getClientId());
        }

        // --- ModelConfig 默认值 ---

        @Test
        @DisplayName("validModel() thinking = null（类默认值）")
        void modelThinkingDefaultNull() {
            EdpaSpringBootConfig.ModelConfig model = EdpTestFixture.validModel();

            assertNull(model.getThinking());
        }

        // --- 空字符串边界 ---

        @Test
        @DisplayName("validBackend(\"\") 设置空 apiKey")
        void validBackendWithEmptyApiKey() {
            EdpaSpringBootConfig.BackendConfig backend = EdpTestFixture.validBackend("");

            assertEquals("", backend.getApiKey());
            assertEquals("deepseek", backend.getClientProvider());
        }

        @Test
        @DisplayName("validModel(\"\") 设置空 modelName")
        void validModelWithEmptyModelName() {
            EdpaSpringBootConfig.ModelConfig model = EdpTestFixture.validModel("");

            assertEquals("", model.getModel());
        }

        @Test
        @DisplayName("validBackend(null) 设置 null apiKey")
        void validBackendWithNullApiKey() {
            EdpaSpringBootConfig.BackendConfig backend = EdpTestFixture.validBackend(null);

            assertNull(backend.getApiKey());
        }

        @Test
        @DisplayName("validModel(null) 设置 null modelName")
        void validModelWithNullModelName() {
            EdpaSpringBootConfig.ModelConfig model = EdpTestFixture.validModel(null);

            assertNull(model.getModel());
        }

        // --- InstanceConfig 边界 ---

        @Test
        @DisplayName("instanceConfigWithWorkspace(null) — hasWorkspace=false")
        void instanceConfigWithNullWorkspace() {
            InstanceConfig cfg = EdpTestFixture.instanceConfigWithWorkspace(null);

            assertNull(cfg.getWorkspace());
            assertFalse(cfg.hasWorkspace());
        }

        @Test
        @DisplayName("instanceConfigWithWorkspace(\"\") — hasWorkspace=false")
        void instanceConfigWithEmptyWorkspace() {
            InstanceConfig cfg = EdpTestFixture.instanceConfigWithWorkspace("");

            assertEquals("", cfg.getWorkspace());
            assertFalse(cfg.hasWorkspace());
        }

        @Test
        @DisplayName("instanceConfigWithScenario(null) — hasScenario=false")
        void instanceConfigWithNullScenario() {
            InstanceConfig cfg = EdpTestFixture.instanceConfigWithScenario(null);

            assertNull(cfg.getScenario());
            assertFalse(cfg.hasScenario());
        }

        @Test
        @DisplayName("instanceConfigWithScenario(\"\") — hasScenario=false")
        void instanceConfigWithEmptyScenario() {
            InstanceConfig cfg = EdpTestFixture.instanceConfigWithScenario("");

            assertEquals("", cfg.getScenario());
            assertFalse(cfg.hasScenario());
        }

        @Test
        @DisplayName("instanceConfig(null, null) — model=null, backend=null")
        void instanceConfigWithNullModelAndBackend() {
            EdpaSpringBootConfig.ModelConfig nullModel = null;
            EdpaSpringBootConfig.BackendConfig nullBackend = null;
            InstanceConfig cfg = EdpTestFixture.instanceConfig(nullModel, nullBackend);

            assertNull(cfg.getModel());
            assertNull(cfg.getBackend());
            assertFalse(cfg.hasModel());
            assertFalse(cfg.hasBackend());
        }

        // --- globalConfig 边界 ---

        @Test
        @DisplayName("globalConfig(null) — scenarioHome=null")
        void globalConfigWithNullScenario() {
            EdpaSpringBootConfig config = EdpTestFixture.globalConfig(null);

            assertNull(config.getScenarioHome());
        }

        @Test
        @DisplayName("globalConfig(\"\") — scenarioHome=\"\"")
        void globalConfigWithEmptyScenario() {
            EdpaSpringBootConfig config = EdpTestFixture.globalConfig("");

            assertEquals("", config.getScenarioHome());
        }

        // --- multi-instance 边界 ---

        @Test
        @DisplayName("dualInstances 相同实例名 — key 覆盖（LinkedHashMap 后值覆盖前值）")
        void dualInstancesSameName_lastWins() {
            LinkedHashMap<String, InstanceConfig> instances =
                    EdpTestFixture.dualInstances("same", "same");

            assertEquals(1, instances.size());
            assertNotNull(instances.get("same"));
        }

        @Test
        @DisplayName("dualInstancesWithWorkspace 相同 workspace — 两实例 workspace 相同")
        void dualInstancesWithSameWorkspace() {
            LinkedHashMap<String, InstanceConfig> instances =
                    EdpTestFixture.dualInstancesWithWorkspace(
                            "a", "workspaces/shared", "b", "workspaces/shared");

            assertEquals("workspaces/shared", instances.get("a").getWorkspace());
            assertEquals("workspaces/shared", instances.get("b").getWorkspace());
            assertEquals(
                    instances.get("a").getWorkspace(),
                    instances.get("b").getWorkspace());
        }

        @Test
        @DisplayName("dualInstancesWithWorkspace null workspace — hasWorkspace=false")
        void dualInstancesWithNullWorkspace() {
            LinkedHashMap<String, InstanceConfig> instances =
                    EdpTestFixture.dualInstancesWithWorkspace(
                            "a", null, "b", null);

            assertFalse(instances.get("a").hasWorkspace());
            assertFalse(instances.get("b").hasWorkspace());
        }

        @Test
        @DisplayName("singleInstance null config — value 为 null")
        void singleInstanceWithNullConfig() {
            LinkedHashMap<String, InstanceConfig> instances =
                    EdpTestFixture.singleInstance("x", null);

            assertEquals(1, instances.size());
            assertNull(instances.get("x"));
        }
    }

    // ===== 私有构造函数 =====

    @Test
    @DisplayName("私有构造函数不可实例化（反射验证）")
    void privateConstructor_notInstantiable() throws NoSuchMethodException {
        java.lang.reflect.Constructor<EdpTestFixture> constructor =
                EdpTestFixture.class.getDeclaredConstructor();
        assertTrue(java.lang.reflect.Modifier.isPrivate(constructor.getModifiers()),
                "EdpTestFixture constructor should be private");
    }
}
