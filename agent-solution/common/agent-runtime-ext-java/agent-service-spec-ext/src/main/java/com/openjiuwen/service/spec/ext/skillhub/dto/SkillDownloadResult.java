/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.ext.skillhub.dto;

import java.nio.file.Path;
import java.util.Objects;

/** checksumSha256 is computed from the downloaded archive bytes, before extraction. */
public record SkillDownloadResult(Path skillPath, String resolvedVersion, String checksumSha256, long downloadedBytes) {
    public SkillDownloadResult {
        Objects.requireNonNull(skillPath, "skillPath");
        if (
                resolvedVersion == null || resolvedVersion.isBlank() || checksumSha256 == null
                || !checksumSha256.matches("[a-fA-F0-9]{64}") || downloadedBytes <= 0) {
            throw new IllegalArgumentException("invalid downloaded package identity");
        }
    }
}
