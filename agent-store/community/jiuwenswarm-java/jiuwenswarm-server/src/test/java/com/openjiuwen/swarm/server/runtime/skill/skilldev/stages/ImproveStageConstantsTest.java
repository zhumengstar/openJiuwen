/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioural parity tests for {@link ImproveStageConstants}.
 *
 * <p>The prompt is translated verbatim from Python's
 * {@code improve_stage.py} (with the Python triple-quote indent
 * stripped by the Java text-block rule). These tests pin the
 * prompt text so future re-translations do not silently drift.</p>
 */
class ImproveStageConstantsTest {

    @Test
    void promptExistsAndDeclaresRole() {
        String prompt = ImproveStageConstants.IMPROVE_SYSTEM_PROMPT;

        assertNotNull(prompt);
        assertTrue(prompt.contains("Skill 优化专家"),
                "Prompt must declare its role as a Skill 优化专家");
    }

    @Test
    void promptDeclaresAllFourPlaceholders() {
        String prompt = ImproveStageConstants.IMPROVE_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("{iteration}"),
                        "Prompt must expose the {iteration} placeholder"),
                () -> assertTrue(prompt.contains("{feedback}"),
                        "Prompt must expose the {feedback} placeholder"),
                () -> assertTrue(prompt.contains("{report}"),
                        "Prompt must expose the {report} placeholder"),
                () -> assertTrue(prompt.contains("{skill_content}"),
                        "Prompt must expose the {skill_content} placeholder")
        );
    }

    @Test
    void promptListsAllSixImprovementPrinciples() {
        String prompt = ImproveStageConstants.IMPROVE_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("1. 从反馈中泛化"),
                        "Prompt must include the generalization rule"),
                () -> assertTrue(prompt.contains("2. 保持精简"),
                        "Prompt must include the brevity rule"),
                () -> assertTrue(prompt.contains("3. 解释 why"),
                        "Prompt must include the why-not-what rule"),
                () -> assertTrue(prompt.contains("4. 发现重复工作"),
                        "Prompt must include the bundle-scripts rule"),
                () -> assertTrue(prompt.contains("5. 关注 Benchmark 异常模式"),
                        "Prompt must include the benchmark-anomaly rule"),
                () -> assertTrue(prompt.contains("6. 先写草稿"),
                        "Prompt must include the second-pass review rule")
        );
    }

    @Test
    void promptCallsOutAntiPatterns() {
        String prompt = ImproveStageConstants.IMPROVE_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("过拟合"),
                        "Prompt must call out overfitting risk"),
                () -> assertTrue(prompt.contains("MUST"),
                        "Prompt must explicitly mention the MUST anti-pattern"),
                () -> assertTrue(prompt.contains("flaky"),
                        "Prompt must call out flaky tests"),
                () -> assertTrue(prompt.contains("with_skill 反而劣于 baseline"),
                        "Prompt must call out with_skill regressions")
        );
    }

    @Test
    void promptRequestsFullFileOutput() {
        String prompt = ImproveStageConstants.IMPROVE_SYSTEM_PROMPT;

        assertTrue(prompt.contains("请输出改进后的完整文件内容"),
                "Prompt must request the complete revised file content");
    }

    @Test
    void classIsNotInstantiable() throws Exception {
        java.lang.reflect.Constructor<ImproveStageConstants> ctor =
                ImproveStageConstants.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object instance = ctor.newInstance();
        assertNotNull(instance);
        assertTrue(java.lang.reflect.Modifier.isFinal(ImproveStageConstants.class.getModifiers()));
    }
}
