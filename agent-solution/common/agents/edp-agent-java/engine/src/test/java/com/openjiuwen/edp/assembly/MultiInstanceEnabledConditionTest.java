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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ConfigurationCondition;

/**
 * T-05: MultiInstanceEnabledCondition 条件装配判定测试.
 *
 * <p>验证设计文档 §4.1.7 的条件判定逻辑：
 * <ul>
 *     <li>无 instances 配置 → matches() 返回 false → bean 不注册</li>
 *     <li>instances 非空 → matches() 返回 true → bean 注册</li>
 *     <li>instances 配置类型错误（如 max-iterations 非整数）→ BindException →
 *     IllegalStateException 含 EDPA_INSTANCE_CONFIG_INVALID</li>
 *     <li>ConfigurationPhase = REGISTER_BEAN</li>
 * </ul>
 *
 * <p>使用 {@link ApplicationContextRunner} 驱动条件评估，
 * 通过 {@code @Conditional} 标注的 bean 是否注册来间接验证 matches() 返回值。</p>
 */
@DisplayName("T-05: MultiInstanceEnabledCondition 条件装配判定")
class MultiInstanceEnabledConditionTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(ConditionalBeanConfig.class);

    /** 测试用配置类：bean 仅在多实例条件满足时注册 */
    @Configuration(proxyBeanMethods = false)
    static class ConditionalBeanConfig {
        @Bean
        @Conditional(MultiInstanceEnabledCondition.class)
        String multiInstanceMarker() {
            return "multi-instance-active";
        }
    }

    // ===== 条件不匹配 =====

    @Test
    @DisplayName("无 instances 配置 → 条件不匹配 → bean 未注册")
    void noInstances_conditionDoesNotMatch() {
        contextRunner.run(context -> {
            assertThat(context).doesNotHaveBean("multiInstanceMarker");
        });
    }

    // ===== 条件匹配 =====

    @Test
    @DisplayName("单个 instance 配置 → 条件匹配 → bean 注册")
    void singleInstance_conditionMatches() {
        contextRunner
                .withPropertyValues(
                        "deep-agent.instances.alpha.scenario=scenarios/code")
                .run(context -> {
                    assertThat(context).hasBean("multiInstanceMarker");
                });
    }

    @Test
    @DisplayName("多个 instance 配置 → 条件匹配 → bean 注册")
    void multipleInstances_conditionMatches() {
        contextRunner
                .withPropertyValues(
                        "deep-agent.instances.alpha.scenario=scenarios/alpha",
                        "deep-agent.instances.beta.scenario=scenarios/beta")
                .run(context -> {
                    assertThat(context).hasBean("multiInstanceMarker");
                });
    }

    // ===== 绑定错误 fail-fast =====

    @Test
    @DisplayName("max-iterations 非整数 → 绑定失败 → 含 EDPA_INSTANCE_CONFIG_INVALID")
    void invalidMaxIterations_throwsConfigInvalid() {
        contextRunner
                .withPropertyValues(
                        "deep-agent.instances.alpha.max-iterations=not-a-number")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("EDPA_INSTANCE_CONFIG_INVALID");
                });
    }

    @Test
    @DisplayName("getConfigurationPhase 返回 REGISTER_BEAN")
    void configurationPhaseIsRegisterBean() {
        MultiInstanceEnabledCondition condition = new MultiInstanceEnabledCondition();
        assertThat(condition.getConfigurationPhase())
                .isEqualTo(ConfigurationCondition.ConfigurationPhase.REGISTER_BEAN);
    }

    // ===== Issue 276：空实例名 → EDPA_INSTANCE_NAME_EMPTY =====

    @Test
    @DisplayName("Issue 276：空实例名 scenario 字段 → EDPA_INSTANCE_NAME_EMPTY")
    void emptyName_scenario_throwsEmpty() {
        contextRunner
                .withPropertyValues(
                        "deep-agent.instances.scenario=scenarios/code")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("EDPA_INSTANCE_NAME_EMPTY");
                });
    }

    @Test
    @DisplayName("Issue 276：空实例名 workspace 字段 → EDPA_INSTANCE_NAME_EMPTY")
    void emptyName_workspace_throwsEmpty() {
        contextRunner
                .withPropertyValues(
                        "deep-agent.instances.workspace=/workspace")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("EDPA_INSTANCE_NAME_EMPTY");
                });
    }

    @Test
    @DisplayName("Issue 276：空实例名 max-iterations 字段 → EDPA_INSTANCE_NAME_EMPTY")
    void emptyName_maxIterations_throwsEmpty() {
        contextRunner
                .withPropertyValues(
                        "deep-agent.instances.max-iterations=10")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("EDPA_INSTANCE_NAME_EMPTY");
                });
    }

    // ===== Issue 277：非法实例名绕过 relaxed binding → EDPA_INSTANCE_NAME_INVALID =====

    @Test
    @DisplayName("Issue 277：含空格实例名 → relaxed binding 前被拦截 → EDPA_INSTANCE_NAME_INVALID")
    void spaceInName_throwsInvalid() {
        contextRunner
                .withPropertyValues(
                        "deep-agent.instances.code assistant.scenario=scenarios/code")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("EDPA_INSTANCE_NAME_INVALID");
                });
    }

    @Test
    @DisplayName("Issue 277：含斜杠实例名 → relaxed binding 前被拦截 → EDPA_INSTANCE_NAME_INVALID")
    void slashInName_throwsInvalid() {
        contextRunner
                .withPropertyValues(
                        "deep-agent.instances.bad/id.scenario=scenarios/bad")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("EDPA_INSTANCE_NAME_INVALID");
                });
    }

    @Test
    @DisplayName("Issue 277：前导连字符实例名 → relaxed binding 前被拦截 → EDPA_INSTANCE_NAME_INVALID")
    void leadingHyphenInName_throwsInvalid() {
        contextRunner
                .withPropertyValues(
                        "deep-agent.instances.-bad.scenario=scenarios/bad")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("EDPA_INSTANCE_NAME_INVALID");
                });
    }
}
