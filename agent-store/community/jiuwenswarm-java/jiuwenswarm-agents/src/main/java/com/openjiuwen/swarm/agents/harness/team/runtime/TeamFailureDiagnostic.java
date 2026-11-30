/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team.runtime;

import com.openjiuwen.swarm.common.SensitiveDataFilter;

import java.util.Map;
import java.util.regex.Pattern;

/** Bounded, credential- and path-redacted member failure details for events and history. */
public final class TeamFailureDiagnostic {
    private static final Pattern LOCATION = Pattern.compile(
            "(?i)(?:https?://|[a-z]:[\\\\/]|/)[^\\s\"'<>]*");

    private TeamFailureDiagnostic() { }

    public static Map<String, Object> describe(Throwable error) {
        Throwable cause = error;
        for (int depth = 0; depth < 8 && cause.getCause() != null && cause.getCause() != cause; depth++) {
            cause = cause.getCause();
        }
        return Map.of("error_type", cause.getClass().getSimpleName(), "error", message(cause.getMessage()));
    }

    public static String message(String value) {
        if (value == null || value.isBlank()) {
            return "Member operation failed without an error message";
        }
        String safe = LOCATION.matcher(SensitiveDataFilter.sanitize(value)).replaceAll("[location]")
                .replaceAll("[\\p{Cntrl}]", " ");
        return safe.length() > 512 ? safe.substring(0, 512) + "…" : safe;
    }
}
