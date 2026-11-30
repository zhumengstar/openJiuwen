/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.dto;

import com.wealthpilot.domain.entity.Session;

/**
 * 会话契约 DTO（前端 types.ts ChatSession：id/customer_id/title/status/created_at/updated_at）。
 * 全局 SNAKE_CASE 命名策略自动产出 snake_case 键；id 必须 String（Python sess_xxx 字符串主键）。
 *
 * @since 0.1.0
 */
public record SessionDto(
        String id,
        Integer customerId,
        String title,
        String status,
        String createdAt,
        String updatedAt) {
    /**
     * from.
     *
     * @param session session
     * @return result
     */

    public static SessionDto from(Session session) {
        return new SessionDto(
                session.getId(),
                session.getCustomerId(),
                session.getTitle(),
                session.getStatus(),
                session.getCreatedAt(),
                session.getUpdatedAt());
    }
}
