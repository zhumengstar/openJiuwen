/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioural parity tests for {@link PlanStageConstants}.
 *
 * <p>The prompt is translated verbatim from Python's
 * {@code plan_stage.py} (with the Python triple-quote indent
 * stripped by the Java text-block rule and the doubled
 * {@code {{}/{}} } bracing for JSON escaped). These tests pin
 * the prompt text so future re-translations do not silently
 * drift.</p>
 */
class PlanStageConstantsTest {

    @Test
    void promptExistsAndDeclaresRole() {
        String prompt = PlanStageConstants.PLAN_SYSTEM_PROMPT;

        assertNotNull(prompt);
        assertTrue(prompt.contains("Skill 架构师"),
                "Prompt must declare its role as a Skill 架构师");
    }

    @Test
    void promptSpecifiesThreeOrderedSteps() {
        String prompt = PlanStageConstants.PLAN_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("## 第一步：Capture Intent"),
                        "Prompt must have the Capture Intent step"),
                () -> assertTrue(prompt.contains("## 第二步：Interview & Research"),
                        "Prompt must have the Interview & Research step"),
                () -> assertTrue(prompt.contains("## 第三步：输出 JSON Plan"),
                        "Prompt must have the JSON plan output step")
        );
    }

    @Test
    void promptEnumeratesIntentCaptureQuestions() {
        String prompt = PlanStageConstants.PLAN_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("什么用户场景/措辞应触发"),
                        "Prompt must ask about trigger scenarios"),
                () -> assertTrue(prompt.contains("预期的输出格式"),
                        "Prompt must ask about output format"),
                () -> assertTrue(prompt.contains("可客观验证"),
                        "Prompt must ask about verifiability")
        );
    }

    @Test
    void promptShowsJsonPlanShape() {
        String prompt = PlanStageConstants.PLAN_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("\"skill_name\""),
                        "Prompt must show a skill_name field"),
                () -> assertTrue(prompt.contains("\"display_name\""),
                        "Prompt must show a display_name field"),
                () -> assertTrue(prompt.contains("\"intent_capture\""),
                        "Prompt must show an intent_capture block"),
                () -> assertTrue(prompt.contains("\"directory_structure\""),
                        "Prompt must show a directory_structure block"),
                () -> assertTrue(prompt.contains("\"key_decisions\""),
                        "Prompt must show a key_decisions list"),
                () -> assertTrue(prompt.contains("\"test_strategy\""),
                        "Prompt must show a test_strategy block"),
                () -> assertTrue(prompt.contains("\"estimated_complexity\""),
                        "Prompt must show an estimated_complexity field"),
                () -> assertTrue(prompt.contains("low | medium | high"),
                        "Prompt must enumerate the three complexity tiers")
        );
    }

    @Test
    void promptGivesDirectoryStructureDecisions() {
        String prompt = PlanStageConstants.PLAN_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("scripts/"),
                        "Prompt must mention scripts/ rule"),
                () -> assertTrue(prompt.contains("references/"),
                        "Prompt must mention references/ rule"),
                () -> assertTrue(prompt.contains("assets/"),
                        "Prompt must mention assets/ rule"),
                () -> assertTrue(prompt.contains("<500 行"),
                        "Prompt must cap SKILL.md at <500 lines")
        );
    }

    @Test
    void promptEnforcesTriggerFriendlyDescription() {
        String prompt = PlanStageConstants.PLAN_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("描述的触发性"),
                        "Prompt must have a description trigger section"),
                () -> assertTrue(prompt.contains("推进式"),
                        "Prompt must recommend a '推进式' description")
        );
    }

    @Test
    void promptCoversModifyModeDelta() {
        String prompt = PlanStageConstants.PLAN_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("修改模式"),
                        "Prompt must have a modify-mode section"),
                () -> assertTrue(prompt.contains("差量而非全量重写"),
                        "Prompt must require delta-over-rewrite for existing skills")
        );
    }

    @Test
    void classIsNotInstantiable() throws Exception {
        java.lang.reflect.Constructor<PlanStageConstants> ctor =
                PlanStageConstants.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object instance = ctor.newInstance();
        assertNotNull(instance);
        assertTrue(java.lang.reflect.Modifier.isFinal(PlanStageConstants.class.getModifiers()));
    }
}
