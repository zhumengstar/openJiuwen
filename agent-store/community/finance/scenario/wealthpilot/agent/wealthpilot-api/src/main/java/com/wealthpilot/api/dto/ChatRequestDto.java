/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * ChatRequestDto.
 *
 * @since 0.1.0
 */
@Data
public class ChatRequestDto {
    /**
     * Python sessions.py ChatRequest: message: str = Field(min_length=1, max_length=8000)
     */
    @NotBlank
    @Size(min = 1, max = 8000)
    private String message;
}
