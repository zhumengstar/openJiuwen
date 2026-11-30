/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.dto;

import com.wealthpilot.domain.entity.CustomerMemory;

/**
 * 客户记忆契约 DTO（GET /api/customers/{id}/memory 裸数组元素；
 * Python db.py list_memory 行形状：id/customer_id/kind/content/created_at）。
 *
 * @since 0.1.0
 */
public record MemoryDto(
        String id,
        Integer customerId,
        String kind,
        String content,
        String createdAt) {
    /**
     * from.
     *
     * @param memory memory
     * @return result
     */

    public static MemoryDto from(CustomerMemory memory) {
        return new MemoryDto(
                memory.getId(),
                memory.getCustomerId(),
                memory.getKind(),
                memory.getContent(),
                memory.getCreatedAt());
    }
}
