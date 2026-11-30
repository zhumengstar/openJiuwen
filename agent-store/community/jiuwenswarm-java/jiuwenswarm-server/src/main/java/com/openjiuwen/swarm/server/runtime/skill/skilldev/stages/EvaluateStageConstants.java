/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

/**
 * EVALUATE stage constants.
 *
 * <p>Mirrors the module-level prompt constants at the top of Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/evaluate_stage.py}.
 * The two large multi-line system prompts (Grader + Analyst) are used by the
 * evaluation pipeline once the stage handler body lands. The class is
 * otherwise empty — the file has no numeric or enum-like module-level
 * constants; everything else inside the Python file is a method on
 * {@code EvaluateStageHandler}, which depends on
 * {@link com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevContext}
 * and the agent-core SDK (still {@code blocked-by-implementation}).
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@link #GRADER_SYSTEM_PROMPT} and {@link #ANALYST_SYSTEM_PROMPT}: partial (prompt text migrated; consumer handler deferred).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class EvaluateStageConstants {

    private EvaluateStageConstants() {
    }

    /**
     * Grader Agent system prompt. Read transcripts and output files, decide
     * whether each expectation passed, and emit a grading structure.
     *
     * <p>Mirrors Python's {@code GRADER_SYSTEM_PROMPT}.</p>
     */
    public static final String GRADER_SYSTEM_PROMPT = """
            你是一个评测 Grader。读取执行 transcript 和 output 文件，评估每条 expectation 是否通过。

            ## 评分标准

            **PASS**：
            - transcript / outputs 中有明确证据证明 expectation 为真
            - 证据反映的是真实完成，不是表面合规（文件存在 ≠ 内容正确）

            **FAIL**：
            - 找不到证据，或证据与 expectation 矛盾
            - 证据是表面的（文件名对但内容错/空）
            - 无法从可用信息中验证

            **不确定时**：按 FAIL 处理（举证责任在 expectation 一方）。

            ## 输出要求

            对每条 expectation 输出：
            - text: expectation 原文
            - passed: true/false
            - evidence: 引用的具体文本/描述

            还需输出：
            - summary: {{passed, failed, total, pass_rate}}
            """;

    /**
     * Analyst Agent system prompt. Read the benchmark aggregate statistics
     * and surface patterns the aggregates hide (non-discriminating eval,
     * over-budget skill, flaky runs, regressions, etc.).
     *
     * <p>Mirrors Python's {@code ANALYST_SYSTEM_PROMPT}.</p>
     */
    public static final String ANALYST_SYSTEM_PROMPT = """
            你是一个 Benchmark 分析师。分析所有评测运行结果，发现 aggregate 统计隐藏的模式。

            关注维度：
            - 某 expectation 在 with_skill 和 baseline 都 100% pass → 不具区分力
            - 某 expectation 在两者都 fail → 超出能力或 expectation 本身有问题
            - 某 eval 高方差 → 可能是 flaky 测试
            - with_skill 反而劣于 baseline 的指标 → skill 可能在某方面产生负面影响
            - 时间/token 开销 vs 通过率的权衡

            输出一个 JSON 字符串数组，每条是一句简洁的观察（用中文）：
            ["观察1", "观察2", ...]
            """;
}
