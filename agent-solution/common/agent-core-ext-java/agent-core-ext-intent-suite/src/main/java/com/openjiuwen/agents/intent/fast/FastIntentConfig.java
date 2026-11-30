/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.fast;

/**
 * Explicit opt-in settings. HTTP and deployment settings do not belong here.
 *
 * @param enabled whether the fast-intent path is installed
 * @param syntheticToolCallPrefix namespace prefix for generated tool-call identifiers
 *
 * @since 0.1.1
 */
public record FastIntentConfig(boolean enabled, String syntheticToolCallPrefix) {
    public FastIntentConfig {
        if (syntheticToolCallPrefix == null || syntheticToolCallPrefix.isBlank()) {
            throw new IllegalArgumentException("syntheticToolCallPrefix must not be blank");
        }
    }

    /**
     * Returns the enabled fast-intent configuration with the standard tool-call prefix.
     *
     * @return enabled default fast-intent configuration
     */
    public static FastIntentConfig defaults() {
        return new FastIntentConfig(true, "fast-intent:");
    }
}
