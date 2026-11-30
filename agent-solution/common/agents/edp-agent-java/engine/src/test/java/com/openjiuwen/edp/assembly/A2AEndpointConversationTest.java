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

import com.openjiuwen.edp.config.DeepAgentProperties;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;
import com.openjiuwen.edp.config.InstanceConfig;
import com.openjiuwen.edp.config.InstanceConfigMerger;
import com.openjiuwen.edp.config.InstanceConfigMerger.MergedConfig;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 阶段二缺口: A2A 端点对话验证（model/scenario 差异）.
 *
 * <p>验证多实例配置下不同实例的 model 和 scenario 配置差异，
 * 这些差异决定了 A2A 端点对话时各实例使用不同的模型和场景：
 * <ul>
 *     <li>不同实例声明不同 model → 合并后 model 不同</li>
 *     <li>不同实例声明不同 scenario → 合并后 scenario 不同</li>
 *     <li>实例 model 覆盖全局 model</li>
 *     <li>实例 scenario 覆盖全局 scenario</li>
 *     <li>未声明 model 的实例回退全局 model</li>
 *     <li>未声明 scenario 的实例回退全局 scenario</li>
 *     <li>workspace 路径按实例名推导</li>
 * </ul>
 *
 * <p>对应验收项：AC-2 实例级 model/scenario / ER-2 配置继承 /
 * P2-2 A2A 端点对话验证 model/scenario 差异。</p>
 */
@DisplayName("A2A 端点对话验证 — model/scenario 差异")
class A2AEndpointConversationTest {
    private static final String TEST_API_KEY =
            System.getenv().getOrDefault("TEST_API_KEY", "test-api-key");

    // ===== model 差异验证 =====

    @Test
    @DisplayName("两个实例声明不同 model → 合并后 model 不同")
    void differentModels_mergedModelsDiffer() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfgAlpha = createInstanceWithModel("gpt-4");
        InstanceConfig cfgBeta = createInstanceWithModel("claude-3");

