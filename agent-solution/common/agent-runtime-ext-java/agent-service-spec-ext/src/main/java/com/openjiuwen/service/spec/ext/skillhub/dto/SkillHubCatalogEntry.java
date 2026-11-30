/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.ext.skillhub.dto;

import java.util.List;

/** Catalog hints; the artifact candidate is authoritative for the installed version. */
public record SkillHubCatalogEntry(
        String skillId, String displayName, String description, String latestVersion, List<String> availableVersions) {
    public SkillHubCatalogEntry {
        if (skillId == null || skillId.isBlank()) {
            throw new IllegalArgumentException("skillId is required");
        }
        displayName = displayName == null ? "" : displayName;
        description = description == null ? "" : description;
        // null means unknown; an empty list means a known empty set.
        availableVersions = availableVersions == null ? null : List.copyOf(availableVersions);
    }
}
