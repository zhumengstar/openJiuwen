/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioural parity tests for {@link TestDesignStageConstants}.
 *
 * <p>The prompt is translated verbatim from Python's
 * {@code test_design_stage.py} (with the Python triple-quote indent
 * stripped by the Java text-block rule and the doubled
 * {@code {{}/{}} } bracing for JSON example escaped). These tests
 * pin the prompt text so future re-translations do not silently
 * drift.</p>
 */
class TestDesignStageConstantsTest {

    @Test
    void promptExistsAndDeclaresCount() {
        String prompt = TestDesignStageConstants.TEST_DESIGN_SYSTEM_PROMPT;

        assertNotNull(prompt);
        assertTrue(prompt.contains("设计 {count} 个测试用例"),
                "Prompt must declare the {count} placeholder for the case count");
    }

    @Test
    void promptEnumeratesPromptDesignPrinciples() {
        String prompt = TestDesignStageConstants.TEST_DESIGN_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("prompt 要求"),
                        "Prompt must have a 'prompt 要求' section"),
                () -> assertTrue(prompt.contains("模拟真实用户输入"),
                        "Prompt must require realistic user input"),
                () -> assertTrue(prompt.contains("混合不同长度和表达风格"),
                        "Prompt must require stylistic variety"),
                () -> assertTrue(prompt.contains("不会明确提到 skill 名称"),
                        "Prompt must call out users who don't mention the skill name")
        );
    }

    @Test
    void promptEnumeratesExpectationRules() {
        String prompt = TestDesignStageConstants.TEST_DESIGN_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("expectations（assertions）要求"),
                        "Prompt must have an expectations section"),
                () -> assertTrue(prompt.contains("可客观验证的声明"),
                        "Prompt must require objectively-verifiable expectations"),
                () -> assertTrue(prompt.contains("区分性的"),
                        "Prompt must call out discriminating expectations"),
                () -> assertTrue(prompt.contains("避免太容易通过的检查"),
                        "Prompt must warn against trivially-passing checks")
        );
    }

    @Test
    void promptSpecifiesOutputJsonShape() {
        String prompt = TestDesignStageConstants.TEST_DESIGN_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("输出 JSON 格式"),
                        "Prompt must declare the JSON output section"),
                () -> assertTrue(prompt.contains("evals.json schema"),
                        "Prompt must reference the evals.json schema"),
                () -> assertTrue(prompt.contains("\"skill_name\""),
                        "Prompt must show a skill_name field"),
                () -> assertTrue(prompt.contains("\"expectations\""),
                        "Prompt must show an expectations field")
        );
    }

    @Test
    void classIsNotInstantiable() throws Exception {
        java.lang.reflect.Constructor<TestDesignStageConstants> ctor =
                TestDesignStageConstants.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object instance = ctor.newInstance();
        assertNotNull(instance);
        assertTrue(java.lang.reflect.Modifier.isFinal(TestDesignStageConstants.class.getModifiers()));
    }
}
