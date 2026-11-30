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

import com.openjiuwen.edp.config.InstanceConfig;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.ConfigurationCondition;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 多实例模式激活条件（设计文档 §4.1.7）.
 *
 * <p>判定 {@code deep-agent.instances} Map 非空 → 多实例装配生效。</p>
 *
 * <p>替代 {@code @ConditionalOnExpression}——YAML Map 在 Spring Environment 中被扁平化为逐键属性，
 * 父键 {@code deep-agent.instances} 不存在单值字符串，SpEL 占位符恒落默认值 → 表达式恒 false。
 * 本条件用 {@link Binder} 与 @ConfigurationProperties 同一机制读取 Environment，可靠判定 Map 非空。</p>
 *
 * <p><b>Issue 276/277</b>：在 {@link Binder#bind} 之前增加两道预检：
 * <ul>
 *     <li>Issue 276：{@link #hasMissingInstanceName} 检测空 key 扁平化为直接字段的形态，
 *         返回专用错误码 {@code EDPA_INSTANCE_NAME_EMPTY}</li>
 *     <li>277：{@link RawInstanceNamePreflight#validate} 在 relaxed binding 之前校验原始名合法性，
 *         并在绑定后比较原始名集合与绑定 keySet 一致性</li>
 * </ul>
 *
 * @since 2026-01-01
 */
public class MultiInstanceEnabledCondition implements ConfigurationCondition {
    /** Issue 276：空名场景下 Spring 扁平化后的属性前缀（无实例名段） */
    private static final List<String> EMPTY_NAME_SHAPES = List.of(
            "deep-agent.instances.scenario",
            "deep-agent.instances.workspace",
            "deep-agent.instances.max-iterations",
            "deep-agent.instances.backend",
            "deep-agent.instances.model");

    /**
     * Returns the configuration phase in which the condition should be evaluated.
     *
     * @return REGISTER_BEAN phase, evaluated after Environment is ready
     */
    @Override
    public ConfigurationPhase getConfigurationPhase() {
        return ConfigurationPhase.REGISTER_BEAN;
    }

    /**
     * Determines whether multi-instance mode should be activated.
     *
     * <p>Performs three checks in order:
     * <ol>
     *     <li>Issue 276: empty instance name pre-check via {@link #hasMissingInstanceName}</li>
     *     <li>Issue 277: raw instance name validation via
     *         {@link RawInstanceNamePreflight#validate}</li>
     *     <li>Bind {@code deep-agent.instances} and verify raw name consistency</li>
     * </ol>
     *
     * @param context the condition context
     * @param metadata the annotated type metadata
     * @return true if deep-agent.instances Map is non-empty
     * @throws IllegalStateException if empty name detected (EDPA_INSTANCE_NAME_EMPTY),
     *         raw name invalid (EDPA_INSTANCE_NAME_INVALID), or bind failed
     *         (EDPA_INSTANCE_CONFIG_INVALID)
     */
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Environment environment = context.getEnvironment();

        // Issue 276：空名预检——在 Binder.bind 之前检测空 key 扁平化形态
        if (hasMissingInstanceName(environment)) {
            throw new IllegalStateException(
                    "EDPA_INSTANCE_NAME_EMPTY: instance name must not be empty "
                            + "(check deep-agent.instances config)");
        }

        // Issue 277：原始名预检——在 relaxed binding 之前校验原始实例名合法性
        if (!(environment instanceof ConfigurableEnvironment configurableEnvironment)) {
            return false;
        }
        Set<String> rawNames = RawInstanceNamePreflight.validate(configurableEnvironment);

        try {
            Map<String, InstanceConfig> instances = Binder.get(environment)
                    .bind("deep-agent.instances",
                            Bindable.mapOf(String.class, InstanceConfig.class))
                    .orElse(Collections.emptyMap());

            // Issue 277：原始名与绑定名一致性校验
            if (!instances.isEmpty() && !rawNames.isEmpty()
                    && !rawNames.equals(instances.keySet())) {
                throw new IllegalStateException(
                        "EDPA_INSTANCE_NAME_INVALID: instance name normalized by relaxed binding, "
                                + "raw names mismatch bound keys: "
                                + "raw=" + rawNames + ", bound=" + instances.keySet());
            }
            return !instances.isEmpty();
        } catch (BindException e) {
            // 实例配置类型错误（如 max-iterations 非整数）→ fail-fast，不允许静默退化为单实例
            throw new IllegalStateException(
                "EDPA_INSTANCE_CONFIG_INVALID: deep-agent.instances bind failed: "
                + e.getMessage(), e);
        }
    }

    /**
     * Issue 276：检测空实例名形态.
     *
     * <p>当 YAML 中声明空字符串实例名（如 {@code instances."".scenario}）时，
     * Spring 扁平化为直接字段（如 {@code deep-agent.instances.scenario}），
     * 绕过名称校验。本方法通过检查这些扁平化属性是否存在来识别空名场景。</p>
     *
     * @param environment Spring Environment
     * @return true 如果检测到空名形态
     */
    private static boolean hasMissingInstanceName(Environment environment) {
        return EMPTY_NAME_SHAPES.stream().anyMatch(prefix ->
                environment.containsProperty(prefix)
                        || environment.containsProperty(prefix + ".api-base")
                        || environment.containsProperty(prefix + ".model"));
    }
}
