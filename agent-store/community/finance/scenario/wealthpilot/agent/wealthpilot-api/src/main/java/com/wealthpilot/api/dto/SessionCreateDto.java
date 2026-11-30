/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * SessionCreateDto.
 *
 * @since 0.1.0
 */
@Data
public class SessionCreateDto {
    @NotBlank
    @Size(max = 100)
    private String title = "新会话";
}
