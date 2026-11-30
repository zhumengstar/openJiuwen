/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import java.nio.file.Path;
import java.util.Map;

/** A complete desired set plus verified staging roots keyed by stable skill ID. */
public record PreparedSkillPlan(
        long baseRevision, LocalSkillManifest candidateManifest, Map<String, Path> stagedSkillRoots) {
    public PreparedSkillPlan {
        stagedSkillRoots = Map.copyOf(stagedSkillRoots);
    }
}
