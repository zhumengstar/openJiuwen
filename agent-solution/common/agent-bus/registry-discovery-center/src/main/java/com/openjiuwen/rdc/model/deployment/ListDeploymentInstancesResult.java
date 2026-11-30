/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.model.deployment;

import java.util.List;
import java.util.Objects;

/**
 * Full deployment instance snapshot from a provider (Feat-015 0711 scope).
 *
 * <p>{@code sourceGeneration} carries the provider boot epoch (issue #213):
 * the RDC watermark compares (generation, revision) as an ordered pair, so a
 * provider restart (new generation, revision restarted at a small value) is
 * distinguishable from a genuinely stale snapshot.
 *
 * @since 0.1.0 (2026)
 * @param sourceId sourceId
 * @param sourceGeneration sourceGeneration
 * @param sourceRevision sourceRevision
 * @param observations observations
 */
public record ListDeploymentInstancesResult(
        String sourceId,
        long sourceGeneration,
        long sourceRevision,
        List<DeploymentInstanceObservation> observations
) {
    public ListDeploymentInstancesResult {
        Objects.requireNonNull(sourceId, "sourceId");
        Objects.requireNonNull(observations, "observations");
        observations = List.copyOf(observations);
    }

    /**
     * Backwards-compatible constructor for providers that do not model source
     * generations — treated as generation {@code 0}.
     *
     * @param sourceId sourceId
     * @param sourceRevision sourceRevision
     * @param observations observations
     */
    public ListDeploymentInstancesResult(
            String sourceId, long sourceRevision, List<DeploymentInstanceObservation> observations) {
        this(sourceId, 0L, sourceRevision, observations);
    }
}
