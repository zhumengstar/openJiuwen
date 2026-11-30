/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.model.deployment;

import java.time.Instant;
import java.util.Objects;

/**
 * Provider observation of a single physical runtime instance (Feat-015 0711
 * {@code DeploymentInstanceObservation}).
 *
 * <p>{@code sourceGeneration} distinguishes provider boot epochs (issue #213):
 * a provider restart starts a new generation whose revision counter restarts
 * from a small value, so the RDC watermark must compare (generation, revision)
 * as an ordered pair instead of revision alone. Providers that do not model
 * generations report {@code 0} (the delegating constructor default).
 *
 * @since 0.1.0 (2026)
 * @param tenantId tenantId
 * @param serviceId serviceId
 * @param instanceId instanceId
 * @param internalBaseUrl internalBaseUrl
 * @param deploymentVersion deploymentVersion
 * @param readiness readiness
 * @param sourceId sourceId
 * @param sourceGeneration sourceGeneration
 * @param sourceRevision sourceRevision
 * @param observedAt observedAt
 */
public record DeploymentInstanceObservation(
        String tenantId,
        String serviceId,
        String instanceId,
        String internalBaseUrl,
        String deploymentVersion,
        Readiness readiness,
        String sourceId,
        long sourceGeneration,
        long sourceRevision,
        Instant observedAt
) {
    public DeploymentInstanceObservation {
        Objects.requireNonNull(readiness, "readiness");
        Objects.requireNonNull(observedAt, "observedAt");
    }

    /**
     * Backwards-compatible constructor for providers that do not model source
     * generations — treated as generation {@code 0}.
     *
     * @param tenantId tenantId
     * @param serviceId serviceId
     * @param instanceId instanceId
     * @param internalBaseUrl internalBaseUrl
     * @param deploymentVersion deploymentVersion
     * @param readiness readiness
     * @param sourceId sourceId
     * @param sourceRevision sourceRevision
     * @param observedAt observedAt
     */
    public DeploymentInstanceObservation(
            String tenantId,
            String serviceId,
            String instanceId,
            String internalBaseUrl,
            String deploymentVersion,
            Readiness readiness,
            String sourceId,
            long sourceRevision,
            Instant observedAt) {
        this(tenantId, serviceId, instanceId, internalBaseUrl, deploymentVersion,
                readiness, sourceId, 0L, sourceRevision, observedAt);
    }

    /**
     * reconcileKey.
     *
     * @return result
     * @since 0.1.0
     */
    public String reconcileKey() {
        return tenantId + ":" + serviceId + ":" + instanceId;
    }
}
