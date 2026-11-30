/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

/** Persisted identity, provenance and verified content of one installed skill. */
public record LocalSkillRecord(
        String adapterType, String skillId, String directoryKey, String localName, String relativePath,
        String displayName, String description, String resolvedVersion, String packageChecksum, String contentDigest,
        long skillMdMtime, String landedAt, String source) {
}
