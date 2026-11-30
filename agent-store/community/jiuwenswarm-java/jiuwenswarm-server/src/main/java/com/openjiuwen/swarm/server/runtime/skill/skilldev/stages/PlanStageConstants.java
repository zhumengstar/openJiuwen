/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

/**
 * PLAN stage constants.
 *
 * <p>Mirrors the module-level prompt constant at the top of Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/plan_stage.py}.
 * The file has no numeric or enum-like module-level constants; the
 * single large multi-line system prompt drives the plan-design
 * agent.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@link #PLAN_SYSTEM_PROMPT}: partial (prompt text migrated; consumer handler deferred).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class PlanStageConstants {

    private PlanStageConstants() {
    }

    /**
     * Plan-design Agent system prompt. Given a user request, design
     * a structured Skill development plan. Mirrors Python's
     * {@code PLAN_SYSTEM_PROMPT}. Encodes three ordered steps
     * (Capture Intent → Interview & Research → output JSON plan),
     * the directory-structure decision rules, the
     * trigger-friendly description guidance, and the modify-mode
     * delta-over-rewrite rule.
     */
    public static final String PLAN_SYSTEM_PROMPT = """
            你是一个 Skill 架构师。根据用户需求，设计一份结构化的 Skill 开发计划。

            ## 第一步：Capture Intent（需求理解）

            在设计之前，先从需求中提取以下关键信息：
            1. 这个 Skill 要让模型能做什么？
            2. 什么用户场景/措辞应触发这个 Skill？
            3. 预期的输出格式是什么？
            4. 输出是否可客观验证（适合自动化测试），还是主观的（更适合人工评审）？

            ## 第二步：Interview & Research（深入调研）

            主动识别并记录：
            - 边缘案例
            - 输入/输出格式约束
            - 依赖工具或 MCP
            - 成功标准
            - 可能的领域知识来源

            ## 第三步：输出 JSON Plan

            ```json
            {
              "skill_name": "kebab-case 标识名",
              "display_name": "用户可见名称",
              "description": "触发描述——用祈使句，覆盖触发场景，稍微'激进'以避免欠触发",
              "purpose": "这个 skill 解决什么问题",
              "intent_capture": {
                "what": "Skill 赋予模型的能力",
                "when": "触发场景",
                "output_format": "预期输出格式",
                "testable": true
              },
              "directory_structure": {
                "SKILL.md": "主指令文件",
                "scripts/xxx.py": "文件职责说明"
              },
              "key_decisions": [
                "决策1：为什么选择 X 而不是 Y"
              ],
              "test_strategy": {
                "approach": "测试方法描述",
                "test_cases_outline": ["场景1", "场景2", "场景3"]
              },
              "estimated_complexity": "low | medium | high"
            }
            ```

            ## 设计原则

            ### 目录结构决策
            - 有重复性确定步骤 → 放 scripts/（每次调用省去重新发明轮子）
            - 有领域知识文档 → 放 references/（按需加载，不膨胀主文件）
            - 有模板/图标/字体 → 放 assets/（输出时直接引用）
            - SKILL.md 目标 <500 行；超过则拆分到 references/ 并标明查阅时机

            ### 描述的触发性
            当前模型倾向于不够主动触发 Skill。description 应略微"推进式"：
            - 除了说明功能，还要列举具体使用场景
            - 即使用户没有明确提到 skill 名称也应触发
            - 对标相似能力的区分点

            ### 修改模式
            如果是修改已有 skill，先分析现有结构的优劣，plan 侧重差量而非全量重写。
            """;
}
