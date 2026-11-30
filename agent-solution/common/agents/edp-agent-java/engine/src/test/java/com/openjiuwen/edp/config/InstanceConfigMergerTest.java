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

package com.openjiuwen.edp.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * T-02/T-14: InstanceConfigMerger 全局/实例继承合并测试.
 *
 * <p>验证设计文档 §3/§5.2/§5.3 的继承语义：</p>
 * <ul>
 *   <li>scenario：完全覆盖——实例声明即生效，未声明取全局</li>
 *   <li>workspace：完全覆盖——未声明时推导 workspaces/&lt;实例名&gt;</li>
 *   <li>maxIterations：实例声明 &gt; 全局（四级优先第 1-2 级）</li>
 *   <li>backend：字段级合并——实例非默认值覆盖全局</li>
 *   <li>model：字段级合并——实例非 null 值覆盖全局</li>
 *   <li>versatile/mcpsse/sandbox/inputSecurity：浅共享全局引用</li>
 *   <li>合并后配置为独立副本，修改不影响全局</li>
 * </ul>
 */
@DisplayName("T-02 InstanceConfigMerger 继承合并")
class InstanceConfigMergerTest {
    private static final String GLOBAL_API_KEY =
            System.getenv().getOrDefault("TEST_GLOBAL_API_KEY", "global-key-placeholder");
    private static final String INSTANCE_API_KEY =
            System.getenv().getOrDefault("TEST_INSTANCE_API_KEY", "instance-key-placeholder");

    @Test
    @DisplayName("scenario 实例声明覆盖全局")
    void merge_scenarioInstanceOverridesGlobal() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        global.setScenarioHome("global-scenario");
        DeepAgentProperties globalProps = new DeepAgentProperties();

        InstanceConfig instance = new InstanceConfig();
        instance.setScenario("instance-scenario");

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", instance);

