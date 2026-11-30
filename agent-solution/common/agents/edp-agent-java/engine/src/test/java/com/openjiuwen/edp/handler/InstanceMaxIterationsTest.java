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

package com.openjiuwen.edp.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.openjiuwen.edp.config.ActRuleConfig;
import com.openjiuwen.edp.config.DeepAgentProperties;
import com.openjiuwen.edp.config.EdpConfig;
import com.openjiuwen.edp.config.EdpaFakeRedisClient;
import com.openjiuwen.edp.config.EdpaRedisAccess;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Optional;

/**
 * T-14: maxIterations 四级优先级测试.
 *
 * <p>验证设计文档 §5.2 的 maxIterations 解析逻辑（{@code buildDeepAgentConfig} 内）：
 * <pre>
 *   优先级 1：实例声明 maxIterations（经 InstanceConfigMerger 合并后传入 maxIterationsOverride）
 *   优先级 2：全局 deep-agent.max-iterations（同上，合并后传入 maxIterationsOverride）
 *   优先级 3：actrule.maxSteps（maxIterationsOverride 为 null 或 ≤ 0 时生效）
 *   优先级 4：默认值 15
 * </pre>
 *
 * <p>级别 1-2（实例声明 > 全局）的合并逻辑由 {@code InstanceConfigMerger} 处理，
 * 在 T-02 InstanceConfigMergerTest 中已覆盖。本测试聚焦 {@code buildDeepAgentConfig}
 * 内的级别 3-4 解析逻辑及整体优先级链。</p>
 *
 * <p>使用反射调用 private static {@code buildDeepAgentConfig}，
 * 构造最小输入集（backend/model/edpConfig/skillsDir 均为 null），
 * 仅验证返回 {@link DeepAgentConfig#getMaxIterations()} 的解析值。</p>
 */
@DisplayName("T-14: maxIterations 四级优先级解析")
class InstanceMaxIterationsTest {
    // buildDeepAgentConfig 构造 kvStore 配置时经统一 Redis 取实例（FEAT-053），须装配内存替身
    @BeforeEach
    void installFakeRedisClient() {
        EdpaRedisAccess.install(new EdpaFakeRedisClient());
    }

    @AfterEach
    void uninstallFakeRedisClient() {
        EdpaRedisAccess.uninstall();
    }

