/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.skill;

/**
 * 技能详情（对齐 Python admin_skills.py get_skill 的返回字典：
 * {"name": meta.name or slug, "description": meta.description or "", "content": 正文}）。
 *
 * @param name        技能显示名（frontmatter name，缺失时回落 slug）
 * @param description 技能描述（frontmatter description，缺失时 ""）
 * @param content     SKILL.md 去掉 frontmatter 后的正文（仅剥前导换行，与 Python lstrip("\n") 一致）
 * @return result
 * @since 0.1.0
 */
public record SkillDetail(String name, String description, String content) {
}
