/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import java.util.List;

/**
 * Candidate projection from backend rows to the unified API surface
 * (FEAT-048 L2 §5.4): issues the opaque route handle per candidate, forces
 * health to ONLINE (intermediate self-backend states never reach the wire),
 * and applies the documented defaults for absent weight/concurrency.
 *
 * @since 0.1.0 (2026)
 */
public final class CandidateAssembler {
    private static final int DEFAULT_WEIGHT = 100;

    private static final int DEFAULT_MAX_CONCURRENCY = 10;

    private final RouteHandleIssuer issuer;

    /**
     * Builds the assembler on top of one handle issuer.
     *
     * @param issuer the server-side handle issuer
     */
    public CandidateAssembler(RouteHandleIssuer issuer) {
        this.issuer = issuer;
    }

    /**
     * Projects backend rows into the D1 candidate entries with the embedded
     * card snapshot. The candidate order follows the backend row order.
     *
     * @param tenantId the caller tenant, encoded into every route handle
     * @param agentId the queried agent identifier
     * @param card the agent card snapshot to embed
     * @param rows the backend instance rows, never null
     * @return the projected candidate entries, never null
     */
    public List<CandidateEntry> assemble(String tenantId, String agentId, RegistryBackend.CardSnapshot card,
            List<RegistryBackend.BackendInstance> rows) {
        CardObject cardObject = new CardObject(card.agentName(), card.rawJson());
        return rows.stream()
                .map(row -> assembleEntry(tenantId, agentId, cardObject, row))
                .toList();
    }

    private CandidateEntry assembleEntry(String tenantId, String agentId, CardObject cardObject,
            RegistryBackend.BackendInstance row) {
        String routeHandle = issuer.issue(tenantId, agentId, row);
        return new CandidateEntry(row.instanceId(), row.serviceId(), routeHandle, CandidateEntry.ONLINE,
                positiveOr(row.weight(), DEFAULT_WEIGHT), positiveOr(row.maxConcurrency(), DEFAULT_MAX_CONCURRENCY),
                row.region(), row.frameworkType(), row.contractVersion(), row.capabilityVersion(), row.agentName(),
                cardObject);
    }

    private static int positiveOr(int value, int fallback) {
        return value > 0 ? value : fallback;
    }
}
