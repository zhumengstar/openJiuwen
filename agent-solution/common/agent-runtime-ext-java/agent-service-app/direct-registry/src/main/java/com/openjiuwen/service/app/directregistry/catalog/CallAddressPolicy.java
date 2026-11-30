/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.catalog;

import java.util.Locale;
import java.util.Optional;

/**
 * Candidate call-address policy of the dynamic catalog entries
 * (FEAT-062 L2 §5.1.4). The policy only affects dynamic candidates; static
 * entry URLs are always the call address as configured.
 *
 * @since 0.1.4
 */
public enum CallAddressPolicy {
    /**
     * Direct mode (default): candidate URLs come from D4 route-handle
     * resolution, with per-instance routing on the caller side.
     */
    RESOLVE,

    /**
     * Gateway mode: candidate URLs are the declared card addresses normalized
     * onto the gateway path entry ({@code {base}/a2a/agents/{agentId}}),
     * collapsed to one entry per agentId; instance routing moves to the
     * gateway and no D4 resolution call is made.
     */
    DECLARED;

    /**
     * Parses the configured policy value.
     *
     * @param value configured value, case-insensitive; blank means the default
     * @return the matching policy, or empty when the value is not a legal literal
     */
    public static Optional<CallAddressPolicy> fromConfig(String value) {
        if (value == null || value.isBlank()) {
            return Optional.of(RESOLVE);
        }
        if ("resolve".equalsIgnoreCase(value.trim())) {
            return Optional.of(RESOLVE);
        }
        if ("declared".equalsIgnoreCase(value.trim())) {
            return Optional.of(DECLARED);
        }
        return Optional.empty();
    }

    /**
     * Returns the lowercase configuration literal of this policy.
     *
     * @return the configuration literal
     */
    public String configValue() {
        return name().toLowerCase(Locale.ROOT);
    }
}
