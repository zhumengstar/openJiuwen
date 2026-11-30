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

import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;

import java.util.ArrayList;
import java.util.List;

/**
 * YAML 配置文件解析共享工具（Issue 274 后续优化）.
 *
 * <p>提取 {@code DuplicateYamlKeyDetectingPostProcessor} 和
 * {@code InstanceDeclarationOrderPostProcessor} 的公共逻辑：
 * <ul>
 *   <li>{@link #hasInstanceConfig} — 检查 Environment 中是否存在 deep-agent.instances.* 属性</li>
 *   <li>{@link #resolveYamlResources} — 解析 YAML 配置文件 Resource 列表</li>
 * </ul>
 *
 * @since 2026-01-01
 */
public final class YamlConfigSupport {
    /** 实例配置属性前缀 */
    private static final String INSTANCE_PREFIX = "deep-agent.instances.";

    private YamlConfigSupport() {
    }

    /**
     * 检查 Environment 中是否存在 deep-agent.instances.* 属性.
     *
     * @param environment Spring Environment
     * @return true 表示存在实例配置
     */
    public static boolean hasInstanceConfig(ConfigurableEnvironment environment) {
        for (PropertySource<?> ps : environment.getPropertySources()) {
            if (ps instanceof EnumerablePropertySource<?> enumerable) {
                if (containsInstanceKey(enumerable.getPropertyNames())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 检查属性名数组中是否包含实例配置 key.
     *
     * @param propertyNames 属性名数组
     * @return true 表示存在以 INSTANCE_PREFIX 开头的属性
     */
    private static boolean containsInstanceKey(String[] propertyNames) {
        for (String name : propertyNames) {
            if (name.startsWith(INSTANCE_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析 YAML 配置文件 Resource 列表.
     *
     * <p>解析规则：</p>
     * <ol>
     *   <li>若 {@code spring.config.location} 指定了 .yml/.yaml 文件，按逗号分割返回</li>
     *   <li>否则返回 classpath:application.yml 和 classpath:application.yaml</li>
     * </ol>
     *
     * @param environment Spring Environment
     * @return YAML Resource 列表（可能为空，调用方需检查 exists()）
     */
    public static List<Resource> resolveYamlResources(ConfigurableEnvironment environment) {
        List<Resource> resources = new ArrayList<>();
        String configLocation = environment.getProperty("spring.config.location");
        if (configLocation != null) {
            for (String path : configLocation.split(",")) {
                String trimmed = path.trim();
                if (trimmed.endsWith(".yml") || trimmed.endsWith(".yaml")) {
                    resources.add(new FileSystemResource(trimmed));
                }
            }
        }
        if (resources.isEmpty()) {
            resources.add(new ClassPathResource("application.yml"));
            resources.add(new ClassPathResource("application.yaml"));
        }
        return resources;
    }
}
