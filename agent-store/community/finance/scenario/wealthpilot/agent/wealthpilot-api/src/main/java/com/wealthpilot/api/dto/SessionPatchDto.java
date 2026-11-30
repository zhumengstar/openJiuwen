/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * SessionPatchDto.
 *
 * @since 0.1.0
 */
@Data
public class SessionPatchDto {
    @Size(max = 100)
    private String title;

    @Pattern(regexp = "^(active|archived)$")
    private String status;
}
