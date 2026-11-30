/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.model.deployment;

/**
 * Raised when a provider replays the same {@code sourceRevision} (same
 * {@code sourceGeneration}) with conflicting snapshot content (Feat-015 0711
 * §5.1.4). Carries the tenant whose per-tenant fingerprint conflicts, so the
 * caller can mark exactly that tenant's source state stale (issue #214 —
 * per-tenant source freshness).
 *
 * @since 0.1.0 (2026)
 */
public final class SourceRevisionConflictException extends RuntimeException {
    private final String tenantId;
    private final String sourceId;
    private final long sourceRevision;

    public SourceRevisionConflictException(String tenantId, String sourceId,
                                           long sourceRevision, String message) {
        super(message);
        this.tenantId = tenantId;
        this.sourceId = sourceId;
        this.sourceRevision = sourceRevision;
    }

    /**
     * tenantId.
     *
     * @return result
     * @since 0.1.0
     */
    public String tenantId() {
        return tenantId;
    }

    /**
     * sourceId.
     *
     * @return result
     * @since 0.1.0
     */
    public String sourceId() {
        return sourceId;
    }

    /**
     * sourceRevision.
     *
     * @return result
     * @since 0.1.0
     */
    public long sourceRevision() {
        return sourceRevision;
    }
}
