/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.ext.skillhub.dto;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** A validated complete listing. OBSERVED is not a transactional remote snapshot. */
public record CatalogSnapshot(
        List<SkillHubCatalogEntry> entries, Consistency consistency, String sourceRevision, Validation validation) {
    public CatalogSnapshot {
        entries = List.copyOf(entries);
        Objects.requireNonNull(consistency, "consistency");
        Objects.requireNonNull(validation, "validation");
        if (
                !validation.complete() || validation.observedCount() != entries.size()
                || validation.declaredTotal() != entries.size()) {
            throw new IllegalArgumentException("catalog listing is incomplete");
        }
        var ids = new HashSet<String>();
        for (SkillHubCatalogEntry entry : entries) {
            if (!ids.add(entry.skillId())) {
                throw new IllegalArgumentException("duplicate catalog skillId");
            }
        }
        if (consistency == Consistency.SNAPSHOT && (sourceRevision == null || sourceRevision.isBlank())) {
            throw new IllegalArgumentException("a remote snapshot requires its source revision");
        }
    }

    /**
     * How the listing was obtained: OBSERVED pages the hub without a transactional guarantee,
     * SNAPSHOT pins a source revision.
     */
    public enum Consistency {
        OBSERVED, SNAPSHOT
    }

    public record Validation(int pageCount, long declaredTotal, int observedCount, boolean complete) {
        public Validation {
            if (pageCount < 1 || declaredTotal < 0 || observedCount < 0) {
                throw new IllegalArgumentException("invalid catalog pagination validation");
            }
        }
    }
}
