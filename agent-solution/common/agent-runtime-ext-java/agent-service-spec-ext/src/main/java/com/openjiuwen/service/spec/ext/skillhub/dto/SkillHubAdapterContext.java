/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.ext.skillhub.dto;

import java.nio.file.Path;
import java.util.Objects;

/** Neutral lifecycle context; never contains credentials or adapter-specific addresses. */
public record SkillHubAdapterContext(String type, Path localDir) {
    public SkillHubAdapterContext {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("adapter type is required");
        }
        localDir = Objects.requireNonNull(localDir, "localDir").toAbsolutePath().normalize();
    }
}
