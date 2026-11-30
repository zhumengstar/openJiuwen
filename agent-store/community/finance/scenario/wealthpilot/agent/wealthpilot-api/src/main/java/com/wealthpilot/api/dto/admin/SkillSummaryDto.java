/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.dto.admin;

import com.wealthpilot.domain.skill.SkillRecord;

/**
 * 技能列表行契约（对齐 Python backend/app/api/admin_skills.py _list_one 的返回字典：
 * name/description/dir/mtime；前端 types.ts AdminSkill 同形）。
 * dir 为技能目录名字符串（Python dir_.name；SkillRecord 持 Path，此处取 getFileName）。
 *
 * @param name name
 * @param description description
 * @param dir dir
 * @param mtime mtime
 * @return result
 * @since 0.1.0
 */
public record SkillSummaryDto(String name, String description, String dir, long mtime) {
    /**
     * from.
     *
     * @param record record
     * @return result
     */

    public static SkillSummaryDto from(SkillRecord record) {
        return new SkillSummaryDto(
                record.name(),
                record.description(),
                record.dir().getFileName().toString(),
                record.mtime());
    }
}
