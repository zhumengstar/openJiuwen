/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

/** Sanitized result for one built-in or external extension. */
public record ExtensionLoadResult(String extensionId, ExtensionLoadStatus status, String origin, String diagnostic) {
    public ExtensionLoadResult {
        extensionId = safe(extensionId, "unknown");
        status = status == null ? ExtensionLoadStatus.FAILED : status;
        origin = safe(origin, "unknown");
        diagnostic = safe(diagnostic, "");
    }

    private static String safe(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
