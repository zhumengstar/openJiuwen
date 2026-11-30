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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Issue 277 单元测试：RawInstanceNamePreflight 原始实例名预检器.
 *
 * <p>验证在 Spring relaxed binding <b>之前</b>从属性源中提取并校验原始实例名的能力：</p>
 * <ul>
 *     <li>合法名 → 通过校验并返回原始名集合</li>
 *     <li>含空格/斜杠/前导连字符的非法名 → EDPA_INSTANCE_NAME_INVALID</li>
 *     <li>空名属性（Issue 276 边界）→ 不进入 rawNames，返回空集合</li>
 *     <li>非实例配置属性 → 被忽略</li>
 *     <li>多属性源 → 名称合并收集</li>
 *     <li>各字段后缀（scenario/workspace/max-iterations/backend/model）均能正确提取</li>
 * </ul>
 */
@DisplayName("Issue 277: RawInstanceNamePreflight 原始实例名预检")
class RawInstanceNamePreflightTest {
    /**
     * 构造含给定属性的 StandardEnvironment（系统属性不影响 deep-agent.instances 测试）.
     *
     * @param sourceName 属性源名称
     * @param props 属性键值对
     * @return 含给定属性的 StandardEnvironment
     */
    private static StandardEnvironment envOf(String sourceName, Map<String, Object> props) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource(sourceName, props));
        return env;
    }

    // ===== Issue 277：非法原始名在 relaxed binding 前被拦截 =====

    @Test
    @DisplayName("含空格实例名 → EDPA_INSTANCE_NAME_INVALID")
    void spaceInName_throwsInvalid() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.instances.code assistant.scenario", "scenarios/code");

        assertThatThrownBy(() -> RawInstanceNamePreflight.validate(envOf("test", props)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EDPA_INSTANCE_NAME_INVALID")
                .hasMessageContaining("code assistant");
    }

    @Test
    @DisplayName("含斜杠实例名 → EDPA_INSTANCE_NAME_INVALID")
    void slashInName_throwsInvalid() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.instances.bad/id.scenario", "scenarios/bad");

        assertThatThrownBy(() -> RawInstanceNamePreflight.validate(envOf("test", props)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EDPA_INSTANCE_NAME_INVALID")
                .hasMessageContaining("bad/id");
    }

    @Test
    @DisplayName("前导连字符实例名 → EDPA_INSTANCE_NAME_INVALID")
    void leadingHyphenInName_throwsInvalid() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.instances.-bad.scenario", "scenarios/bad");

        assertThatThrownBy(() -> RawInstanceNamePreflight.validate(envOf("test", props)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EDPA_INSTANCE_NAME_INVALID")
                .hasMessageContaining("-bad");
    }

    @Test
    @DisplayName("含点号实例名 → EDPA_INSTANCE_NAME_INVALID")
    void dotInName_throwsInvalid() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.instances.code.assistant.scenario", "scenarios/code");

        assertThatThrownBy(() -> RawInstanceNamePreflight.validate(envOf("test", props)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EDPA_INSTANCE_NAME_INVALID");
    }

    // ===== 合法名通过校验 =====

    @Test
    @DisplayName("单个合法实例名 → 通过校验并返回原始名集合")
    void singleLegalName_passesAndReturnsName() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.instances.alpha.scenario", "scenarios/alpha");

        Set<String> rawNames = RawInstanceNamePreflight.validate(envOf("test", props));

        assertThat(rawNames).containsExactly("alpha");
    }

    @Test
    @DisplayName("多个合法实例名 → 通过校验并保持声明顺序")
    void multipleLegalNames_passesAndKeepsOrder() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.instances.alpha.scenario", "scenarios/alpha");
        props.put("deep-agent.instances.beta.scenario", "scenarios/beta");
        props.put("deep-agent.instances.gamma.scenario", "scenarios/gamma");

        Set<String> rawNames = RawInstanceNamePreflight.validate(envOf("test", props));

        assertThat(rawNames).containsExactly("alpha", "beta", "gamma");
    }

    // ===== Issue 276 边界：空名属性不进入 rawNames =====

    @Test
    @DisplayName("空名属性（deep-agent.instances.scenario）→ 不进入 rawNames，返回空集合")
    void emptyNameProperty_notIncludedInRawNames() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.instances.scenario", "scenarios/code");

        Set<String> rawNames = RawInstanceNamePreflight.validate(envOf("test", props));

        // 空名场景由 hasMissingInstanceName 拦截，RawInstanceNamePreflight 应返回空集合
        assertThat(rawNames).isEmpty();
    }

    @Test
    @DisplayName("空名属性 + 合法名属性混合 → 空名被忽略，仅返回合法名")
    void emptyNameMixedWithLegal_onlyLegalReturned() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.instances.scenario", "scenarios/code");
        props.put("deep-agent.instances.alpha.scenario", "scenarios/alpha");

        Set<String> rawNames = RawInstanceNamePreflight.validate(envOf("test", props));

        assertThat(rawNames).containsExactly("alpha");
    }

    // ===== 非实例配置属性被忽略 =====

    @Test
    @DisplayName("非 deep-agent.instances 前缀属性 → 被忽略，返回空集合")
    void nonInstanceProperties_ignored() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.enabled", "true");
        props.put("spring.application.name", "edp-agent");
        props.put("other.config", "value");

        Set<String> rawNames = RawInstanceNamePreflight.validate(envOf("test", props));

        assertThat(rawNames).isEmpty();
    }

    @Test
    @DisplayName("deep-agent 前缀但非 instances 子属性 → 被忽略")
    void deepAgentButNotInstances_ignored() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.enabled", "true");
        props.put("deep-agent.mode", "multi");
        props.put("deep-agent.instances.alpha.scenario", "scenarios/alpha");

        Set<String> rawNames = RawInstanceNamePreflight.validate(envOf("test", props));

        assertThat(rawNames).containsExactly("alpha");
    }

    // ===== 各字段后缀均能正确提取 =====

    @Test
    @DisplayName("workspace 字段后缀 → 正确提取实例名")
    void workspaceSuffix_extractsName() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.instances.alpha.workspace", "/workspace/alpha");

        Set<String> rawNames = RawInstanceNamePreflight.validate(envOf("test", props));

        assertThat(rawNames).containsExactly("alpha");
    }

    @Test
    @DisplayName("max-iterations 字段后缀 → 正确提取实例名")
    void maxIterationsSuffix_extractsName() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.instances.alpha.max-iterations", "10");

        Set<String> rawNames = RawInstanceNamePreflight.validate(envOf("test", props));

        assertThat(rawNames).containsExactly("alpha");
    }

    @Test
    @DisplayName("backend.api-base 子字段后缀 → 正确提取实例名")
    void backendApiBaseSuffix_extractsName() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.instances.alpha.backend.api-base", "http://localhost:8080");

        Set<String> rawNames = RawInstanceNamePreflight.validate(envOf("test", props));

        assertThat(rawNames).containsExactly("alpha");
    }

    @Test
    @DisplayName("model.model 子字段后缀 → 正确提取实例名")
    void modelSuffix_extractsName() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.instances.alpha.model.model", "gpt-4");

        Set<String> rawNames = RawInstanceNamePreflight.validate(envOf("test", props));

        assertThat(rawNames).containsExactly("alpha");
    }

    // ===== 同一实例多个字段 → 名称只出现一次 =====

    @Test
    @DisplayName("同一实例多个字段 → rawNames 中名称去重")
    void sameInstanceMultipleFields_nameDeduplicated() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("deep-agent.instances.alpha.scenario", "scenarios/alpha");
        props.put("deep-agent.instances.alpha.workspace", "/workspace/alpha");
        props.put("deep-agent.instances.alpha.max-iterations", "10");
        props.put("deep-agent.instances.alpha.backend.api-base", "http://localhost:8080");

        Set<String> rawNames = RawInstanceNamePreflight.validate(envOf("test", props));

        assertThat(rawNames).containsExactly("alpha");
    }

    // ===== 多属性源合并 =====

    @Test
    @DisplayName("两个属性源各含不同实例 → 名称合并收集")
    void multipleSources_namesMerged() {
        Map<String, Object> props1 = new LinkedHashMap<>();
        props1.put("deep-agent.instances.alpha.scenario", "scenarios/alpha");

        Map<String, Object> props2 = new LinkedHashMap<>();
        props2.put("deep-agent.instances.beta.scenario", "scenarios/beta");

        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("source-1", props1));
        env.getPropertySources().addAfter("source-1", new MapPropertySource("source-2", props2));

        Set<String> rawNames = RawInstanceNamePreflight.validate(env);

        assertThat(rawNames).containsExactlyInAnyOrder("alpha", "beta");
    }

    // ===== 无任何实例配置 =====

    @Test
    @DisplayName("无任何实例配置属性 → 返回空集合，不抛异常")
    void noInstanceProperties_returnsEmptySet() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("spring.application.name", "edp-agent");

        Set<String> rawNames = RawInstanceNamePreflight.validate(envOf("test", props));

        assertThat(rawNames).isEmpty();
    }
}
