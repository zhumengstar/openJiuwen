/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import java.nio.file.Path;
import java.util.List;

/** Fully verified manifest and its sole managed scan root. */
public record PublishedSkillSnapshot(LocalSkillManifest manifest, Path activeRoot) {
    /**
     * Returns the published skill records.
     *
     * @return immutable records of the published manifest
     */
    public List<LocalSkillRecord> records() {
        return manifest.records();
    }

    /**
     * Returns the publication generation.
     *
     * @return generation counter of the published manifest
     */
    public long generation() {
        return manifest.generation();
    }

    /**
     * Returns the manifest revision.
     *
     * @return revision counter of the published manifest
     */
    public long revision() {
        return manifest.revision();
    }

    /**
     * Returns the fingerprint of the installed content.
     *
     * @return digest over the published records, stable for identical content
     */
    public String installedFingerprint() {
        return manifest.installedFingerprint();
    }
}
