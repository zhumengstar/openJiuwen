/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import com.openjiuwen.service.spec.ext.skillhub.SkillHubErrorCategory;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

public record SkillSyncReport(
        String syncId, String instanceId, String adapterType, String triggerSource, Instant startedAt,
        Instant completedAt, long durationMillis, String result, boolean committed, String failureStage,
        String failureReason, String failureDetail, long manifestRevision, String commitId, long generation,
        String installedFingerprint,
        int desiredCount, int installedCount, int failedCount, Set<String> added, Set<String> replaced,
        Set<String> removed, Set<String> unchanged, Set<String> metadataOnly, List<FailedItem> failedItems,
        Set<String> removalBlocked, Set<String> renamedPending, ExternalListFileLoader.Source visibleSkills,
        ExternalListFileLoader.Source versionRules, String applicationScope, String configurationFingerprint,
        Map<String, Long> phaseDurationMillis, Set<String> unusedVersionRules, List<ItemOutcome> items) {
    public record FailedItem(
            String skillId, SkillHubErrorCategory category, String reason, String previousVersion, String targetVersion,
            String appliedVersion) {
    }

    public record ItemOutcome(
            String skillId, String displayName, String localName, String previousVersion, String targetVersion,
            String appliedVersion, String changeReason, String validationMode) {
    }

    public SkillSyncReport {
        added = Set.copyOf(added);
        replaced = Set.copyOf(replaced);
        removed = Set.copyOf(removed);
        unchanged = Set.copyOf(unchanged);
        metadataOnly = Set.copyOf(metadataOnly);
        failedItems = List.copyOf(failedItems);
        removalBlocked = Set.copyOf(removalBlocked);
        renamedPending = Set.copyOf(renamedPending);
        phaseDurationMillis = Map.copyOf(phaseDurationMillis);
        unusedVersionRules = Set.copyOf(unusedVersionRules);
        items = List.copyOf(items);
    }
}
