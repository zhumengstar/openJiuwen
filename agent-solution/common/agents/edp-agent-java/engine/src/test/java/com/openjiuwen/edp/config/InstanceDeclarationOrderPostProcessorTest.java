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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Issue 274 单元测试：InstanceDeclarationOrderPostProcessor.
 *
 * <p>验证 PostProcessor 从 YAML 提取实例声明顺序并正确存储到 Environment。
 * 核心断言：SnakeYAML 返回的 LinkedHashMap keySet 保留 YAML 写入顺序。</p>
 */
@DisplayName("Issue 274: InstanceDeclarationOrderPostProcessor YAML 声明顺序提取")
class InstanceDeclarationOrderPostProcessorTest {
    @TempDir
    Path tempDir;

    @Test
    @DisplayName("单文档 YAML → 提取 instances key 声明顺序")
    void postProcessor_extractsYamlDeclarationOrder() throws Exception {
        String yaml = ""
                + "deep-agent:\n"
                + "  instances:\n"
                + "    code-assistant:\n"
                + "      scenario: scenarios/code\n"
                + "    data-assistant:\n"
                + "      scenario: scenarios/data\n";
        Path yamlFile = writeTempYaml(yaml);

        ConfigurableEnvironment env = createEnvironmentWithYaml(yamlFile);
        addInstanceProperties(env);

        new InstanceDeclarationOrderPostProcessor()
                .postProcessEnvironment(env, new SpringApplication());

        String stored = env.getProperty(
                InstanceDeclarationOrderPostProcessor.ORDER_PROPERTY);
        assertEquals("code-assistant,data-assistant", stored);
    }

    @Test
    @DisplayName("多文档 YAML → 仅激活 profile 的 instances 纳入")
    void postProcessor_multiDocumentYaml_activeProfileOnly() throws Exception {
        String yaml = ""
                + "deep-agent:\n"
                + "  instances:\n"
                + "    default-doc-instance:\n"
                + "      scenario: scenarios/default\n"
                + "---\n"
                + "spring:\n"
                + "  config:\n"
                + "    activate:\n"
                + "      on-profile: multi\n"
                + "deep-agent:\n"
                + "  instances:\n"
                + "    code-assistant:\n"
                + "      scenario: scenarios/code\n"
                + "    data-assistant:\n"
                + "      scenario: scenarios/data\n";
        Path yamlFile = writeTempYaml(yaml);

        ConfigurableEnvironment env = createEnvironmentWithYaml(yamlFile);
        env.getPropertySources().addFirst(new MapPropertySource("profiles",
                Map.of("spring.profiles.active", "multi")));
        addInstanceProperties(env);

        new InstanceDeclarationOrderPostProcessor()
                .postProcessEnvironment(env, new SpringApplication());

        String stored = env.getProperty(
                InstanceDeclarationOrderPostProcessor.ORDER_PROPERTY);
        assertTrue(stored != null);
        assertTrue(stored.contains("code-assistant"));
        assertTrue(stored.contains("data-assistant"));
    }

    @Test
    @DisplayName("YAML 无 instances 节点 → 不写入 ORDER_PROPERTY")
    void postProcessor_noInstances_doesNotWriteOrder() throws Exception {
        String yaml = ""
                + "some:\n"
                + "  other:\n"
                + "    config: value\n";
        Path yamlFile = writeTempYaml(yaml);

        ConfigurableEnvironment env = createEnvironmentWithYaml(yamlFile);
        env.getPropertySources().addFirst(new MapPropertySource("test",
                Map.of("deep-agent.instances.code-assistant.scenario", "scenarios/code")));

        new InstanceDeclarationOrderPostProcessor()
                .postProcessEnvironment(env, new SpringApplication());

        String stored = env.getProperty(
                InstanceDeclarationOrderPostProcessor.ORDER_PROPERTY);
        assertNull(stored);
    }

    @Test
    @DisplayName("YAML 格式异常 → 不阻断启动，ORDER_PROPERTY 不写入")
    void postProcessor_yamlParseError_doesNotBlockStartup() throws Exception {
        String invalidYaml = "deep-agent:\n  instances:\n    - this is: invalid: yaml: [[\n";
        Path yamlFile = writeTempYaml(invalidYaml);

        ConfigurableEnvironment env = createEnvironmentWithYaml(yamlFile);
        addInstanceProperties(env);

        new InstanceDeclarationOrderPostProcessor()
                .postProcessEnvironment(env, new SpringApplication());

        String stored = env.getProperty(
                InstanceDeclarationOrderPostProcessor.ORDER_PROPERTY);
        assertNull(stored);
    }

    private Path writeTempYaml(String content) throws Exception {
        Path yamlFile = tempDir.resolve("application.yml");
        Files.writeString(yamlFile, content);
        return yamlFile;
    }

    private ConfigurableEnvironment createEnvironmentWithYaml(Path yamlFile) {
        StandardEnvironment env = new StandardEnvironment();
        Map<String, Object> props = new HashMap<>();
        props.put("spring.config.location", yamlFile.toString());
        env.getPropertySources().addFirst(new MapPropertySource("testConfig", props));
        return env;
    }

    private void addInstanceProperties(ConfigurableEnvironment env) {
        Map<String, Object> props = new HashMap<>();
        props.put("deep-agent.instances.code-assistant.scenario", "scenarios/code");
        props.put("deep-agent.instances.data-assistant.scenario", "scenarios/data");
        env.getPropertySources().addFirst(new MapPropertySource("testInstances", props));
    }
}