        MergedConfig mergedAlpha = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "alpha", cfgAlpha);
        MergedConfig mergedBeta = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "beta", cfgBeta);

        assertThat(mergedAlpha.getDeepProps().getModel().getModel()).isEqualTo("gpt-4");
        assertThat(mergedBeta.getDeepProps().getModel().getModel()).isEqualTo("claude-3");
        assertThat(mergedAlpha.getDeepProps().getModel().getModel())
                .isNotEqualTo(mergedBeta.getDeepProps().getModel().getModel());
    }

    @Test
    @DisplayName("实例 model 覆盖全局 model")
    void instanceModelOverridesGlobal() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg = createInstanceWithModel("custom-model");
        MergedConfig merged = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "alpha", cfg);

        assertThat(merged.getDeepProps().getModel().getModel()).isEqualTo("custom-model");
        assertThat(merged.getDeepProps().getModel().getModel())
                .isNotEqualTo("global-model");
    }

    @Test
    @DisplayName("未声明 model 的实例回退全局 model")
    void noInstanceModel_fallsBackToGlobal() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg = new InstanceConfig();
        MergedConfig merged = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "alpha", cfg);

        assertThat(merged.getDeepProps().getModel().getModel()).isEqualTo("global-model");
    }

    @Test
    @DisplayName("一个实例有 model override，另一个回退全局 → 两个 model 不同")
    void oneOverrides_oneFallsBack_modelsDiffer() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfgAlpha = createInstanceWithModel("special-model");
        InstanceConfig cfgBeta = new InstanceConfig();

        MergedConfig mergedAlpha = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "alpha", cfgAlpha);
        MergedConfig mergedBeta = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "beta", cfgBeta);

        assertThat(mergedAlpha.getDeepProps().getModel().getModel()).isEqualTo("special-model");
        assertThat(mergedBeta.getDeepProps().getModel().getModel()).isEqualTo("global-model");
        assertThat(mergedAlpha.getDeepProps().getModel().getModel())
                .isNotEqualTo(mergedBeta.getDeepProps().getModel().getModel());
    }

    // ===== scenario 差异验证 =====

    @Test
    @DisplayName("两个实例声明不同 scenario → 合并后 scenario 不同")
    void differentScenarios_mergedScenariosDiffer() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfgAlpha = createInstanceWithScenario("scenarios/coding");
        InstanceConfig cfgBeta = createInstanceWithScenario("scenarios/data-analysis");

        MergedConfig mergedAlpha = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "alpha", cfgAlpha);
        MergedConfig mergedBeta = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "beta", cfgBeta);

        assertThat(mergedAlpha.getConfig().getScenarioHome()).isEqualTo("scenarios/coding");
        assertThat(mergedBeta.getConfig().getScenarioHome()).isEqualTo("scenarios/data-analysis");
        assertThat(mergedAlpha.getConfig().getScenarioHome())
                .isNotEqualTo(mergedBeta.getConfig().getScenarioHome());
    }

    @Test
    @DisplayName("实例 scenario 覆盖全局 scenario")
    void instanceScenarioOverridesGlobal() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg = createInstanceWithScenario("scenarios/custom");
        MergedConfig merged = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "alpha", cfg);

        assertThat(merged.getConfig().getScenarioHome()).isEqualTo("scenarios/custom");
    }

    @Test
    @DisplayName("未声明 scenario 的实例回退全局 scenario")
    void noInstanceScenario_fallsBackToGlobal() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg = new InstanceConfig();
        MergedConfig merged = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "alpha", cfg);

        assertThat(merged.getConfig().getScenarioHome()).isEqualTo("scenarios/default");
    }

    // ===== workspace 路径差异 =====

    @Test
    @DisplayName("不同实例 workspace 路径不同（按实例名推导）")
    void differentInstances_differentWorkspacePaths() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg = new InstanceConfig();
        MergedConfig mergedAlpha = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "alpha", cfg);
        MergedConfig mergedBeta = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "beta", cfg);

        assertThat(mergedAlpha.getWorkspacePath()).isEqualTo("workspaces/alpha");
        assertThat(mergedBeta.getWorkspacePath()).isEqualTo("workspaces/beta");
        assertThat(mergedAlpha.getWorkspacePath()).isNotEqualTo(mergedBeta.getWorkspacePath());
    }

    @Test
    @DisplayName("实例声明 workspace 时覆盖推导路径")
    void instanceWorkspaceOverridesDefault() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfg = new InstanceConfig();
        cfg.setWorkspace("/custom/workspace");
        MergedConfig merged = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "alpha", cfg);

        assertThat(merged.getWorkspacePath()).isEqualTo("/custom/workspace");
    }

    // ===== 综合：model + scenario + workspace 全差异 =====

    @Test
    @DisplayName("两实例 model/scenario/workspace 全部不同")
    void twoInstances_allConfigsDiffer() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfgAlpha = new InstanceConfig();
        cfgAlpha.setScenario("scenarios/coding");
        EdpaSpringBootConfig.ModelConfig alphaModel = new EdpaSpringBootConfig.ModelConfig();
        alphaModel.setModel("gpt-4");
        cfgAlpha.setModel(alphaModel);

        InstanceConfig cfgBeta = new InstanceConfig();
        cfgBeta.setScenario("scenarios/analysis");
        EdpaSpringBootConfig.ModelConfig betaModel = new EdpaSpringBootConfig.ModelConfig();
        betaModel.setModel("claude-3");
        cfgBeta.setModel(betaModel);

        MergedConfig mergedAlpha = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "alpha", cfgAlpha);
        MergedConfig mergedBeta = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "beta", cfgBeta);

        // model 不同
        assertThat(mergedAlpha.getDeepProps().getModel().getModel()).isEqualTo("gpt-4");
        assertThat(mergedBeta.getDeepProps().getModel().getModel()).isEqualTo("claude-3");

        // scenario 不同
        assertThat(mergedAlpha.getConfig().getScenarioHome()).isEqualTo("scenarios/coding");
        assertThat(mergedBeta.getConfig().getScenarioHome()).isEqualTo("scenarios/analysis");

        // workspace 不同
        assertThat(mergedAlpha.getWorkspacePath()).isEqualTo("workspaces/alpha");
        assertThat(mergedBeta.getWorkspacePath()).isEqualTo("workspaces/beta");
    }

    // ===== thinking 配置差异 =====

    @Test
    @DisplayName("实例 thinking 配置覆盖全局 thinking")
    void instanceThinkingOverridesGlobal() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();
        EdpaSpringBootConfig.ModelConfig globalModel = new EdpaSpringBootConfig.ModelConfig();
        EdpaSpringBootConfig.ThinkingConfig globalThinking = new EdpaSpringBootConfig.ThinkingConfig();
        globalThinking.setType("medium");
        globalModel.setThinking(globalThinking);
        globalDeepProps.setModel(globalModel);

        InstanceConfig cfg = new InstanceConfig();
        EdpaSpringBootConfig.ModelConfig instanceModel = new EdpaSpringBootConfig.ModelConfig();
        EdpaSpringBootConfig.ThinkingConfig instanceThinking = new EdpaSpringBootConfig.ThinkingConfig();
        instanceThinking.setType("high");
        instanceModel.setThinking(instanceThinking);
        cfg.setModel(instanceModel);

        MergedConfig merged = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "alpha", cfg);

        assertThat(merged.getDeepProps().getModel().getThinking().getType()).isEqualTo("high");
    }

    // ===== backend 差异 =====

    @Test
    @DisplayName("两个实例声明不同 apiBase → 合并后 apiBase 不同")
    void differentApiBases_mergedApiBasesDiffer() {
        EdpaSpringBootConfig globalConfig = createGlobalConfig();
        DeepAgentProperties globalDeepProps = createGlobalDeepProps();

        InstanceConfig cfgAlpha = new InstanceConfig();
        EdpaSpringBootConfig.BackendConfig alphaBackend = new EdpaSpringBootConfig.BackendConfig();
        alphaBackend.setApiBase("https://alpha-api.example.com");
        cfgAlpha.setBackend(alphaBackend);

        InstanceConfig cfgBeta = new InstanceConfig();
        EdpaSpringBootConfig.BackendConfig betaBackend = new EdpaSpringBootConfig.BackendConfig();
        betaBackend.setApiBase("https://beta-api.example.com");
        cfgBeta.setBackend(betaBackend);

        MergedConfig mergedAlpha = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "alpha", cfgAlpha);
        MergedConfig mergedBeta = InstanceConfigMerger.merge(
                globalConfig, globalDeepProps, "beta", cfgBeta);

        assertThat(mergedAlpha.getDeepProps().getBackend().getApiBase())
                .isEqualTo("https://alpha-api.example.com");
        assertThat(mergedBeta.getDeepProps().getBackend().getApiBase())
                .isEqualTo("https://beta-api.example.com");
        assertThat(mergedAlpha.getDeepProps().getBackend().getApiBase())
                .isNotEqualTo(mergedBeta.getDeepProps().getBackend().getApiBase());
    }

    // ===== 辅助方法 =====

    private static EdpaSpringBootConfig createGlobalConfig() {
        EdpaSpringBootConfig config = new EdpaSpringBootConfig();
        config.setScenarioHome("scenarios/default");
        return config;
    }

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

    private static InstanceConfig createInstanceWithModel(String model) {
        InstanceConfig cfg = new InstanceConfig();
        EdpaSpringBootConfig.ModelConfig modelConfig = new EdpaSpringBootConfig.ModelConfig();
        modelConfig.setModel(model);
        cfg.setModel(modelConfig);
        return cfg;
    }

    private static InstanceConfig createInstanceWithScenario(String scenario) {
        InstanceConfig cfg = new InstanceConfig();
        cfg.setScenario(scenario);
        return cfg;
    }
}
