/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

/**
 * One D1 candidate entry (FEAT-048 L2 §2.1/§5.4). The physical endpoint is
 * never carried — the opaque {@code routeHandle} is the only routing
 * reference and resolves through D4. The health field is always ONLINE on
 * the API surface; intermediate self-backend states never leak.
 *
 * @param instanceId registry-side instance identifier
 * @param serviceId logical service identifier
 * @param routeHandle opaque short-lived route reference
 * @param health instance health, always ONLINE
 * @param weight routing weight (default 100)
 * @param maxConcurrency per-instance concurrency ceiling (default 10)
 * @param region deployment region, or null when not declared
 * @param frameworkType framework identifier, or null when not declared
 * @param contractVersion contract version, or null when not declared
 * @param capabilityVersion capability version, or null when not declared
 * @param agentName the card display name
 * @param card the embedded card object
 * @since 0.1.0 (2026)
 */
public record CandidateEntry(String instanceId, String serviceId, String routeHandle, String health, int weight,
        int maxConcurrency, String region, String frameworkType, String contractVersion, String capabilityVersion,
        String agentName, CardObject card) {

    /**
     * The only health value exposed on the unified API surface.
     */
    public static final String ONLINE = "ONLINE";
}
