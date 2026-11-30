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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * DuplicateYamlKeyDetectingPostProcessor 单元测试（设计文档 §7.4 / §3.1）.
 *
 * <p>验证 {@link DuplicateYamlKeyDetectingPostProcessor} 的核心行为：
 * <ul>
 *   <li>YAML 含重复 instances key → 抛出 {@code EDPA_INSTANCE_NAME_DUPLICATE}（异常包装逻辑）</li>
 *   <li>合法 YAML → 正常通过，不抛异常</li>
 *   <li>无 {@code deep-agent.instances} 配置 → 不触发检测（单实例兼容）</li>
 *   <li>非重复 key 的 YAML 解析错误 → 不拦截，交由 Spring Boot 处理</li>
 *   <li>多 YAML 文件场景（spring.config.location 多文件）</li>
 * </ul>
 *
 * <p>SnakeYAML 原始 {@code DuplicateKeyException} 的抛出行为由
 * {@link DuplicateInstanceNameYamlTest} 覆盖，本测试聚焦 PostProcessor 层的
 * 异常包装与边界条件。</p>
 */
@DisplayName("DuplicateYamlKeyDetectingPostProcessor 单元测试")
class DuplicateYamlKeyDetectingPostProcessorTest {
    @TempDir
    Path tempDir;

    private DuplicateYamlKeyDetectingPostProcessor processor;
    private SpringApplication application;

    @BeforeEach
    void setUp() {
        processor = new DuplicateYamlKeyDetectingPostProcessor();
        application = new SpringApplication();
    }

    /**
     * 创建含 deep-agent.instances 属性的 Environment.
     *
     * @return 含实例配置的 StandardEnvironment
     */
    private StandardEnvironment createEnvironmentWithInstances() {
        StandardEnvironment env = new StandardEnvironment();
        Map<String, Object> props = new HashMap<>();
        props.put("deep-agent.instances.code-assistant.scenario", "scenario-a");
        env.getPropertySources().addFirst(new MapPropertySource("test-instances", props));
        return env;
    }

    /**
     * 创建不含 deep-agent.instances 属性的 Environment.
     *
     * @return 不含实例配置的 StandardEnvironment
     */
    private StandardEnvironment createEnvironmentWithoutInstances() {
        StandardEnvironment env = new StandardEnvironment();
        Map<String, Object> props = new HashMap<>();
        props.put("spring.application.name", "test-app");
        props.put("deep-agent.model", "gpt-4");
        env.getPropertySources().addFirst(new MapPropertySource("test-config", props));
        return env;
    }

    /**
     * 写入临时 YAML 文件.
     *
     * @param filename 文件名
     * @param content 文件内容
     * @return 写入的文件 Path
     * @throws IOException 写入失败时抛出
     */
    private Path writeYamlFile(String filename, String content) throws IOException {
        Path file = tempDir.resolve(filename);
        Files.writeString(file, content);
        return file;
    }

    // ========== 异常包装：DuplicateKeyException → EDPA_INSTANCE_NAME_DUPLICATE ==========

