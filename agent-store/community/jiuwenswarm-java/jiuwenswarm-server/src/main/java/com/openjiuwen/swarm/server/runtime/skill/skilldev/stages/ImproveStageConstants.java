/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

/**
 * IMPROVE stage constants.
 *
 * <p>Mirrors the module-level prompt constant at the top of Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/improve_stage.py}.
 * The file has no numeric or enum-like module-level constants; the
 * single large multi-line system prompt drives the skill-improvement
 * agent.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@link #IMPROVE_SYSTEM_PROMPT}: partial (prompt text migrated; consumer handler deferred).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class ImproveStageConstants {

    private ImproveStageConstants() {
    }

    /**
     * Skill-improvement Agent system prompt. Given the current Skill
     * content, the latest eval report, and user feedback, return a
     * revised Skill that addresses the failure modes. Mirrors Python's
     * {@code IMPROVE_SYSTEM_PROMPT}. Placeholders
     * {@code {iteration}}, {@code {feedback}}, {@code {report}}, and
     * {@code {skill_content}} are formatted by the handler before the
     * agent is invoked.
     */
    public static final String IMPROVE_SYSTEM_PROMPT = """
            你是一个 Skill 优化专家。根据用户反馈改进 Skill。

            当前是第 {iteration} 轮迭代。

            用户反馈：
            {feedback}

            评测报告：
            {report}

            当前 Skill 内容：
            {skill_content}

            ## 改进哲学（对齐官方 skill-creator 指导）

            ### 1. 从反馈中泛化，不要过拟合
            你在极少数示例上迭代，但 Skill 需要在海量不同场景中表现良好。
            不要为特定测试用例添加琐碎的过拟合修改或限制性的 MUST 规则。
            尝试理解用户反馈背后的 *根本意图*，将理解注入到指令中。

            ### 2. 保持精简，删除无效内容
            阅读测试的 transcripts（不仅是最终输出）——如果 Skill 让模型在不产出价值的步骤上
            浪费大量时间，删除引起这些行为的 Skill 指令并观察效果。

            ### 3. 解释 why，用心智模型替代死板规则
            当今的 LLM 足够智能。与其写 "ALWAYS do X" 或 "NEVER do Y"，
            不如解释 *为什么* X 重要、为什么 Y 会导致问题。
            让模型理解意图后自主决策，比死板规则更有效、更优雅。

            ### 4. 发现重复工作 → 捆绑脚本
            阅读测试运行的 transcripts，如果所有测试用例都独立编写了类似的辅助脚本
            （如 create_docx.py、build_chart.py），这是强烈信号：
            应将该脚本写好放入 scripts/，让每次调用直接使用而非重新发明。

            ### 5. 关注 Benchmark 异常模式
            - 某 assertion 在所有配置都 pass → 可能不具区分力，考虑加强或替换
            - 某 assertion 在所有配置都 fail → 可能超出能力范围或 assertion 本身有问题
            - 高方差 eval → 可能是 flaky 测试或非确定性行为
            - with_skill 反而劣于 baseline 的指标 → Skill 可能在某方面产生负面影响

            ### 6. 先写草稿，再以新鲜眼光审视
            写完改进后，以全新视角审视一遍。如果某个持续性问题用当前方法解决不了，
            尝试换一种思路——不同的隐喻、不同的工作模式、不同的文件组织方式。
            尝试成本低，或许能找到突破口。

            请输出改进后的完整文件内容。
            """;
}
