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

import static com.openjiuwen.edp.EdpTestFixture.validDeepProps;
import static com.openjiuwen.edp.EdpTestFixture.validModel;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;

import com.openjiuwen.edp.assembly.EdpaMultiInstanceAssembler;
import com.openjiuwen.edp.handler.EdpaExtHandler;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;

/**
 * ER-5 / ER-4: 配置校验器错误表面测试.
 *
 * <p>验证设计文档 §6 错误表面：
 * <ul>
 *     <li>ER-5：模型连接配置缺失时 {@link EdpConfigValidator#validateModelConfig}
 *         对各缺失字段抛出含明确错误信息的 IllegalStateException</li>
 *     <li>ER-4：业务场景加载失败时 {@link EdpConfigValidator#validateScenarioConfig}
 *         对不存在路径抛出含场景路径的 IllegalStateException</li>
 * </ul>
 *
 * <p>这些错误表面在 {@code EdpaExtHandler.performInit} 内部触发，
 * T-04 因 performInit 被 Mock 无法覆盖，此处直接测试 EdpConfigValidator 的 fail-fast 行为。</p>
 *
 * <p>Mock 数据由 {@link com.openjiuwen.edp.EdpTestFixture} 统一提供。</p>
 */
@DisplayName("ER-5/ER-4: 配置校验器错误表面")
class EdpConfigValidatorTest {
    // ===== ER-5: 模型连接配置缺失错误表面 =====
    @Test
    @DisplayName("ER-5: config 为 null 时抛 IllegalStateException 含 'Config missing'")
    void validateModelConfig_nullConfig_throwsConfigMissing() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(null));
        assertTrue(ex.getMessage().contains("Config missing"));
    }

    @Test
    @DisplayName("ER-5: backend 为 null 时抛 IllegalStateException 含 'Backend config missing'")
    void validateModelConfig_nullBackend_throwsBackendMissing() {
        DeepAgentProperties config = new DeepAgentProperties();
        config.setBackend(null);
        config.setModel(validModel());

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(config));
        assertTrue(ex.getMessage().contains("Backend config missing"));
    }

    @Test
    @DisplayName("ER-5: clientProvider 为空时抛 IllegalStateException 含 'client_provider missing'")
    void validateModelConfig_blankClientProvider_throwsProviderMissing() {
        DeepAgentProperties config = validDeepProps();
        config.getBackend().setClientProvider("");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(config));
        assertTrue(ex.getMessage().contains("client_provider missing"));
    }

    @Test
    @DisplayName("ER-5: apiBase 为空时抛 IllegalStateException 含 'api_base missing'")
    void validateModelConfig_blankApiBase_throwsApiBaseMissing() {
        DeepAgentProperties config = validDeepProps();
        config.getBackend().setApiBase("");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(config));
        assertTrue(ex.getMessage().contains("api_base missing"));
    }

    @Test
    @DisplayName("ER-5: timeout <= 0 时抛 IllegalStateException 含 'timeout must be > 0'")
    void validateModelConfig_zeroTimeout_throwsTimeoutInvalid() {
        DeepAgentProperties config = validDeepProps();
        config.getBackend().setTimeout(0);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(config));
        assertTrue(ex.getMessage().contains("timeout must be > 0"));
    }

    @Test
    @DisplayName("ER-5: apiKey 缺失且无 env 变量和 headers 时抛 IllegalStateException 含 'apiKey missing'")
    void validateModelConfig_missingApiKey_throwsApiKeyMissing() {
        Assumptions.assumeTrue(
                System.getenv("DEEPSEEK_API_KEY") == null
                        || System.getenv("DEEPSEEK_API_KEY").isBlank(),
                "DEEPSEEK_API_KEY env var is set, skipping apiKey missing test");

        DeepAgentProperties config = validDeepProps();
        config.getBackend().setApiKey(null);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(config));
        assertTrue(ex.getMessage().contains("apiKey missing"));
    }

    @Test
    @DisplayName("ER-5: model 为 null 时抛 IllegalStateException 含 'Model config missing'")
    void validateModelConfig_nullModel_throwsModelMissing() {
        DeepAgentProperties config = validDeepProps();
        config.setModel(null);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(config));
        assertTrue(ex.getMessage().contains("Model config missing"));
    }

    @Test
    @DisplayName("ER-5: model.model 为空时抛 IllegalStateException 含 'Model name missing'")
    void validateModelConfig_blankModelName_throwsModelNameMissing() {
        DeepAgentProperties config = validDeepProps();
        config.getModel().setModel("");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(config));
        assertTrue(ex.getMessage().contains("Model name missing"));
    }

    @Test
    @DisplayName("ER-5: 完整配置通过校验（无异常）")
    void validateModelConfig_validConfig_passes() {
        assertDoesNotThrow(() -> EdpConfigValidator.validateModelConfig(validDeepProps()));
    }

    // ===== ER-4: 业务场景加载失败错误表面 =====

    @Test
    @DisplayName("ER-4: scenarioHome 不存在时抛 IllegalStateException 含路径信息")
    void validateScenarioConfig_nonExistentPath_throwsDirectoryNotFound() {
        Path nonExistent = Path.of("nonexistent-scenario-path-"
                + System.nanoTime());

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateScenarioConfig(nonExistent));
        assertTrue(ex.getMessage().contains("scenarioHome directory not found"));
        assertTrue(ex.getMessage().contains(nonExistent.toString()));
    }

    @Test
    @DisplayName("ER-4: scenarioHome 存在但 governance 目录缺失时抛 IllegalStateException")
    void validateScenarioConfig_noGovernanceDir_throwsGovernanceNotFound(@TempDir Path tempDir) {
        // tempDir 存在但无 governance 子目录
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateScenarioConfig(tempDir));
        assertTrue(ex.getMessage().contains("governance directory not found"));
        assertTrue(ex.getMessage().contains("governance"));
    }

    @Test
    @DisplayName("ER-4: scenarioHome 为 null 时跳过校验（无异常）")
    void validateScenarioConfig_nullPath_skipsValidation() {
        assertDoesNotThrow(() -> EdpConfigValidator.validateScenarioConfig(null));
    }

    @Test
    @DisplayName("ER-4: scenarioHome 和 governance 目录均存在时通过校验")
    void validateScenarioConfig_validPath_passes(@TempDir Path tempDir) throws IOException {
        Path governanceDir = Files.createDirectories(tempDir.resolve("governance"));
        assertTrue(Files.exists(governanceDir));

        assertDoesNotThrow(() -> EdpConfigValidator.validateScenarioConfig(tempDir));
    }

    // ===== 结构化错误码验证：EDPA_MODEL_CONFIG_MISSING =====

    @Test
    @DisplayName("ER-5 错误码: config 为 null 时异常消息含 EDPA_MODEL_CONFIG_MISSING")
    void validateModelConfig_nullConfig_containsErrorCode() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(null));
        assertTrue(ex.getMessage().contains("EDPA_MODEL_CONFIG_MISSING"),
                "异常消息应含结构化错误码 EDPA_MODEL_CONFIG_MISSING");
    }

    @Test
    @DisplayName("ER-5 错误码: backend 为 null 时异常消息含 EDPA_MODEL_CONFIG_MISSING")
    void validateModelConfig_nullBackend_containsErrorCode() {
        DeepAgentProperties config = new DeepAgentProperties();
        config.setBackend(null);
        config.setModel(validModel());

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(config));
        assertTrue(ex.getMessage().contains("EDPA_MODEL_CONFIG_MISSING"),
                "异常消息应含结构化错误码 EDPA_MODEL_CONFIG_MISSING");
    }

    @Test
    @DisplayName("ER-5 错误码: clientProvider 为空时异常消息含 EDPA_MODEL_CONFIG_MISSING")
    void validateModelConfig_blankClientProvider_containsErrorCode() {
        DeepAgentProperties config = validDeepProps();
        config.getBackend().setClientProvider("");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(config));
        assertTrue(ex.getMessage().contains("EDPA_MODEL_CONFIG_MISSING"),
                "异常消息应含结构化错误码 EDPA_MODEL_CONFIG_MISSING");
    }

    @Test
    @DisplayName("ER-5 错误码: apiBase 为空时异常消息含 EDPA_MODEL_CONFIG_MISSING")
    void validateModelConfig_blankApiBase_containsErrorCode() {
        DeepAgentProperties config = validDeepProps();
        config.getBackend().setApiBase("");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(config));
        assertTrue(ex.getMessage().contains("EDPA_MODEL_CONFIG_MISSING"),
                "异常消息应含结构化错误码 EDPA_MODEL_CONFIG_MISSING");
    }

    @Test
    @DisplayName("ER-5 错误码: timeout <= 0 时异常消息含 EDPA_MODEL_CONFIG_MISSING")
    void validateModelConfig_zeroTimeout_containsErrorCode() {
        DeepAgentProperties config = validDeepProps();
        config.getBackend().setTimeout(0);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(config));
        assertTrue(ex.getMessage().contains("EDPA_MODEL_CONFIG_MISSING"),
                "异常消息应含结构化错误码 EDPA_MODEL_CONFIG_MISSING");
    }

    @Test
    @DisplayName("ER-5 错误码: apiKey 缺失时异常消息含 EDPA_MODEL_CONFIG_MISSING")
    void validateModelConfig_missingApiKey_containsErrorCode() {
        Assumptions.assumeTrue(
                System.getenv("DEEPSEEK_API_KEY") == null
                        || System.getenv("DEEPSEEK_API_KEY").isBlank(),
                "DEEPSEEK_API_KEY env var is set, skipping apiKey missing test");

        DeepAgentProperties config = validDeepProps();
        config.getBackend().setApiKey(null);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(config));
        assertTrue(ex.getMessage().contains("EDPA_MODEL_CONFIG_MISSING"),
                "异常消息应含结构化错误码 EDPA_MODEL_CONFIG_MISSING");
    }

    @Test
    @DisplayName("ER-5 错误码: model 为 null 时异常消息含 EDPA_MODEL_CONFIG_MISSING")
    void validateModelConfig_nullModel_containsErrorCode() {
        DeepAgentProperties config = validDeepProps();
        config.setModel(null);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(config));
        assertTrue(ex.getMessage().contains("EDPA_MODEL_CONFIG_MISSING"),
                "异常消息应含结构化错误码 EDPA_MODEL_CONFIG_MISSING");
    }

    @Test
    @DisplayName("ER-5 错误码: model.model 为空时异常消息含 EDPA_MODEL_CONFIG_MISSING")
    void validateModelConfig_blankModelName_containsErrorCode() {
        DeepAgentProperties config = validDeepProps();
        config.getModel().setModel("");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateModelConfig(config));
        assertTrue(ex.getMessage().contains("EDPA_MODEL_CONFIG_MISSING"),
                "异常消息应含结构化错误码 EDPA_MODEL_CONFIG_MISSING");
    }

    // ===== 结构化错误码验证：EDPA_SCENARIO_LOAD_FAILED =====

    @Test
    @DisplayName("ER-4 错误码: scenarioHome 不存在时异常消息含 EDPA_SCENARIO_LOAD_FAILED")
    void validateScenarioConfig_nonExistentPath_containsErrorCode() {
        Path nonExistent = Path.of("nonexistent-scenario-path-"
                + System.nanoTime());

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateScenarioConfig(nonExistent));
        assertTrue(ex.getMessage().contains("EDPA_SCENARIO_LOAD_FAILED"),
                "异常消息应含结构化错误码 EDPA_SCENARIO_LOAD_FAILED");
    }

    @Test
    @DisplayName("ER-4 错误码: governance 目录缺失时异常消息含 EDPA_SCENARIO_LOAD_FAILED")
    void validateScenarioConfig_noGovernanceDir_containsErrorCode(@TempDir Path tempDir) {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EdpConfigValidator.validateScenarioConfig(tempDir));
        assertTrue(ex.getMessage().contains("EDPA_SCENARIO_LOAD_FAILED"),
                "异常消息应含结构化错误码 EDPA_SCENARIO_LOAD_FAILED");
    }

    // ===== 装配链路错误码透传验证 =====

    @Test
    @DisplayName("ER-5 错误码透传: assemble() 包装后 cause 消息含 EDPA_MODEL_CONFIG_MISSING")
    void assemble_modelConfigMissing_causeContainsErrorCode() {
        EdpaSpringBootConfig globalConfig = new EdpaSpringBootConfig();
        globalConfig.setScenarioHome("scenarios/default");
        DeepAgentProperties globalDeepProps = new DeepAgentProperties();

        InstanceConfig cfg = new InstanceConfig();
        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("bad-model-agent", cfg);

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "bad-model-agent".equals(params.getAgentName())), any()))
                    .thenThrow(new IllegalStateException(
                            "EDPA_MODEL_CONFIG_MISSING: Backend apiKey missing"));

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> EdpaMultiInstanceAssembler.assemble(
                            globalConfig, globalDeepProps, instances, null));

            assertTrue(ex.getMessage().contains("EDPA_INSTANCE_ASSEMBLY_FAILED"),
                    "外层异常应含 EDPA_INSTANCE_ASSEMBLY_FAILED");
            assertNotNull(ex.getCause(), "应有 cause 异常");
            assertTrue(ex.getCause().getMessage().contains("EDPA_MODEL_CONFIG_MISSING"),
                    "cause 消息应含 EDPA_MODEL_CONFIG_MISSING");
        }
    }

    @Test
    @DisplayName("ER-4 错误码透传: assemble() 包装后 cause 消息含 EDPA_SCENARIO_LOAD_FAILED")
    void assemble_scenarioLoadFailed_causeContainsErrorCode() {
        EdpaSpringBootConfig globalConfig = new EdpaSpringBootConfig();
        globalConfig.setScenarioHome("scenarios/default");
        DeepAgentProperties globalDeepProps = new DeepAgentProperties();

        InstanceConfig cfg = new InstanceConfig();
        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("bad-scenario-agent", cfg);

        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "bad-scenario-agent".equals(params.getAgentName())), any()))
                    .thenThrow(new IllegalStateException(
                            "EDPA_SCENARIO_LOAD_FAILED: scenarioHome directory not found: /nonexistent"));

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> EdpaMultiInstanceAssembler.assemble(
                            globalConfig, globalDeepProps, instances, null));

            assertTrue(ex.getMessage().contains("EDPA_INSTANCE_ASSEMBLY_FAILED"),
                    "外层异常应含 EDPA_INSTANCE_ASSEMBLY_FAILED");
            assertNotNull(ex.getCause(), "应有 cause 异常");
            assertTrue(ex.getCause().getMessage().contains("EDPA_SCENARIO_LOAD_FAILED"),
                    "cause 消息应含 EDPA_SCENARIO_LOAD_FAILED");
        }
    }
}
