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

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.Resource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * YamlConfigSupport 单元测试.
 *
 * <p>覆盖 hasInstanceConfig 和 resolveYamlResources 方法的各种场景。</p>
 *
 * @since 2026-01-01
 */
class YamlConfigSupportTest {
    @Test
    void hasInstanceConfig_present_returnsTrue() {
        ConfigurableEnvironment env = new StandardEnvironment();
        Map<String, Object> props = new HashMap<>();
        props.put("deep-agent.instances.code-assistant.scenario", "./scenarios/code-review");
        env.getPropertySources().addFirst(new MapPropertySource("test", props));

        assertThat(YamlConfigSupport.hasInstanceConfig(env)).isTrue();
    }

    @Test
    void hasInstanceConfig_absent_returnsFalse() {
        ConfigurableEnvironment env = new StandardEnvironment();
        Map<String, Object> props = new HashMap<>();
        props.put("deep-agent.model.model", "deepseek-v4-pro");
        env.getPropertySources().addFirst(new MapPropertySource("test", props));

        assertThat(YamlConfigSupport.hasInstanceConfig(env)).isFalse();
    }

    @Test
    void hasInstanceConfig_emptyEnvironment_returnsFalse() {
        ConfigurableEnvironment env = new StandardEnvironment();
        assertThat(YamlConfigSupport.hasInstanceConfig(env)).isFalse();
    }

    @Test
    void resolveYamlResources_noConfigLocation_returnsClasspathDefaults() {
        ConfigurableEnvironment env = new StandardEnvironment();
        List<Resource> resources = YamlConfigSupport.resolveYamlResources(env);

        assertThat(resources).hasSize(2);
        assertThat(resources.get(0).getFilename()).isEqualTo("application.yml");
        assertThat(resources.get(1).getFilename()).isEqualTo("application.yaml");
    }

    @Test
    void resolveYamlResources_withConfigLocation_returnsSpecifiedFiles() {
        ConfigurableEnvironment env = new StandardEnvironment();
        Map<String, Object> props = new HashMap<>();
        props.put("spring.config.location", "/opt/config/app.yml,/opt/config/extra.yaml");
        env.getPropertySources().addFirst(new MapPropertySource("test", props));

        List<Resource> resources = YamlConfigSupport.resolveYamlResources(env);

        assertThat(resources).hasSize(2);
        assertThat(resources.get(0).getFilename()).isEqualTo("app.yml");
        assertThat(resources.get(1).getFilename()).isEqualTo("extra.yaml");
    }

    @Test
    void resolveYamlResources_configLocationWithSpaces_trimsPaths() {
        ConfigurableEnvironment env = new StandardEnvironment();
        Map<String, Object> props = new HashMap<>();
        props.put("spring.config.location", "  /opt/config/app.yml  ,  /opt/config/extra.yaml  ");
        env.getPropertySources().addFirst(new MapPropertySource("test", props));

        List<Resource> resources = YamlConfigSupport.resolveYamlResources(env);

        assertThat(resources).hasSize(2);
    }

    @Test
    void resolveYamlResources_nonYamlConfigLocation_returnsDefaults() {
        ConfigurableEnvironment env = new StandardEnvironment();
        Map<String, Object> props = new HashMap<>();
        props.put("spring.config.location", "/opt/config/application.properties");
        env.getPropertySources().addFirst(new MapPropertySource("test", props));

        List<Resource> resources = YamlConfigSupport.resolveYamlResources(env);

        assertThat(resources).hasSize(2);
        assertThat(resources.get(0).getFilename()).isEqualTo("application.yml");
    }

    @Test
    void resolveYamlResources_emptyConfigLocation_returnsDefaults() {
        ConfigurableEnvironment env = new StandardEnvironment();
        Map<String, Object> props = new HashMap<>();
        props.put("spring.config.location", "");
        env.getPropertySources().addFirst(new MapPropertySource("test", props));

        List<Resource> resources = YamlConfigSupport.resolveYamlResources(env);

        assertThat(resources).hasSize(2);
        assertThat(resources.get(0).getFilename()).isEqualTo("application.yml");
        assertThat(resources.get(1).getFilename()).isEqualTo("application.yaml");
    }
}
