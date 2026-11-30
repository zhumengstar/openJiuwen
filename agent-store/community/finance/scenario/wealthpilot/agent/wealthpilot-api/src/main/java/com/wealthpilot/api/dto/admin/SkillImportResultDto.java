/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.dto.admin;

import com.wealthpilot.domain.skill.SkillZipService;

import java.util.List;

/**
 * 技能 zip 导入结果契约（对齐 Python admin_skills.py import_skills 的返回字典：
 * {"imported": [...], "skipped": [...]}，POST /api/admin/skills/import 裸对象返回）。
 *
 * @param imported imported
 * @param skipped skipped
 * @return result
 * @since 0.1.0
 */
public record SkillImportResultDto(List<String> imported, List<String> skipped) {
    /**
     * from.
     *
     * @param result result
     * @return result
     */

    public static SkillImportResultDto from(SkillZipService.ImportResult result) {
        return new SkillImportResultDto(result.imported(), result.skipped());
    }
}
