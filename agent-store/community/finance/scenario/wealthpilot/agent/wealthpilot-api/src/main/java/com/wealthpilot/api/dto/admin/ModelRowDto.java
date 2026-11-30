/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.dto.admin;

import com.wealthpilot.common.security.TokenMasker;
import com.wealthpilot.domain.entity.ModelConfig;

import java.util.Map;

/**
 * 模型管理行契约（逐键对齐 Python backend/app/api/admin_model.py 的 _to_dict：
 * id/name/base_url/model/role/role_label/thinking_budget/max_tokens/enabled/token_set/token/
 * created_at/updated_at——record 驼峰声明，全局 JacksonConfig SNAKE_CASE 自动产出契约键）。
 *
 * <p>token 永不明文回传：只回打码（"*" × min(len,8)，TokenMasker）+ token_set 布尔。</p>
 *
 * @since 0.1.0
 */
public record ModelRowDto(
        Integer id,
        String name,
        String baseUrl,
        String model,
        String role,
        String roleLabel,
        Integer thinkingBudget,
        Integer maxTokens,
        Boolean enabled,
        boolean tokenSet,
        String token,
        String createdAt,
        String updatedAt) {
    /**
     * Python admin_model.py ROLE_LABELS 同款；未知 role 回落 role 本身（ROLE_LABELS.get(role, role)）
     */
    private static final Map<String, String> ROLE_LABELS =
            Map.of("main", "主对话", "impression", "初印象", "standby", "备用");

    /**
     * from.
     *
     * @param row row
     * @return result
     */

    public static ModelRowDto from(ModelConfig row) {
        String token = row.getToken() == null ? "" : row.getToken();
        String role = row.getRole();
        return new ModelRowDto(
                row.getId(),
                row.getName(),
                row.getBaseUrl(),
                row.getModel(),
                role,
                ROLE_LABELS.getOrDefault(role, role),

                // Python: int(row["thinking_budget"] or 1024) / int(row["max_tokens"] or 8192)——null/0 均回落
                orDefault(row.getThinkingBudget(), 1024),
                orDefault(row.getMaxTokens(), 8192),

                // Python: bool(row["enabled"])
                Boolean.TRUE.equals(row.getEnabled()),

                // Python: token_set = bool(token)
                !token.isEmpty(),
                TokenMasker.mask(token),
                row.getCreatedAt(),
                row.getUpdatedAt());
    }

    /**
     * Python `x or default` 语义：null 与 0 都回落默认值
     *
     * @param value value
     * @param fallback fallback
     * @return result
     */
    private static Integer orDefault(Integer value, int fallback) {
        return value == null || value == 0 ? fallback : value;
    }
}
