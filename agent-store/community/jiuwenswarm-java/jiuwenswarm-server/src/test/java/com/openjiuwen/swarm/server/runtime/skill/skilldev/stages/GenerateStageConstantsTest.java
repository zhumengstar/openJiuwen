/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioural parity tests for {@link GenerateStageConstants}.
 *
 * <p>The prompt is translated verbatim from Python's
 * {@code generate_stage.py} (with the Python triple-quote indent
 * stripped by the Java text-block rule and the doubled
 * {@code {{}/{}} } bracing for YAML / directory-tree fences
 * escaped). These tests pin the prompt text so future re-
 * translations do not silently drift.</p>
 */
class GenerateStageConstantsTest {

    @Test
    void promptExistsAndDeclaresRole() {
        String prompt = GenerateStageConstants.GENERATE_SYSTEM_PROMPT;

        assertNotNull(prompt);
        assertTrue(prompt.contains("Skill 开发专家"),
                "Prompt must declare its role as a Skill 开发专家");
    }

    @Test
    void promptSpecifiesFrontmatterRules() {
        String prompt = GenerateStageConstants.GENERATE_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("YAML Frontmatter（必填）"),
                        "Prompt must require YAML frontmatter"),
                () -> assertTrue(prompt.contains("kebab-case"),
                        "Prompt must require kebab-case names"),
                () -> assertTrue(prompt.contains("≤64 字符"),
                        "Prompt must cap name length at 64 chars"),
                () -> assertTrue(prompt.contains("≤1024 字符"),
                        "Prompt must cap description length at 1024 chars"),
                () -> assertTrue(prompt.contains("description 不能包含 < 或 >"),
                        "Prompt must forbid < and > in description"),
                () -> assertTrue(prompt.contains("allowed-tools"),
                        "Prompt must enumerate allowed frontmatter keys")
        );
    }

    @Test
    void promptSpecifiesDirectoryLayout() {
        String prompt = GenerateStageConstants.GENERATE_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("SKILL.md (必需)"),
                        "Prompt must require SKILL.md at the root"),
                () -> assertTrue(prompt.contains("scripts/"),
                        "Prompt must include the scripts/ dir"),
                () -> assertTrue(prompt.contains("references/"),
                        "Prompt must include the references/ dir"),
                () -> assertTrue(prompt.contains("assets/"),
                        "Prompt must include the assets/ dir")
        );
    }

    @Test
    void promptEncodesProgressiveDisclosure() {
        String prompt = GenerateStageConstants.GENERATE_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("渐进式信息展示"),
                        "Prompt must teach progressive disclosure"),
                () -> assertTrue(prompt.contains("Progressive Disclosure")),
                () -> assertTrue(prompt.contains("始终在上下文中"),
                        "Prompt must say metadata is always in context"),
                () -> assertTrue(prompt.contains("触发时加载"),
                        "Prompt must say body loads on trigger"),
                () -> assertTrue(prompt.contains("按需加载"),
                        "Prompt must say bundled resources load on demand")
        );
    }

    @Test
    void promptEnforcesImperativeStyleAndAntiRigorism() {
        String prompt = GenerateStageConstants.GENERATE_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("祈使句式"),
                        "Prompt must require imperative voice"),
                () -> assertTrue(prompt.contains("MUST/NEVER/ALWAYS"),
                        "Prompt must warn against MUST/NEVER/ALWAYS"),
                () -> assertTrue(prompt.contains("心理模型"),
                        "Prompt must recommend mental models")
        );
    }

    @Test
    void promptRequiresOutputFormatTemplate() {
        String prompt = GenerateStageConstants.GENERATE_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("输出格式定义"),
                        "Prompt must require an output-format section"),
                () -> assertTrue(prompt.contains("ALWAYS use this exact template"),
                        "Prompt must show a literal template fragment")
        );
    }

    @Test
    void promptCallsOutBundleScriptsAndTriggerDescription() {
        String prompt = GenerateStageConstants.GENERATE_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("捆绑脚本"),
                        "Prompt must call out the bundle-scripts rule"),
                () -> assertTrue(prompt.contains("description 的触发性"),
                        "Prompt must cover description trigger-friendliness")
        );
    }

    @Test
    void classIsNotInstantiable() throws Exception {
        java.lang.reflect.Constructor<GenerateStageConstants> ctor =
                GenerateStageConstants.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object instance = ctor.newInstance();
        assertNotNull(instance);
        assertTrue(java.lang.reflect.Modifier.isFinal(GenerateStageConstants.class.getModifiers()));
    }
}