        assertEquals("instance-scenario", merged.getConfig().getScenarioHome());
    }

    @Test
    @DisplayName("scenario 实例未声明时继承全局")
    void merge_scenarioInheritsGlobalWhenNotDeclared() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        global.setScenarioHome("global-scenario");
        DeepAgentProperties globalProps = new DeepAgentProperties();

        InstanceConfig instance = new InstanceConfig();
        // scenario 未设置

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", instance);

        assertEquals("global-scenario", merged.getConfig().getScenarioHome());
    }

    @Test
    @DisplayName("workspace 实例声明值优先")
    void merge_workspaceDeclaredValueUsed() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        DeepAgentProperties globalProps = new DeepAgentProperties();

        InstanceConfig instance = new InstanceConfig();
        instance.setWorkspace("workspaces/custom-path");

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", instance);

        assertEquals("workspaces/custom-path", merged.getWorkspacePath());
    }

    @Test
    @DisplayName("workspace 未声明时推导 workspaces/<实例名>")
    void merge_workspaceDerivedFromInstanceName() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        DeepAgentProperties globalProps = new DeepAgentProperties();

        InstanceConfig instance = new InstanceConfig();
        // workspace 未设置

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "data-assistant", instance);

        assertEquals("workspaces/data-assistant", merged.getWorkspacePath());
    }

    @Test
    @DisplayName("maxIterations 实例声明值覆盖全局（四级优先第 1 级 > 第 2 级）")
    void merge_maxIterationsInstanceOverridesGlobal() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        global.setMaxIterations(15);
        DeepAgentProperties globalProps = new DeepAgentProperties();

        InstanceConfig instance = new InstanceConfig();
        instance.setMaxIterations(10);

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", instance);

        assertEquals(10, merged.getConfig().getMaxIterations());
    }

    @Test
    @DisplayName("maxIterations 实例未声明（0）时继承全局")
    void merge_maxIterationsInheritsGlobalWhenNotDeclared() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        global.setMaxIterations(15);
        DeepAgentProperties globalProps = new DeepAgentProperties();

        InstanceConfig instance = new InstanceConfig();
        // maxIterations = 0（未声明）

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", instance);

        assertEquals(15, merged.getConfig().getMaxIterations());
    }

    @Test
    @DisplayName("maxIterations 全局和实例均未声明时为 0（后续由 actrule/默认 15 处理）")
    void merge_maxIterationsZeroWhenBothUnset() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        // maxIterations = 0（全局未声明）
        DeepAgentProperties globalProps = new DeepAgentProperties();

        InstanceConfig instance = new InstanceConfig();
        // maxIterations = 0（实例未声明）

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", instance);

        assertEquals(0, merged.getConfig().getMaxIterations());
    }

    @Test
    @DisplayName("backend 字段级合并——实例 apiKey 覆盖全局，其余继承全局")
    void merge_backendFieldLevel_apiKeyOverride() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        DeepAgentProperties globalProps = new DeepAgentProperties();

        EdpaSpringBootConfig.BackendConfig globalBackend = new EdpaSpringBootConfig.BackendConfig();
        globalBackend.setClientProvider("openai");
        globalBackend.setApiKey(GLOBAL_API_KEY);
        globalBackend.setApiBase("https://global.com");
        globalBackend.setTimeout(60);
        globalProps.setBackend(globalBackend);

        InstanceConfig instance = new InstanceConfig();
        EdpaSpringBootConfig.BackendConfig instanceBackend = new EdpaSpringBootConfig.BackendConfig();
        instanceBackend.setApiKey(INSTANCE_API_KEY);
        instance.setBackend(instanceBackend);

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", instance);

        EdpaSpringBootConfig.BackendConfig mergedBackend = merged.getDeepProps().getBackend();
        assertEquals(INSTANCE_API_KEY, mergedBackend.getApiKey());
        assertEquals("openai", mergedBackend.getClientProvider());
        assertEquals("https://global.com", mergedBackend.getApiBase());
        assertEquals(60, mergedBackend.getTimeout());
    }

    @Test
    @DisplayName("backend 字段级合并——实例 timeout 非默认值覆盖全局")
    void merge_backendFieldLevel_timeoutOverride() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        DeepAgentProperties globalProps = new DeepAgentProperties();

        EdpaSpringBootConfig.BackendConfig globalBackend = new EdpaSpringBootConfig.BackendConfig();
        globalBackend.setTimeout(60);
        globalProps.setBackend(globalBackend);

        InstanceConfig instance = new InstanceConfig();
        EdpaSpringBootConfig.BackendConfig instanceBackend = new EdpaSpringBootConfig.BackendConfig();
        instanceBackend.setTimeout(90); // 非默认值（默认 120.0）
        instance.setBackend(instanceBackend);

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", instance);

        assertEquals(90, merged.getDeepProps().getBackend().getTimeout());
    }

    @Test
    @DisplayName("backend 字段级合并——实例 maxRetries 等于默认值时不覆盖全局")
    void merge_backendFieldLevel_defaultValueDoesNotOverride() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        DeepAgentProperties globalProps = new DeepAgentProperties();

        EdpaSpringBootConfig.BackendConfig globalBackend = new EdpaSpringBootConfig.BackendConfig();
        globalBackend.setMaxRetries(3); // 全局非默认值
        globalProps.setBackend(globalBackend);

        InstanceConfig instance = new InstanceConfig();
        EdpaSpringBootConfig.BackendConfig instanceBackend = new EdpaSpringBootConfig.BackendConfig();
        // maxRetries 未设置，使用构造器默认值 5
        instance.setBackend(instanceBackend);

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", instance);

        // 实例值 5 == 默认值 5，不覆盖 → 继承全局 3
        assertEquals(3, merged.getDeepProps().getBackend().getMaxRetries());
    }

    @Test
    @DisplayName("backend 实例为 null 时完全继承全局")
    void merge_backendNullInheritsGlobal() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        DeepAgentProperties globalProps = new DeepAgentProperties();

        EdpaSpringBootConfig.BackendConfig globalBackend = new EdpaSpringBootConfig.BackendConfig();
        globalBackend.setApiKey(GLOBAL_API_KEY);
        globalBackend.setApiBase("https://global.com");
        globalProps.setBackend(globalBackend);

        InstanceConfig instance = new InstanceConfig();
        // backend 未设置（null）

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", instance);

        assertSame(globalBackend, merged.getDeepProps().getBackend());
    }

    @Test
    @DisplayName("model 字段级合并——实例 model 覆盖全局，thinking 继承全局")
    void merge_modelFieldLevel_modelOverride() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        DeepAgentProperties globalProps = new DeepAgentProperties();

        EdpaSpringBootConfig.ModelConfig globalModel = new EdpaSpringBootConfig.ModelConfig();
        globalModel.setModel("deepseek-v4");
        EdpaSpringBootConfig.ThinkingConfig globalThinking = new EdpaSpringBootConfig.ThinkingConfig();
        globalThinking.setType("enabled");
        globalModel.setThinking(globalThinking);
        globalProps.setModel(globalModel);

        InstanceConfig instance = new InstanceConfig();
        EdpaSpringBootConfig.ModelConfig instanceModel = new EdpaSpringBootConfig.ModelConfig();
        instanceModel.setModel("deepseek-v4-flash");
        // thinking 未设置（null）
        instance.setModel(instanceModel);

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", instance);

        EdpaSpringBootConfig.ModelConfig mergedModel = merged.getDeepProps().getModel();
        assertEquals("deepseek-v4-flash", mergedModel.getModel());
        assertEquals("enabled", mergedModel.getThinking().getType());
    }

    @Test
    @DisplayName("model 实例为 null 时完全继承全局")
    void merge_modelNullInheritsGlobal() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        DeepAgentProperties globalProps = new DeepAgentProperties();

        EdpaSpringBootConfig.ModelConfig globalModel = new EdpaSpringBootConfig.ModelConfig();
        globalModel.setModel("deepseek-v4");
        globalProps.setModel(globalModel);

        InstanceConfig instance = new InstanceConfig();
        // model 未设置（null）

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", instance);

        assertSame(globalModel, merged.getDeepProps().getModel());
    }

    @Test
    @DisplayName("versatile/mcpsse/sandbox/inputSecurity 浅共享全局引用")
    void merge_sharedObjectsAreShallowReferences() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        EdpaSpringBootConfig.VersatileConfig versatile = new EdpaSpringBootConfig.VersatileConfig();
        versatile.setUrl("https://versatile.com");
        global.setVersatile(versatile);
        EdpaSpringBootConfig.McpSseConfig mcpsse = new EdpaSpringBootConfig.McpSseConfig();
        mcpsse.setAppName("test-app");
        global.setMcpsse(mcpsse);
        DeepAgentProperties globalProps = new DeepAgentProperties();

        InstanceConfig instance = new InstanceConfig();

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", instance);

        assertSame(versatile, merged.getConfig().getVersatile());
        assertSame(mcpsse, merged.getConfig().getMcpsse());
    }

    @Test
    @DisplayName("合并后 EdpaSpringBootConfig 为独立副本，不影响全局")
    void merge_resultIsIndependentCopy() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        global.setScenarioHome("global-scenario");
        global.setMaxIterations(15);
        DeepAgentProperties globalProps = new DeepAgentProperties();

        InstanceConfig instance = new InstanceConfig();
        instance.setScenario("instance-scenario");
        instance.setMaxIterations(10);

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", instance);

        // 修改合并后配置
        merged.getConfig().setScenarioHome("modified");
        merged.getConfig().setMaxIterations(999);

        // 全局配置不受影响
        assertEquals("global-scenario", global.getScenarioHome());
        assertEquals(15, global.getMaxIterations());
        assertNotSame(global, merged.getConfig());
    }

    @Test
    @DisplayName("instanceConfig 为 null 时完全继承全局配置")
    void merge_nullInstanceConfig_inheritsGlobal() {
        EdpaSpringBootConfig global = new EdpaSpringBootConfig();
        global.setScenarioHome("global-scenario");
        global.setMaxIterations(15);
        DeepAgentProperties globalProps = new DeepAgentProperties();

        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(global, globalProps, "test-instance", null);

        assertEquals("global-scenario", merged.getConfig().getScenarioHome());
        assertEquals(15, merged.getConfig().getMaxIterations());
        assertEquals("workspaces/test-instance", merged.getWorkspacePath());
    }
}
