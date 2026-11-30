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

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.edp.config.DeepAgentProperties;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;
import com.openjiuwen.edp.config.InstanceConfig;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import java.util.LinkedHashMap;

/**
 * 共享测试 Mock 数据与配置构建器.
 *
 * <p>集中所有装配/校验测试中使用的 Mock 数据创建逻辑，消除跨测试类的辅助方法重复。
 * 被 T-04 {@code EdpaMultiInstanceAssemblerTest}、T-09 {@code EdpaMultiInstanceIntegrationTest}、
 * T-10 {@code InstanceWorkspaceIsolationTest}、ER-5/ER-4 {@code EdpConfigValidatorTest} 共用。</p>
 *
 * <h2>Mock 数据分类</h2>
 * <ul>
 *     <li><b>装配层 Mock</b>：{@link #mockInitResult()}、{@link #globalConfig()}、{@link #globalDeepProps()}</li>
 *     <li><b>校验层 Mock</b>：{@link #validBackend()}、{@link #validModel()}、{@link #validDeepProps()}</li>
 *     <li><b>实例配置 Mock</b>：{@link #instanceConfig()}、{@link #instanceConfigWithWorkspace(String)} 等</li>
 *     <li><b>多实例场景 Mock</b>：{@link #dualInstances(String, String)} 等组合构建器</li>
 * </ul>
 *
 * @since 2026-09-11
 */
public final class EdpTestFixture {
    private static final String TEST_API_KEY =
            System.getenv().getOrDefault("TEST_API_KEY", "test-api-key");

    private EdpTestFixture() {
    }

    // ===== 装配层 Mock =====

    /**
     * 创建 mock InitResult，包含 mock DeepAgent（isInitialized=true）和 mock agentInstance.
     *
     * <p>用于 mock {@link EdpaExtHandler#performInit} 的返回值，
     * 隔离 performInit 内部的 Governance 加载、HarnessFactory 创建等重依赖。</p>
     *
     * @return mock InitResult
     */
    public static EdpaExtHandler.InitResult mockInitResult() {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        DeepAgent mockDeepAgent = mock(DeepAgent.class);
        when(initResult.getDeepAgent()).thenReturn(mockDeepAgent);
        when(initResult.getAgentInstance()).thenReturn(new Object());
        when(mockDeepAgent.isInitialized()).thenReturn(true);
        return initResult;
    }

    /**
     * 创建 mock InitResult，使用指定的 DeepAgent（用于回滚验证场景）.
     *
     * @param deepAgent 指定的 mock DeepAgent
     * @return mock InitResult
     */
    public static EdpaExtHandler.InitResult mockInitResult(DeepAgent deepAgent) {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        when(initResult.getDeepAgent()).thenReturn(deepAgent);
        when(initResult.getAgentInstance()).thenReturn(new Object());
        return initResult;
    }

    /**
     * 创建全局配置，scenarioHome = scenarios/default.
     *
     * @return EdpaSpringBootConfig
     */
    public static EdpaSpringBootConfig globalConfig() {
        EdpaSpringBootConfig config = new EdpaSpringBootConfig();
        config.setScenarioHome("scenarios/default");
        return config;
    }

    /**
     * 创建全局配置，指定 scenarioHome.
     *
     * @param scenarioHome 场景路径
     * @return EdpaSpringBootConfig
     */
    public static EdpaSpringBootConfig globalConfig(String scenarioHome) {
        EdpaSpringBootConfig config = new EdpaSpringBootConfig();
        config.setScenarioHome(scenarioHome);
        return config;
    }

    /**
     * 创建全局 DeepAgentProperties（空 backend/model，用于装配测试）.
     *
     * @return DeepAgentProperties
     */
    public static DeepAgentProperties globalDeepProps() {
        return new DeepAgentProperties();
    }

    // ===== 校验层 Mock（完整有效配置）=====

    /**
     * 创建有效 BackendConfig（可通过 EdpConfigValidator 校验）.
     *
     * <pre>
     * clientProvider = "deepseek"
     * apiBase        = "https://api.deepseek.com"
     * apiKey         = "test-api-key"
     * timeout        = 120.0（默认值）
     * </pre>
     *
     * @return 有效 BackendConfig
     */
    public static EdpaSpringBootConfig.BackendConfig validBackend() {
        EdpaSpringBootConfig.BackendConfig backend = new EdpaSpringBootConfig.BackendConfig();
        backend.setClientProvider("deepseek");
        backend.setApiBase("https://api.deepseek.com");
        backend.setApiKey(TEST_API_KEY);
        return backend;
    }

    /**
     * 创建有效 BackendConfig，指定 apiKey.
     *
     * @param apiKey API 密钥
     * @return 有效 BackendConfig
     */
    public static EdpaSpringBootConfig.BackendConfig validBackend(String apiKey) {
        EdpaSpringBootConfig.BackendConfig backend = validBackend();
        backend.setApiKey(apiKey);
        return backend;
    }

    /**
     * 创建有效 ModelConfig（model = deepseek-chat）.
     *
     * @return 有效 ModelConfig
     */
    public static EdpaSpringBootConfig.ModelConfig validModel() {
        EdpaSpringBootConfig.ModelConfig model = new EdpaSpringBootConfig.ModelConfig();
        model.setModel("deepseek-chat");
        return model;
    }

