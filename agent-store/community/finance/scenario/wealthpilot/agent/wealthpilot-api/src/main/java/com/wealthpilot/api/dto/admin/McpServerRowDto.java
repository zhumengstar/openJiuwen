/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.dto.admin;

import com.wealthpilot.common.security.TokenMasker;
import com.wealthpilot.domain.entity.McpServer;

/**
 * MCP 服务管理行契约（逐键对齐 Python backend/app/api/admin_mcp.py 的 _to_dict：
 * id/name/url/enabled/api_token_set/api_token/created_at/updated_at——record 驼峰声明，
 * 全局 SNAKE_CASE 自动产出契约键）。api_token 永不明文回传（TokenMasker 打码）。
 *
 * @since 0.1.0
 */
public record McpServerRowDto(
        Integer id,
        String name,
        String url,
        Boolean enabled,
        boolean apiTokenSet,
        String apiToken,
        String createdAt,
        String updatedAt) {
    /**
     * from.
     *
     * @param row row
     * @return result
     */

    public static McpServerRowDto from(McpServer row) {
        String token = row.getApiToken() == null ? "" : row.getApiToken();
        return new McpServerRowDto(
                row.getId(),
                row.getName(),
                row.getUrl(),
                Boolean.TRUE.equals(row.getEnabled()),
                !token.isEmpty(),
                TokenMasker.mask(token),
                row.getCreatedAt(),
                row.getUpdatedAt());
    }
}
