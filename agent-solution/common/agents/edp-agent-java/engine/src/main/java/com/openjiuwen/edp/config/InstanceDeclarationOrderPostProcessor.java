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

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.Resource;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 实例声明顺序保留 EnvironmentPostProcessor（Issue 274 方案 C）.
 *
 * <p>在 Spring Boot 配置绑定前，用 SnakeYAML 重新解析 YAML 配置文件，
 * 从 {@code deep-agent.instances} 映射节点中提取 key 的声明顺序，
 * 存入专用 {@link MapPropertySource}（最低优先级，不覆盖实际配置值）。</p>
 *
 * <p>解决 {@link InstanceDeclarationOrderResolver#resolve} 依赖
 * {@link EnumerablePropertySource#getPropertyNames()}（HashMap keySet，顺序不稳定）
 * 导致声明顺序丢失的问题。</p>
 *
 * <p><b>执行顺序</b>：必须在 {@code DuplicateYamlKeyDetectingPostProcessor} 之后执行，
 * 确保重复 key 已被检测拦截后才提取顺序。注册文件的行序保证此依赖。</p>
 *
 * <p><b>异常处理</b>：YAML 解析失败不阻断启动，降级到 ApplicationArguments 路径
 * （由 {@link InstanceDeclarationOrderResolver#resolve(Environment, String[])} 处理）。</p>
 *
 * @since 2026-01-01
 */
public class InstanceDeclarationOrderPostProcessor implements EnvironmentPostProcessor {
    /** PostProcessor 存储声明顺序的属性名（_internal 前缀，不绑定到 Config POJO） */
    static final String ORDER_PROPERTY =
            "deep-agent._internal.instances-declaration-order";

    private static final String ROOT_KEY = "deep-agent";
    private static final String INSTANCES_KEY = "instances";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment,
                                        SpringApplication application) {
        if (!YamlConfigSupport.hasInstanceConfig(environment)) {
            return;
        }

        List<Resource> yamlResources = YamlConfigSupport.resolveYamlResources(environment);
        if (yamlResources.isEmpty()) {
            return;
        }

        LinkedHashSet<String> declarationOrder = new LinkedHashSet<>();
        String activeProfiles = environment.getProperty("spring.profiles.active", "");

        for (Resource resource : yamlResources) {
            if (!resource.exists()) {
                continue;
            }
            try (InputStream is = resource.getInputStream()) {
                Yaml yaml = new Yaml();
                Iterable<Object> documents = yaml.loadAll(is);
                for (Object doc : documents) {
                    if (!(doc instanceof Map)) {
                        continue;
                    }
                    @SuppressWarnings("unchecked")
                    Map<String, Object> root = (Map<String, Object>) doc;
                    if (!shouldProcessDocument(root, activeProfiles)) {
                        continue;
                    }
                    extractInstanceNames(root, declarationOrder);
                }
            } catch (IOException e) {
                // YAML I/O 失败不阻断启动，降级到 ApplicationArguments 路径
            } catch (Exception e) {
                // YAML 解析异常不阻断启动，降级到 ApplicationArguments 路径
            }
        }

        if (declarationOrder.isEmpty()) {
            return;
        }

        String orderValue = String.join(",", declarationOrder);
        Map<String, Object> orderMap = new HashMap<>();
        orderMap.put(ORDER_PROPERTY, orderValue);
        // addLast：最低优先级，不覆盖实际配置值
        environment.getPropertySources().addLast(
                new MapPropertySource("edpaInstanceDeclarationOrder", orderMap));
    }

    /**
     * 判断 YAML 文档是否应被处理.
     *
     * <p>多文档 YAML（含 {@code ---} 分割）中，带 {@code spring.config.activate.on-profile}
     * 的文档仅在对应 profile 激活时处理；无 activate 段的文档始终处理。</p>
     *
     * @param root YAML 文档根 Map
     * @param activeProfiles 当前激活的 profile 列表（逗号分隔）
     * @return true 表示该文档应被处理
     */
    @SuppressWarnings("unchecked")
    private boolean shouldProcessDocument(Map<String, Object> root, String activeProfiles) {
        Object springObj = root.get("spring");
        if (!(springObj instanceof Map)) {
            return true;
        }
        Map<String, Object> spring = (Map<String, Object>) springObj;
        Object configObj = spring.get("config");
        if (!(configObj instanceof Map)) {
            return true;
        }
        Map<String, Object> config = (Map<String, Object>) configObj;
        Object activateObj = config.get("activate");
        if (!(activateObj instanceof Map)) {
            return true;
        }
        Map<String, Object> activate = (Map<String, Object>) activateObj;
        Object onProfile = activate.get("on-profile");
        if (onProfile == null) {
            return true;
        }
        Set<String> active = parseProfiles(activeProfiles);
        if (onProfile instanceof String) {
            return active.contains(onProfile);
        }
        if (onProfile instanceof List) {
            for (Object p : (List<?>) onProfile) {
                if (active.contains(String.valueOf(p))) {
                    return true;
                }
            }
            return false;
        }
        return true;
    }

    private Set<String> parseProfiles(String activeProfiles) {
        Set<String> profiles = new LinkedHashSet<>();
        if (activeProfiles == null || activeProfiles.isBlank()) {
            return profiles;
        }
        for (String p : activeProfiles.split(",")) {
            String trimmed = p.trim();
            if (!trimmed.isEmpty()) {
                profiles.add(trimmed);
            }
        }
        return profiles;
    }

    /**
     * 从 YAML 文档根 Map 导航到 deep-agent.instances，提取 key 顺序.
     *
     * <p>SnakeYAML {@code loadAll()} 返回的 Map 是 LinkedHashMap，
     * key 顺序 = YAML 映射节点的写入顺序。</p>
     *
     * @param root YAML 文档根 Map
     * @param declarationOrder 提取的实例声明顺序集合
     */
    @SuppressWarnings("unchecked")
    private void extractInstanceNames(Map<String, Object> root,
                                       LinkedHashSet<String> declarationOrder) {
        Object deepAgentObj = root.get(ROOT_KEY);
        if (!(deepAgentObj instanceof Map)) {
            return;
        }
        Map<String, Object> deepAgent = (Map<String, Object>) deepAgentObj;
        Object instancesObj = deepAgent.get(INSTANCES_KEY);
        if (!(instancesObj instanceof Map)) {
            return;
        }
        Map<String, Object> instances = (Map<String, Object>) instancesObj;
        for (String name : instances.keySet()) {
            if (name != null && !name.isEmpty()) {
                declarationOrder.add(name);
            }
        }
    }
}