    // ===== 级别 1-2：maxIterationsOverride 优先 =====
    @Test
    @DisplayName("override=20 且 actrule.maxSteps=10 → override 胜出 → 20")
    void overrideWins_overActruleMaxSteps()
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        DeepAgentConfig config = invokeBuildDeepAgentConfig(20, actruleWithMaxSteps(10)).orElse(null);
        assertEquals(20, config.getMaxIterations());
    }

    @Test
    @DisplayName("override=25 且 actrule=null → override 胜出 → 25")
    void overrideWins_overNullActrule()
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        DeepAgentConfig config = invokeBuildDeepAgentConfig(25, null).orElse(null);
        assertEquals(25, config.getMaxIterations());
    }

    // ===== 级别 3：actrule.maxSteps 生效（override 为 null 或 ≤ 0） =====

    @Test
    @DisplayName("override=null 且 actrule.maxSteps=30 → actrule 胜出 → 30")
    void actruleMaxSteps_whenOverrideNull()
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        DeepAgentConfig config = invokeBuildDeepAgentConfig(null, actruleWithMaxSteps(30)).orElse(null);
        assertEquals(30, config.getMaxIterations());
    }

    @Test
    @DisplayName("override=0 且 actrule.maxSteps=30 → actrule 胜出 → 30")
    void actruleMaxSteps_whenOverrideZero()
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        DeepAgentConfig config = invokeBuildDeepAgentConfig(0, actruleWithMaxSteps(30)).orElse(null);
        assertEquals(30, config.getMaxIterations());
    }

    // ===== 级别 4：默认值 15 =====

    @Test
    @DisplayName("override=null 且 actrule=null → 默认 15")
    void default15_whenOverrideNull_actruleNull()
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        DeepAgentConfig config = invokeBuildDeepAgentConfig(null, null).orElse(null);
        assertEquals(15, config.getMaxIterations());
    }

    @Test
    @DisplayName("override=null 且 actrule.maxSteps=null → 默认 15")
    void default15_whenOverrideNull_actruleMaxStepsNull()
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        DeepAgentConfig config = invokeBuildDeepAgentConfig(null, actruleWithMaxSteps(null)).orElse(null);
        assertEquals(15, config.getMaxIterations());
    }

    @Test
    @DisplayName("override=null 且 actrule.maxSteps=0 → 默认 15")
    void default15_whenOverrideNull_actruleMaxStepsZero()
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        DeepAgentConfig config = invokeBuildDeepAgentConfig(null, actruleWithMaxSteps(0)).orElse(null);
        assertEquals(15, config.getMaxIterations());
    }

    @Test
    @DisplayName("override=0 且 actrule=null → 默认 15")
    void default15_whenOverrideZero_actruleNull()
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        DeepAgentConfig config = invokeBuildDeepAgentConfig(0, null).orElse(null);
        assertEquals(15, config.getMaxIterations());
    }

    // ===== 完整优先级链 =====

    @Test
    @DisplayName("优先级链：override(20) > actrule.maxSteps(10) > default(15) → 20")
    void priorityChain_overrideWins()
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        DeepAgentConfig config = invokeBuildDeepAgentConfig(20, actruleWithMaxSteps(10)).orElse(null);
        assertEquals(20, config.getMaxIterations());
    }

    @Test
    @DisplayName("优先级链：override(null) > actrule.maxSteps(10) > default(15) → 10")
    void priorityChain_actruleWins()
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        DeepAgentConfig config = invokeBuildDeepAgentConfig(null, actruleWithMaxSteps(10)).orElse(null);
        assertEquals(10, config.getMaxIterations());
    }

    @Test
    @DisplayName("优先级链：override(null) > actrule.maxSteps(null) > default(15) → 15")
    void priorityChain_defaultWins()
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        DeepAgentConfig config = invokeBuildDeepAgentConfig(null, actruleWithMaxSteps(null)).orElse(null);
        assertEquals(15, config.getMaxIterations());
    }

    /**
     * 通过反射调用 buildDeepAgentConfig 并返回 DeepAgentConfig.
     *
     * @param maxIterationsOverride 实例/全局合并后的覆盖值（null 表示未声明）
     * @param actrule               ActRuleConfig（null 表示无 actrule）
     * @return 构建的 DeepAgentConfig
     * @throws NoSuchMethodException 反射调用的方法不存在
     * @throws IllegalAccessException 反射访问不可见
     * @throws InvocationTargetException 反射调用目标方法抛出异常
     */
    private static Optional<DeepAgentConfig> invokeBuildDeepAgentConfig(Integer maxIterationsOverride,
            ActRuleConfig actrule)
            throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        Class<?> buildParamsClass;
        try {
            buildParamsClass = Class.forName(
                    "com.openjiuwen.edp.handler.EdpaExtHandler$DeepAgentConfigBuildParams");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("Failed to load class: "
                    + "com.openjiuwen.edp.handler.EdpaExtHandler$DeepAgentConfigBuildParams", e);
        }
        java.lang.reflect.Constructor<?> buildParamsCtor = buildParamsClass.getDeclaredConstructor(
                String.class, Path.class, String.class, Integer.class);
        buildParamsCtor.setAccessible(true);
        Object buildParams;
        try {
            buildParams = buildParamsCtor.newInstance(
                    null,                        // systemPrompt
                    null,                        // skillsDir
                    null,                        // workspacePath
                    maxIterationsOverride);      // maxIterationsOverride
        } catch (InstantiationException e) {
            throw new IllegalStateException("Failed to instantiate DeepAgentConfigBuildParams", e);
        }
        Method method = EdpaExtHandler.class.getDeclaredMethod(
                "buildDeepAgentConfig",
                DeepAgentProperties.class, EdpConfig.class, ActRuleConfig.class,
                buildParamsClass);
        method.setAccessible(true);
        Object result = method.invoke(null,
                new DeepAgentProperties(),  // deepAgentProperties（backend/model 为 null）
                null,                        // edpConfig
                actrule,                     // actrule
                buildParams);                // buildParams
        if (result instanceof DeepAgentConfig) {
            return Optional.of((DeepAgentConfig) result);
        }
        return Optional.empty();
    }

    private static ActRuleConfig actruleWithMaxSteps(Integer maxSteps) {
        ActRuleConfig actrule = new ActRuleConfig();
        actrule.setMaxSteps(maxSteps);
        return actrule;
    }
}
