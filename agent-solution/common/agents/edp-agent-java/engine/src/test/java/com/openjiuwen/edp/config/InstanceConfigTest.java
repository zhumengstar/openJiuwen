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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * T-01: InstanceConfig 5 字段绑定、缺省值与 has*() 判定方法测试.
 *
 * <p>验证 {@code deep-agent.instances.<实例名>.*} 的声明式 POJO 的 5 个冻结字段
 * （设计文档 §6.5）：scenario、workspace、maxIterations、backend、model。</p>
 */
@DisplayName("T-01 InstanceConfig 5字段绑定与缺省值")
class InstanceConfigTest {
    private static final String TEST_API_KEY =
            System.getenv().getOrDefault("TEST_API_KEY", "test-api-key");

    @Test
    @DisplayName("scenario 字段 getter/setter/hasScenario")
    void scenario_getterSetterAndHas() {
        InstanceConfig config = new InstanceConfig();

        // 缺省值
        assertNull(config.getScenario());
        assertFalse(config.hasScenario());

        // 设置非空值
        config.setScenario("code-review");
        assertEquals("code-review", config.getScenario());
        assertTrue(config.hasScenario());

        // 设置空字符串
        config.setScenario("");
        assertFalse(config.hasScenario());
    }

    @Test
    @DisplayName("workspace 字段 getter/setter/hasWorkspace")
    void workspace_getterSetterAndHas() {
        InstanceConfig config = new InstanceConfig();

        // 缺省值
        assertNull(config.getWorkspace());
        assertFalse(config.hasWorkspace());

        // 设置非空值
        config.setWorkspace("workspaces/custom");
        assertEquals("workspaces/custom", config.getWorkspace());
        assertTrue(config.hasWorkspace());

        // 设置空字符串
        config.setWorkspace("");
        assertFalse(config.hasWorkspace());
    }

    @Test
    @DisplayName("maxIterations 字段 getter/setter/hasMaxIterations")
    void maxIterations_getterSetterAndHas() {
        InstanceConfig config = new InstanceConfig();

        // 缺省值 = 0（未声明）
        assertEquals(0, config.getMaxIterations());
        assertFalse(config.hasMaxIterations());

        // 设置正值
        config.setMaxIterations(10);
        assertEquals(10, config.getMaxIterations());
        assertTrue(config.hasMaxIterations());

        // 设置 0（显式未声明）
        config.setMaxIterations(0);
        assertFalse(config.hasMaxIterations());
    }

    @Test
    @DisplayName("backend 字段 getter/setter/hasBackend")
    void backend_getterSetterAndHas() {
        InstanceConfig config = new InstanceConfig();

        // 缺省值
        assertNull(config.getBackend());
        assertFalse(config.hasBackend());

        // 设置非 null 值
        EdpaSpringBootConfig.BackendConfig backend = new EdpaSpringBootConfig.BackendConfig();
        backend.setApiKey(TEST_API_KEY);
        config.setBackend(backend);
        assertNotNull(config.getBackend());
        assertTrue(config.hasBackend());
        assertEquals(TEST_API_KEY, config.getBackend().getApiKey());
    }

    @Test
    @DisplayName("model 字段 getter/setter/hasModel")
    void model_getterSetterAndHas() {
        InstanceConfig config = new InstanceConfig();

        // 缺省值
        assertNull(config.getModel());
        assertFalse(config.hasModel());

        // 设置非 null 值
        EdpaSpringBootConfig.ModelConfig model = new EdpaSpringBootConfig.ModelConfig();
        model.setModel("deepseek-v4");
        config.setModel(model);
        assertNotNull(config.getModel());
        assertTrue(config.hasModel());
        assertEquals("deepseek-v4", config.getModel().getModel());
    }

    @Test
    @DisplayName("全部字段缺省值验证")
    void allFields_defaultValues() {
        InstanceConfig config = new InstanceConfig();

        assertNull(config.getScenario());
        assertNull(config.getWorkspace());
        assertEquals(0, config.getMaxIterations());
        assertNull(config.getBackend());
        assertNull(config.getModel());

        assertFalse(config.hasScenario());
        assertFalse(config.hasWorkspace());
        assertFalse(config.hasMaxIterations());
        assertFalse(config.hasBackend());
        assertFalse(config.hasModel());
    }
}
