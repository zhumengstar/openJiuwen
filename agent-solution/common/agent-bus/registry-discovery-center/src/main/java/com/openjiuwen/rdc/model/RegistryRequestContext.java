/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.model;

import java.time.Instant;
import java.util.Objects;

/**
 * Unified governance context for discovery and trusted route resolution
 * (Feat-015 0711 scope §3 {@code RegistryRequestContext}).
 *
 * @since 0.1.0 (2026)
 * @param tenantId tenantId
 * @param callerRef callerRef
 * @param traceId traceId
 * @param requestId requestId
 * @param deadline deadline
 */
public record RegistryRequestContext(
        String tenantId,
        String callerRef,
        String traceId,
        String requestId,
        Instant deadline
) {
    public RegistryRequestContext {
        Objects.requireNonNull(deadline, "deadline");
    }

    private static void requireNonBlank(String value, String name, String traceId) {
        // null must map to INVALID_QUERY (HTTP 400), not NPE → 500 (SIT Bug #1).
        if (value == null || value.isBlank()) {
            throw new InvalidDiscoveryQueryException(
                    "INVALID_QUERY", name + " must not be blank", traceId != null ? traceId : "");
        }
    }

    /**
     * validate.
     *
     * @since 0.1.0
     */
    public void validate() {
        requireNonBlank(tenantId, "tenantId", traceId);
        requireNonBlank(callerRef, "callerRef", traceId);
        requireNonBlank(traceId, "traceId", traceId);
        requireNonBlank(requestId, "requestId", traceId);
    }
}
