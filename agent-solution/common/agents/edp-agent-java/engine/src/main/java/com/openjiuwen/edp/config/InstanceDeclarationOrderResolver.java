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

import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 实例声明顺序解析器（Issue 274）.
 *
 * <p>从原始 Spring {@link Environment} 的 {@link EnumerablePropertySource} 中提取
 * {@code deep-agent.instances.<name>.<field>} 属性名，按首次出现顺序构建声明序列；
 * 再与绑定后的 {@code instances.keySet()} 一一校验，以声明序重排 {@link LinkedHashMap}。</p>
 *
 * <p>解决 Spring Binder 产生的 {@code LinkedHashMap} 在多配置源组合下不保证 YAML 声明顺序的问题，
 * 确保 {@code GET /a2a/agents} 返回顺序与配置声明一致，默认实例正确。</p>
 *
 * @since 2026-01-01
 */
public final class InstanceDeclarationOrderResolver {
    /** 配置前缀 */
    private static final String PREFIX = "deep-agent.instances.";

    /** PostProcessor 存储声明顺序的属性名（与 InstanceDeclarationOrderPostProcessor.ORDER_PROPERTY 一致） */
    private static final String ORDER_PROPERTY =
            "deep-agent._internal.instances-declaration-order";

    /** 已知的实例级字段后缀，用于从属性名中提取实例名段 */
    private static final List<String> FIELD_SUFFIXES = List.of(
            ".scenario", ".workspace", ".max-iterations",
            ".backend.", ".model.");

    private InstanceDeclarationOrderResolver() {
    }

