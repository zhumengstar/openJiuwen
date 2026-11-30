/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.facade;

import java.util.UUID;

/**
 * Trace-correlation helper for the facade entries: extracts the W3C
 * {@code traceparent} span id, or mints a random trace id when the header is
 * absent / malformed. Shared by the root, path, discovery and callback
 * entries so every audit record and error body carries the same correlation.
 *
 * @since 0.2.0
 */
public final class TraceIds {
    private TraceIds() {
        throw new AssertionError("utility class must not be instantiated");
    }

    /**
     * Resolve the request trace id from the W3C {@code traceparent} header.
     *
     * @param traceparent raw header value (may be absent)
     * @return the traceparent trace id (second field), or a random UUID
     */
    public static String fromTraceparent(String traceparent) {
        if (traceparent != null && !traceparent.isBlank()) {
            String[] parts = traceparent.split("-");
            if (parts.length >= 2 && !parts[1].isBlank()) {
                return parts[1];
            }
        }
        return UUID.randomUUID().toString();
    }
}