    /**
     * 创建有效 ModelConfig，指定 model 名称.
     *
     * @param modelName 模型名称
     * @return 有效 ModelConfig
     */
    public static EdpaSpringBootConfig.ModelConfig validModel(String modelName) {
        EdpaSpringBootConfig.ModelConfig model = new EdpaSpringBootConfig.ModelConfig();
        model.setModel(modelName);
        return model;
    }

    /**
     * 创建有效 DeepAgentProperties（含完整 backend + model，可通过校验）.
     *
     * @return 有效 DeepAgentProperties
     */
    public static DeepAgentProperties validDeepProps() {
        DeepAgentProperties config = new DeepAgentProperties();
        config.setBackend(validBackend());
        config.setModel(validModel());
        return config;
    }

    // ===== 实例配置 Mock =====

    /**
     * 创建空 InstanceConfig（所有字段默认值/未声明）.
     *
     * @return 空 InstanceConfig
     */
    public static InstanceConfig instanceConfig() {
        return new InstanceConfig();
    }

    /**
     * 创建 InstanceConfig，指定 workspace.
     *
     * @param workspace 工作空间路径
     * @return InstanceConfig
     */
    public static InstanceConfig instanceConfigWithWorkspace(String workspace) {
        InstanceConfig cfg = new InstanceConfig();
        cfg.setWorkspace(workspace);
        return cfg;
    }

    /**
     * 创建 InstanceConfig，指定 scenario.
     *
     * @param scenario 场景路径
     * @return InstanceConfig
     */
    public static InstanceConfig instanceConfigWithScenario(String scenario) {
        InstanceConfig cfg = new InstanceConfig();
        cfg.setScenario(scenario);
        return cfg;
    }

    /**
     * 创建 InstanceConfig，指定 workspace 和 scenario.
     *
     * @param workspace 工作空间路径
     * @param scenario  场景路径
     * @return InstanceConfig
     */
    public static InstanceConfig instanceConfig(String workspace, String scenario) {
        InstanceConfig cfg = new InstanceConfig();
        cfg.setWorkspace(workspace);
        cfg.setScenario(scenario);
        return cfg;
    }

    /**
     * 创建 InstanceConfig，指定 model 和 backend.
     *
     * @param model   ModelConfig
     * @param backend BackendConfig
     * @return InstanceConfig
     */
    public static InstanceConfig instanceConfig(EdpaSpringBootConfig.ModelConfig model,
                                                 EdpaSpringBootConfig.BackendConfig backend) {
        InstanceConfig cfg = new InstanceConfig();
        cfg.setModel(model);
        cfg.setBackend(backend);
        return cfg;
    }

    // ===== 多实例场景 Mock =====

    /**
     * 创建双实例 Map（无 workspace 声明，推导模式）.
     *
     * <pre>
     * "code-assistant" → InstanceConfig()（workspace 未声明 → 推导 workspaces/code-assistant）
     * "data-assistant" → InstanceConfig()（workspace 未声明 → 推导 workspaces/data-assistant）
     * </pre>
     *
     * @param name1 实例 1 名称
     * @param name2 实例 2 名称
     * @return LinkedHashMap 保持声明顺序
     */
    public static LinkedHashMap<String, InstanceConfig> dualInstances(String name1, String name2) {
        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put(name1, instanceConfig());
        instances.put(name2, instanceConfig());
        return instances;
    }

    /**
     * 创建双实例 Map（声明 workspace 隔离模式）.
     *
     * @param name1     实例 1 名称
     * @param workspace1 实例 1 workspace
     * @param name2     实例 2 名称
     * @param workspace2 实例 2 workspace
     * @return LinkedHashMap 保持声明顺序
     */
    public static LinkedHashMap<String, InstanceConfig> dualInstancesWithWorkspace(
            String name1, String workspace1,
            String name2, String workspace2) {
        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put(name1, instanceConfigWithWorkspace(workspace1));
        instances.put(name2, instanceConfigWithWorkspace(workspace2));
        return instances;
    }

    /**
     * 创建双实例 Map（声明 scenario 差异化）.
     *
     * @param name1     实例 1 名称
     * @param scenario1 实例 1 scenario
     * @param name2     实例 2 名称
     * @param scenario2 实例 2 scenario
     * @return LinkedHashMap 保持声明顺序
     */
    public static LinkedHashMap<String, InstanceConfig> dualInstancesWithScenario(
            String name1, String scenario1,
            String name2, String scenario2) {
        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put(name1, instanceConfigWithScenario(scenario1));
        instances.put(name2, instanceConfigWithScenario(scenario2));
        return instances;
    }

    /**
     * 创建单实例 Map.
     *
     * @param name 实例名称
     * @param cfg  实例配置
     * @return LinkedHashMap
     */
    public static LinkedHashMap<String, InstanceConfig> singleInstance(String name, InstanceConfig cfg) {
        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put(name, cfg);
        return instances;
    }

    /**
     * 创建空实例 Map.
     *
     * @return 空 LinkedHashMap
     */
    public static LinkedHashMap<String, InstanceConfig> emptyInstances() {
        return new LinkedHashMap<>();
    }
}
