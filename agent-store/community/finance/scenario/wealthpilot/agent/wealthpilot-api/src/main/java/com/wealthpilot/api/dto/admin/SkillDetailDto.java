/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.dto.admin;

import com.wealthpilot.domain.skill.SkillDetail;

/**
 * 技能详情契约（对齐 Python admin_skills.py get_skill 的返回字典：name/description/content，
 * GET /api/admin/skills/{name} 裸对象返回；前端 types.ts AdminSkillDetail 同形）。
 *
 * @param name name
 * @param description description
 * @param content content
 * @return result
 * @since 0.1.0
 */
public record SkillDetailDto(String name, String description, String content) {
    /**
     * from.
     *
     * @param detail detail
     * @return result
     */

    public static SkillDetailDto from(SkillDetail detail) {
        return new SkillDetailDto(detail.name(), detail.description(), detail.content());
    }
}