    @Test
    @DisplayName("YAML 含重复 instances key → postProcessEnvironment 抛出 EDPA_INSTANCE_NAME_DUPLICATE")
    void postProcessEnvironment_duplicateKey_throwsWrappedException() throws IOException {
        String yamlContent = "deep-agent:\n"
                + "  instances:\n"
                + "    code-assistant:\n"
                + "      scenario: scenario-a\n"
                + "    code-assistant:\n"
                + "      scenario: scenario-b\n";

        Path yamlFile = writeYamlFile("application.yml", yamlContent);

        StandardEnvironment env = createEnvironmentWithInstances();
        env.getPropertySources().addFirst(new MapPropertySource("config-location",
                Map.of("spring.config.location", yamlFile.toString())));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(env, application));

        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_DUPLICATE"),
                "error message should contain EDPA_INSTANCE_NAME_DUPLICATE: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("duplicate instance name key"),
                "error message should describe duplicate instance name: " + ex.getMessage());
        assertTrue(ex.getCause() instanceof org.yaml.snakeyaml.constructor.DuplicateKeyException,
                "root cause should be DuplicateKeyException");
    }

    @Test
    @DisplayName("YAML 含重复 instances key（.yaml 扩展名）→ 同样检测")
    void postProcessEnvironment_duplicateKey_yamlExtension_throws() throws IOException {
        String yamlContent = "deep-agent:\n"
                + "  instances:\n"
                + "    dup:\n"
                + "      scenario: a\n"
                + "    dup:\n"
                + "      scenario: b\n";

        Path yamlFile = writeYamlFile("application.yaml", yamlContent);

        StandardEnvironment env = createEnvironmentWithInstances();
        env.getPropertySources().addFirst(new MapPropertySource("config-location",
                Map.of("spring.config.location", yamlFile.toString())));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(env, application));

        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_DUPLICATE"));
    }

    @Test
    @DisplayName("异常消息包含原始 SnakeYAML 解析错误信息")
    void postProcessEnvironment_errorMessageIncludesSnakeYamlDetail() throws IOException {
        String yamlContent = "deep-agent:\n"
                + "  instances:\n"
                + "    code-assistant:\n"
                + "      scenario: scenario-a\n"
                + "    code-assistant:\n"
                + "      scenario: scenario-b\n";

        Path yamlFile = writeYamlFile("application.yml", yamlContent);

        StandardEnvironment env = createEnvironmentWithInstances();
        env.getPropertySources().addFirst(new MapPropertySource("config-location",
                Map.of("spring.config.location", yamlFile.toString())));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(env, application));

        assertTrue(ex.getMessage().contains("SnakeYAML parse error"),
                "error message should reference SnakeYAML parse error: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("code-assistant")
                || ex.getMessage().contains("dup"),
                "error message should contain conflicting key name: " + ex.getMessage());
    }

    // ========== 合法 YAML 正常通过 ==========

    @Test
    @DisplayName("合法 YAML（无重复 key）→ postProcessEnvironment 正常通过")
    void postProcessEnvironment_validYaml_noException() throws IOException {
        String yamlContent = "deep-agent:\n"
                + "  instances:\n"
                + "    code-assistant:\n"
                + "      scenario: scenario-a\n"
                + "    data-assistant:\n"
                + "      scenario: scenario-b\n";

        Path yamlFile = writeYamlFile("application.yml", yamlContent);

        StandardEnvironment env = createEnvironmentWithInstances();
        env.getPropertySources().addFirst(new MapPropertySource("config-location",
                Map.of("spring.config.location", yamlFile.toString())));

        assertDoesNotThrow(() -> processor.postProcessEnvironment(env, application));
    }

    @Test
    @DisplayName("合法 YAML 含非 instances 的重复 key → 仍触发检测（allowDuplicateKeys=false 影响全文件）")
    void postProcessEnvironment_nonInstanceDuplicateKey_stillDetected() throws IOException {
        // allowDuplicateKeys=false 影响整个 YAML 文件，非仅 instances 段
        String yamlContent = "deep-agent:\n"
                + "  instances:\n"
                + "    code-assistant:\n"
                + "      scenario: scenario-a\n"
                + "  model: gpt-4\n"
                + "  model: gpt-3.5\n";

        Path yamlFile = writeYamlFile("application.yml", yamlContent);

        StandardEnvironment env = createEnvironmentWithInstances();
        env.getPropertySources().addFirst(new MapPropertySource("config-location",
                Map.of("spring.config.location", yamlFile.toString())));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(env, application));

        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_DUPLICATE"));
    }

    // ========== 无 instances 配置 → 不触发检测（单实例兼容） ==========

    @Test
    @DisplayName("无 deep-agent.instances 配置 → 不触发检测（单实例兼容）")
    void postProcessEnvironment_noInstanceConfig_noDetection() throws IOException {
        // 即使 YAML 中有重复 key，但由于无 instances 配置，不触发检测
        String yamlContent = "spring:\n"
                + "  application:\n"
                + "    name: test\n"
                + "  application:\n"
                + "    name: other\n";

        Path yamlFile = writeYamlFile("application.yml", yamlContent);

        StandardEnvironment env = createEnvironmentWithoutInstances();
        env.getPropertySources().addFirst(new MapPropertySource("config-location",
                Map.of("spring.config.location", yamlFile.toString())));

        // 无 instances 配置，hasInstanceConfig 返回 false，不解析 YAML
        assertDoesNotThrow(() -> processor.postProcessEnvironment(env, application));
    }

    @Test
    @DisplayName("Environment 中仅有 deep-agent.instances 前缀属性 → hasInstanceConfig 返回 true")
    void postProcessEnvironment_instancePrefixProperty_triggersDetection() throws IOException {
        String yamlContent = "deep-agent:\n"
                + "  instances:\n"
                + "    dup:\n"
                + "      scenario: a\n"
                + "    dup:\n"
                + "      scenario: b\n";

        Path yamlFile = writeYamlFile("application.yml", yamlContent);

        StandardEnvironment env = new StandardEnvironment();
        Map<String, Object> props = new HashMap<>();
        // 仅设置一个 instances 前缀属性（模拟 Environment 中已绑定 instances 配置）
        props.put("deep-agent.instances.code-assistant.scenario", "scenario-a");
        props.put("spring.config.location", yamlFile.toString());
        env.getPropertySources().addFirst(new MapPropertySource("test", props));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(env, application));

        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_DUPLICATE"));
    }

    // ========== 非 DuplicateKey 异常 → 不拦截 ==========

    @Test
    @DisplayName("YAML 语法错误（非重复 key）→ 不拦截，交由 Spring Boot 处理")
    void postProcessEnvironment_yamlSyntaxError_notIntercepted() throws IOException {
        // 无效 YAML 语法（缩进错误导致解析异常）
        String yamlContent = "deep-agent:\n"
                + "  instances:\n"
                + "    code-assistant:\n"
                + "   scenario: scenario-a\n" // 缩进错误
                + "      [invalid: yaml: structure\n";

        Path yamlFile = writeYamlFile("application.yml", yamlContent);

        StandardEnvironment env = createEnvironmentWithInstances();
        env.getPropertySources().addFirst(new MapPropertySource("config-location",
                Map.of("spring.config.location", yamlFile.toString())));

        // 非 DuplicateKeyException 的解析错误不拦截
        assertDoesNotThrow(() -> processor.postProcessEnvironment(env, application));
    }

    @Test
    @DisplayName("YAML 文件不存在 → 不抛异常（静默跳过）")
    void postProcessEnvironment_fileNotExists_noException() {
        StandardEnvironment env = createEnvironmentWithInstances();
        env.getPropertySources().addFirst(new MapPropertySource("config-location",
                Map.of("spring.config.location", "/nonexistent/path/application.yml")));

        assertDoesNotThrow(() -> processor.postProcessEnvironment(env, application));
    }

    // ========== spring.config.location 多文件 ==========

    @Test
    @DisplayName("spring.config.location 多文件，第一个文件含重复 key → fail-fast")
    void postProcessEnvironment_multipleFiles_firstHasDup_throws() throws IOException {
        String yamlWithDup = "deep-agent:\n"
                + "  instances:\n"
                + "    dup:\n"
                + "      scenario: a\n"
                + "    dup:\n"
                + "      scenario: b\n";

        String yamlValid = "deep-agent:\n"
                + "  instances:\n"
                + "    code-assistant:\n"
                + "      scenario: scenario-a\n";

        Path dupFile = writeYamlFile("dup.yml", yamlWithDup);
        Path validFile = writeYamlFile("valid.yml", yamlValid);

        StandardEnvironment env = createEnvironmentWithInstances();
        env.getPropertySources().addFirst(new MapPropertySource("config-location",
                Map.of("spring.config.location", dupFile + "," + validFile)));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(env, application));

        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_DUPLICATE"));
    }

    @Test
    @DisplayName("spring.config.location 多文件，第二个文件含重复 key → fail-fast")
    void postProcessEnvironment_multipleFiles_secondHasDup_throws() throws IOException {
        String yamlValid = "deep-agent:\n"
                + "  instances:\n"
                + "    code-assistant:\n"
                + "      scenario: scenario-a\n";

        String yamlWithDup = "deep-agent:\n"
                + "  instances:\n"
                + "    dup:\n"
                + "      scenario: a\n"
                + "    dup:\n"
                + "      scenario: b\n";

        Path validFile = writeYamlFile("valid.yml", yamlValid);
        Path dupFile = writeYamlFile("dup.yml", yamlWithDup);

        StandardEnvironment env = createEnvironmentWithInstances();
        env.getPropertySources().addFirst(new MapPropertySource("config-location",
                Map.of("spring.config.location", validFile + "," + dupFile)));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(env, application));

        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_DUPLICATE"));
    }

    @Test
    @DisplayName("spring.config.location 多文件，全部合法 → 正常通过")
    void postProcessEnvironment_multipleFiles_allValid_noException() throws IOException {
        String yaml1 = "deep-agent:\n"
                + "  instances:\n"
                + "    code-assistant:\n"
                + "      scenario: scenario-a\n";

        String yaml2 = "deep-agent:\n"
                + "  instances:\n"
                + "    data-assistant:\n"
                + "      scenario: scenario-b\n";

        Path file1 = writeYamlFile("app1.yml", yaml1);
        Path file2 = writeYamlFile("app2.yml", yaml2);

        StandardEnvironment env = createEnvironmentWithInstances();
        env.getPropertySources().addFirst(new MapPropertySource("config-location",
                Map.of("spring.config.location", file1 + "," + file2)));

        assertDoesNotThrow(() -> processor.postProcessEnvironment(env, application));
    }

    // ========== spring.config.location 非 .yml/.yaml 文件 → 跳过 ==========

    @Test
    @DisplayName("spring.config.location 指向 .properties 文件 → 不解析（非 YAML）")
    void postProcessEnvironment_propertiesFile_notParsed() throws IOException {
        String propertiesContent = "deep-agent.instances.code-assistant.scenario=scenario-a\n"
                + "deep-agent.instances.code-assistant.scenario=scenario-b\n";

        Path propFile = writeYamlFile("application.properties", propertiesContent);

        StandardEnvironment env = createEnvironmentWithInstances();
        env.getPropertySources().addFirst(new MapPropertySource("config-location",
                Map.of("spring.config.location", propFile.toString())));

        // .properties 文件不是 YAML，不会被解析
        assertDoesNotThrow(() -> processor.postProcessEnvironment(env, application));
    }

    @Test
    @DisplayName("spring.config.location 未设置 → 回退到 classpath application.yml（测试环境通常不存在）→ 不抛异常")
    void postProcessEnvironment_noConfigLocation_fallbackClasspath() {
        StandardEnvironment env = createEnvironmentWithInstances();
        // 不设置 spring.config.location，回退到 classpath application.yml
        // 测试 classpath 中通常无 application.yml 或无重复 key → 不抛异常

        assertDoesNotThrow(() -> processor.postProcessEnvironment(env, application));
    }

    // ========== 空 / 边界条件 ==========

    @Test
    @DisplayName("spring.config.location 为空字符串 → 回退到 classpath → 不抛异常")
    void postProcessEnvironment_emptyConfigLocation_fallbackClasspath() {
        StandardEnvironment env = createEnvironmentWithInstances();
        env.getPropertySources().addFirst(new MapPropertySource("config-location",
                Map.of("spring.config.location", "")));

        assertDoesNotThrow(() -> processor.postProcessEnvironment(env, application));
    }

    @Test
    @DisplayName("三实例 YAML 含两对重复 → fail-fast 检测到第一对重复")
    void postProcessEnvironment_tripleInstanceTwoPairsDuplicate_throws() throws IOException {
        String yamlContent = "deep-agent:\n"
                + "  instances:\n"
                + "    code-assistant:\n"
                + "      scenario: a\n"
                + "    code-assistant:\n"
                + "      scenario: b\n"
                + "    data-assistant:\n"
                + "      scenario: c\n"
                + "    data-assistant:\n"
                + "      scenario: d\n";

        Path yamlFile = writeYamlFile("application.yml", yamlContent);

        StandardEnvironment env = createEnvironmentWithInstances();
        env.getPropertySources().addFirst(new MapPropertySource("config-location",
                Map.of("spring.config.location", yamlFile.toString())));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(env, application));

        assertTrue(ex.getMessage().contains("EDPA_INSTANCE_NAME_DUPLICATE"));
    }
}
