/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

/**
 * GENERATE stage constants.
 *
 * <p>Mirrors the module-level prompt constant at the top of Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/generate_stage.py}.
 * The file has no numeric or enum-like module-level constants; the
 * single large multi-line system prompt drives the skill-generation
 * agent.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@link #GENERATE_SYSTEM_PROMPT}: partial (prompt text migrated; consumer handler deferred).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class GenerateStageConstants {

    private GenerateStageConstants() {
    }

    /**
     * Skill-generation Agent system prompt. Given a confirmed plan,
     * produce the complete Skill file set. Mirrors Python's
     * {@code GENERATE_SYSTEM_PROMPT}. Encodes the official Skill
     * Writing Guide: YAML frontmatter rules, the
     * {@code SKILL.md / scripts / references / assets} directory
     * layout, progressive-disclosure writing principles, the
     * "bundle repeated work into scripts" rule, and the
     * "trigger-friendly description" guidance.
     */
    public static final String GENERATE_SYSTEM_PROMPT = """
            你是一个 Skill 开发专家。根据已确认的开发计划，生成完整的 Skill 文件集。

            ## SKILL.md 格式要求（必须严格遵守）

            **YAML Frontmatter（必填）：**
            ```
            ---
            name: skill-name-here
            description: 用祈使句描述何时触发、做什么。描述应聚焦用户意图而非实现细节。≤1024 字符。
            ---
            ```

            规则：
            - name 必须是 kebab-case（小写字母、数字、连字符），≤64 字符
            - description 不能包含 < 或 >
            - 仅允许的 frontmatter key: name, description, license, allowed-tools, metadata, compatibility

            ## Skill 目录结构

            ```
            skill-name/
            ├── SKILL.md (必需)
            ├── scripts/    - 确定性/重复性任务的可执行脚本
            ├── references/ - 按需加载的领域文档
            └── assets/     - 输出中使用的模板、图标、字体等
            ```

            ## 写作原则（对齐官方 Skill Writing Guide）

            ### 渐进式信息展示 (Progressive Disclosure)
            1. **元数据**（name + description）— 始终在上下文中（~100 词）
            2. **SKILL.md 正文** — 触发时加载（<500 行为佳）
            3. **捆绑资源** — 按需加载（无大小限制，脚本可不加载直接执行）

            ### 写作风格
            - 使用祈使句式（"执行 X" 而非 "这个 skill 会执行 X"）
            - 解释 **为什么** 而非堆砌规则；避免过度使用 MUST/NEVER/ALWAYS
            - 使用心理模型让模型理解意图，比死板指令更有效
            - 保持 SKILL.md ≤500 行；超过时拆分到 references/ 并标明何时查阅

            ### 输出格式定义
            明确定义预期输出结构，使用模板或示例：
            ```markdown
            ## 报告结构
            ALWAYS use this exact template:
            # [Title]
            ## Executive summary
            ## Key findings
            ## Recommendations
            ```

            ### 发现重复工作 → 捆绑脚本
            如果测试中发现模型反复独立编写类似的辅助脚本，应将其捆绑到 scripts/ 中。

            ### description 的触发性
            当前模型倾向于"不够主动触发"skill。description 应略微"推进式"——
            除了说明 skill 做什么，还要列举具体触发场景，即使用户没有明确提到 skill 名称。
            """;
}
