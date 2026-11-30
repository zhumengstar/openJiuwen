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

import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 原始实例名预检器（Issue 277）.
 *
 * <p>在 Spring relaxed binding <b>之前</b>，从原始 {@link EnumerablePropertySource} 枚举属性名，
 * 提取 {@code deep-agent.instances.<name>.<field>} 中的 {@code <name>} 段，
 * 直接调用 {@link EdpaInstanceNameValidator#validate} 校验原始名称。</p>
 *
 * <p>解决 Spring relaxed binding 在名称校验之前改变 Map key 的问题
 * （如 {@code code assistant} → {@code codeassistant}、{@code bad/id} → {@code badid}），
 * 确保非法实例名在配置绑定阶段之前被 fail-fast 拦截。</p>
 *
 * @since 2026-01-01
 */
final class RawInstanceNamePreflight {
    /** 配置前缀 */
    private static final String PREFIX = "deep-agent.instances.";

    /** 已知的实例级字段后缀，用于从属性名中提取实例名段 */
    private static final List<String> FIELD_SUFFIXES = List.of(
            ".scenario", ".workspace", ".max-iterations",
            ".backend.", ".model.");

    private RawInstanceNamePreflight() {
    }

    /**
     * 校验原始实例名并返回原始名集合.
     *
     * <p>遍历所有 {@link EnumerablePropertySource}，提取属性名中的实例名段，
     * 调用 {@link EdpaInstanceNameValidator#validate} 校验原始名称合法性。</p>
     *
     * @param environment Spring ConfigurableEnvironment
     * @return 原始实例名集合（保持声明顺序）
     * @throws IllegalStateException 任一原始实例名非法
     */
    static Set<String> validate(ConfigurableEnvironment environment) {
        Set<String> rawNames = new LinkedHashSet<>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> enumerable)) {
                continue;
            }
            for (String property : enumerable.getPropertyNames()) {
                extractName(property).ifPresent(rawNames::add);
            }
        }
        // 校验原始名称（包括空名检测——extractName 对空名段返回 Optional.empty()，
        // 但空名场景由 hasMissingInstanceName 在调用前已拦截，此处校验非空名集合）
        EdpaInstanceNameValidator.validate(rawNames);
        return rawNames;
    }

    /**
     * 从属性名中提取实例名段.
     *
     * <p>属性名格式为 {@code deep-agent.instances.<name>.<field>}，
     * 通过查找最早出现的字段后缀来截取 {@code <name>} 段。
     * 当属性名为 {@code deep-agent.instances.scenario}（空名场景）时，
     * {@code earliestIndex} 为 0，返回 {@link Optional#empty()}。</p>
     *
     * @param property 属性名
     * @return 实例名（{@link Optional#empty()} 如果不属于实例配置或名为空）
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
