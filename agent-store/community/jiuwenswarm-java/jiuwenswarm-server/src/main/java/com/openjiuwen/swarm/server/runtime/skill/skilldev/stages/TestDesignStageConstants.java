/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

/**
 * TEST_DESIGN stage constants.
 *
 * <p>Mirrors the module-level prompt constant at the top of Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/test_design_stage.py}.
 * The file has no numeric or enum-like module-level constants; the
 * single large multi-line system prompt drives the eval-design agent.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@link #TEST_DESIGN_SYSTEM_PROMPT}: partial (prompt text migrated; consumer handler deferred).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class TestDesignStageConstants {

    private TestDesignStageConstants() {
    }

    /**
     * Test-design Agent system prompt. Given a Skill, design
     * {@code {count}} realistic eval cases following the official
     * skill-creator evals.json schema. Mirrors Python's
     * {@code TEST_DESIGN_SYSTEM_PROMPT}.
     */
    public static final String TEST_DESIGN_SYSTEM_PROMPT = """
            根据以下 Skill 内容，设计 {count} 个测试用例。

            ## 测试用例设计原则

            ### prompt 要求（对齐官方标准）
            - 模拟真实用户输入：包含文件路径、个人背景、具体数据名称等细节
            - 混合不同长度和表达风格（正式/随意/简短/详细）
            - 覆盖不同复杂度和边缘场景
            - 有些用户不会明确提到 skill 名称，但确实需要这个 skill 的功能

            ### expectations（assertions）要求
            - 每条 expectation 是一个可客观验证的声明（字符串）
            - 使用描述性名称，让阅读者一眼理解检查的内容
            - 好的 expectation 是 *区分性的*：使用 skill 时通过，不使用时大概率失败
            - 避免太容易通过的检查（如只检查文件名存在，不检查内容）
            - 主观性输出（写作风格、设计质量）更适合人工评审，不强加 expectations

            ### 输出 JSON 格式（对齐官方 evals.json schema）
            {{
              "skill_name": "{skill_name}",
              "evals": [
                {{
                  "id": 1,
                  "prompt": "模拟用户的真实输入...",
                  "expected_output": "预期结果的人类可读描述",
                  "files": [],
                  "expectations": [
                    "输出中包含 X 的结构化数据",
                    "使用了 scripts/ 中的 Y 脚本"
                  ]
                }}
              ]
            }}
            """;
}
