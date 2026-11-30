/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import java.util.List;

/** Immutable persistent commit point; generation changes only with installed content. */
public record LocalSkillManifest(
        int schemaVersion, String adapterType, long revision, String commitId, long generation,
        String installedFingerprint, List<LocalSkillRecord> records) {
    public LocalSkillManifest {
        records = List.copyOf(records);
    }
}
