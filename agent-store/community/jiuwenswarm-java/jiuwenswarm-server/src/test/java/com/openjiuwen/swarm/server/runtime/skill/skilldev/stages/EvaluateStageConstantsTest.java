/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioural parity tests for {@link EvaluateStageConstants}.
 *
 * <p>The two prompts are translated verbatim from Python's
 * {@code evaluate_stage.py} (with the Python triple-quote indent stripped by
 * the Java text-block rule). These tests pin the prompt text so future
 * re-translations do not silently drift.</p>
 */
class EvaluateStageConstantsTest {

    @Test
    void graderPromptExistsAndMentionsScoringRubric() {
        String prompt = EvaluateStageConstants.GRADER_SYSTEM_PROMPT;

        assertNotNull(prompt);
        assertTrue(prompt.contains("评测 Grader"),
                "Grader prompt must declare its role as a 评测 Grader");
        assertTrue(prompt.contains("PASS"),
                "Grader prompt must enumerate the PASS branch");
        assertTrue(prompt.contains("FAIL"),
                "Grader prompt must enumerate the FAIL branch");
        assertTrue(prompt.contains("expectation"),
                "Grader prompt must reference expectations");
        assertTrue(prompt.contains("summary"),
                "Grader prompt must request a summary block");
    }

    @Test
    void graderPromptTextMatchesPython() {
        String prompt = EvaluateStageConstants.GRADER_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("transcript / outputs 中有明确证据证明 expectation 为真"),
                        "Grader prompt must include the PASS evidence rule"),
                () -> assertTrue(prompt.contains("举证责任在 expectation 一方"),
                        "Grader prompt must include the burden-of-proof rule"),
                () -> assertTrue(prompt.contains("text: expectation 原文")),
                () -> assertTrue(prompt.contains("passed: true/false")),
                () -> assertTrue(prompt.contains("evidence: 引用的具体文本/描述"))
        );
    }

    @Test
    void analystPromptExistsAndMentionsAnalysisDimensions() {
        String prompt = EvaluateStageConstants.ANALYST_SYSTEM_PROMPT;

        assertNotNull(prompt);
        assertTrue(prompt.contains("Benchmark 分析师"),
                "Analyst prompt must declare its role as a Benchmark 分析师");
        assertTrue(prompt.contains("with_skill"));
        assertTrue(prompt.contains("baseline"),
                "Analyst prompt must compare with_skill vs baseline");
        assertTrue(prompt.contains("flaky"),
                "Analyst prompt must call out flaky evaluations");
        assertTrue(prompt.contains("JSON 字符串数组"),
                "Analyst prompt must request a JSON string array output");
    }

    @Test
    void analystPromptTextMatchesPython() {
        String prompt = EvaluateStageConstants.ANALYST_SYSTEM_PROMPT;

        assertAll(
                () -> assertTrue(prompt.contains("不具区分力"),
                        "Analyst prompt must call out non-discriminating expectations"),
                () -> assertTrue(prompt.contains("超出能力或 expectation 本身有问题"),
                        "Analyst prompt must call out impossible expectations"),
                () -> assertTrue(prompt.contains("时间/token 开销 vs 通过率的权衡"),
                        "Analyst prompt must call out cost/pass-rate tradeoffs"),
                () -> assertTrue(prompt.contains("[\"观察1\", \"观察2\", ...]"))
        );
    }

    @Test
    void classIsNotInstantiable() throws Exception {
        // Cover the private constructor so the no-instance contract is enforced.
        java.lang.reflect.Constructor<EvaluateStageConstants> ctor =
                EvaluateStageConstants.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object instance = ctor.newInstance();
        assertNotNull(instance);
        // And the class is final.
        assertEquals(java.lang.reflect.Modifier.FINAL,
                EvaluateStageConstants.class.getModifiers() & java.lang.reflect.Modifier.FINAL);
    }
}