    /**
     * 从 Environment 提取声明顺序.
     *
     * <p>主路径：读取 {@link InstanceDeclarationOrderPostProcessor} 在 YAML 解析阶段
     * 存入的 {@code _internal.instances-declaration-order} 属性（保序）。</p>
     *
     * <p>回退路径：PostProcessor 未运行或 YAML 中无 instances 节点时，
     * 退回 {@link #resolveFromPropertySources}（顺序可能不稳定）。</p>
     *
     * @param environment Spring Environment
     * @return 实例名声明顺序列表（去重，保持首次出现序）
     */
    public static List<String> resolve(Environment environment) {
        String stored = environment.getProperty(ORDER_PROPERTY);
        if (stored != null && !stored.isBlank()) {
            return Arrays.stream(stored.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
        }
        return resolveFromPropertySources(environment);
    }

    /**
     * 从 Environment + 命令行参数提取声明顺序（Issue 274 方案 A）.
     *
     * <p>合并规则（三级回退）：</p>
     * <ol>
     *     <li>命令行参数数组顺序优先（{@code --deep-agent.instances.<name>.*}）</li>
     *     <li>PostProcessor 存储的 YAML 声明顺序补充</li>
     *     <li>PropertySource 枚举兜底（仅当前两级均为空时）</li>
     * </ol>
     *
     * @param environment Spring Environment
     * @param sourceArgs  原始命令行参数数组（{@link org.springframework.boot.ApplicationArguments#getSourceArgs()}）
     * @return 实例名声明顺序列表（去重，保持首次出现序）
     */
    public static List<String> resolve(Environment environment, String[] sourceArgs) {
        LinkedHashSet<String> orderedNames = new LinkedHashSet<>();

        // 1. 先从命令行参数数组提取（按数组顺序，不受 HashMap 影响）
        if (sourceArgs != null) {
            for (String arg : sourceArgs) {
                if (arg == null || !arg.startsWith("--")) {
                    continue;
                }
                extractName(arg.substring(2)).ifPresent(orderedNames::add);
            }
        }

        // 2. 再从 PostProcessor 存储的 YAML 顺序补充
        String stored = environment.getProperty(ORDER_PROPERTY);
        if (stored != null && !stored.isBlank()) {
            for (String name : stored.split(",")) {
                String trimmed = name.trim();
                if (!trimmed.isEmpty()) {
                    orderedNames.add(trimmed);
                }
            }
        }

        // 3. 前两级均为空时，走 PropertySource 枚举兜底
        if (orderedNames.isEmpty()) {
            return resolveFromPropertySources(environment);
        }

        return new ArrayList<>(orderedNames);
    }

    /**
     * 从 PropertySource 枚举提取声明顺序（原 resolve() 逻辑，降级兜底）.
     *
     * <p>遍历所有 {@link EnumerablePropertySource}，按 PropertySource 优先级从高到低、
     * 同源内按 {@link EnumerablePropertySource#getPropertyNames()} 返回顺序提取实例名。</p>
     *
     * <p><b>注意</b>：{@code getPropertyNames()} 返回 {@code HashMap.keySet()}，
     * 顺序不稳定——此方法仅在主路径和辅路径均不可用时作为兜底。</p>
     *
     * @param environment Spring Environment
     * @return 实例名声明顺序列表（去重，保持首次出现序）
     */
    private static List<String> resolveFromPropertySources(Environment environment) {
        if (!(environment instanceof org.springframework.core.env.ConfigurableEnvironment configurableEnv)) {
            return new ArrayList<>();
        }
        Set<String> orderedNames = new LinkedHashSet<>();
        for (PropertySource<?> source : configurableEnv.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> enumerable)) {
                continue;
            }
            for (String property : enumerable.getPropertyNames()) {
                extractName(property).ifPresent(orderedNames::add);
            }
        }
        return new ArrayList<>(orderedNames);
    }

    /**
     * 按声明序重排 LinkedHashMap，并校验与绑定 keySet 一一对应.
     *
     * @param bound           Spring Binder 绑定后的实例 Map
     * @param declarationOrder 声明顺序列表
     * @return 按声明序重排后的 LinkedHashMap
     * @throws IllegalStateException 声明序与绑定 keySet 不一致
     */
    public static LinkedHashMap<String, InstanceConfig> order(
            Map<String, InstanceConfig> bound, List<String> declarationOrder) {
        if (bound == null || bound.isEmpty()) {
            return new LinkedHashMap<>();
        }
        if (declarationOrder == null || declarationOrder.isEmpty()) {
            // 无法提取声明序，直接返回原 Map（降级，不阻断启动）
            return new LinkedHashMap<>(bound);
        }

        // 校验声明序与绑定 keySet 一一对应
        Set<String> boundKeys = bound.keySet();
        Set<String> declaredSet = new LinkedHashSet<>(declarationOrder);
        if (!boundKeys.equals(declaredSet)) {
            throw new IllegalStateException(
                    "EDPA_INSTANCE_CONFIG_INVALID: instance declaration order mismatch: "
                            + "declared=" + declaredSet + ", bound=" + boundKeys);
        }

        // 按声明序重排
        LinkedHashMap<String, InstanceConfig> ordered = new LinkedHashMap<>();
        for (String name : declarationOrder) {
            ordered.put(name, bound.get(name));
        }
        return ordered;
    }

    /**
     * 从属性名中提取实例名段.
     *
     * <p>属性名格式为 {@code deep-agent.instances.<name>.<field>}，
     * 通过查找最早出现的字段后缀来截取 {@code <name>} 段。</p>
     *
     * @param property 属性名
     * @return 实例名（{@link Optional#empty()} 如果不属于实例配置）
     */
    private static Optional<String> extractName(String property) {
        if (!property.startsWith(PREFIX)) {
            return Optional.empty();
        }
        String tail = property.substring(PREFIX.length());
        int earliestIndex = Integer.MAX_VALUE;
        for (String suffix : FIELD_SUFFIXES) {
            int idx = tail.indexOf(suffix);
            if (idx >= 0 && idx < earliestIndex) {
                earliestIndex = idx;
            }
        }
        if (earliestIndex == Integer.MAX_VALUE || earliestIndex == 0) {
            return Optional.empty();
        }
        String name = tail.substring(0, earliestIndex);
        if (name.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(name);
    }
}
