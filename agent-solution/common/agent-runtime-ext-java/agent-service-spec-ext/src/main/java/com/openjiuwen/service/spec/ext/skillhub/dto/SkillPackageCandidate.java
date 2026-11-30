/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.ext.skillhub.dto;

/** Resolved package identity. candidateToken is opaque, temporary and must not be logged. */
public record SkillPackageCandidate(
        String skillId, String requestedVersion, String resolvedVersion, String checksumSha256, Long fileSize,
        String candidateToken) {
    public SkillPackageCandidate {
        if (
                skillId == null || skillId.isBlank() || resolvedVersion == null || resolvedVersion.isBlank()
                || candidateToken == null || candidateToken.isBlank()) {
            throw new IllegalArgumentException("resolved package identity is required");
        }
        if (requestedVersion != null && (requestedVersion.isBlank() || !requestedVersion.equals(resolvedVersion))) {
            throw new IllegalArgumentException("resolved package does not match the exact requested version");
        }
        if (checksumSha256 != null && !checksumSha256.matches("[a-fA-F0-9]{64}")) {
            throw new IllegalArgumentException("invalid package SHA-256");
        }
        if (fileSize != null && fileSize < 0) {
            throw new IllegalArgumentException("invalid package size");
        }
    }

    @Override
    public String toString() {
        return "SkillPackageCandidate[skillId=" + skillId + ", requestedVersion=" + requestedVersion
                + ", resolvedVersion=" + resolvedVersion + ", candidateToken=redacted]";
    }
}
