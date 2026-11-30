/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.skill;

import java.nio.file.Path;

/**
 * 技能列表行（对齐 Python admin_skills.py _list_one 的返回字典：
 * name=frontmatter name 或目录名兜底，description=frontmatter description 或 ""，
 * dir=技能目录，mtime=SKILL.md lastModified 秒）。
 *
 * <p>注意：Python 契约里 "dir" 是目录名字符串（dir_.name）；此处按实施计划持有 Path，
 * 由 api 层 SkillSummaryDto（Phase 5b）取 {@code dir().getFileName()} 产出契约键。</p>
 *
 * @param name        技能显示名（frontmatter name，缺失时回落目录名）
 * @param description 技能描述（frontmatter description，缺失时 ""）
 * @param dir         技能目录绝对路径
 * @param mtime       SKILL.md 最后修改时间（epoch 秒；Python st_mtime 为浮点秒，
 * @return result
 * @since 0.1.0
 */
public record SkillRecord(String name, String description, Path dir, long mtime) {
}
