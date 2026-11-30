/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

/**
 * Timeout policy helpers for browser runtime calls.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.browser_timeout_policy}.
 */
public final class BrowserTimeoutPolicy {

    private BrowserTimeoutPolicy() {
    }

    /**
     * Return {@code true} when short-timeout overrides are allowed.
     *
     * @return {@code true} if the {@code BROWSER_ALLOW_SHORT_TIMEOUT_OVERRIDE}
     *         env flag is set to a truthy value
     */
    public static boolean allowShortTimeoutOverride() {
        String value = System.getenv("BROWSER_ALLOW_SHORT_TIMEOUT_OVERRIDE");
        if (value == null) {
            return false;
        }
        String s = value.trim().toLowerCase();
        return s.equals("1") || s.equals("true") || s.equals("yes") || s.equals("on");
    }

    /**
     * Resolve the effective browser task timeout.
     *
     * <p>The requested timeout is clamped to the default unless
     * {@link #allowShortTimeoutOverride()} is enabled.
     *
     * @param requestedTimeoutS the caller-requested timeout (may be {@code null})
     * @param defaultTimeoutS  the default timeout
     * @return the effective timeout in seconds
     */
    public static int resolveBrowserTaskTimeout(Integer requestedTimeoutS, int defaultTimeoutS) {
        int effectiveDefault = Math.max(1, defaultTimeoutS);
        Integer parsedTimeout = null;
        if (requestedTimeoutS != null) {
            int candidate = requestedTimeoutS;
            if (candidate > 0) {
                parsedTimeout = candidate;
            }
        }
        if (parsedTimeout == null) {
            return effectiveDefault;
        }
        if (allowShortTimeoutOverride()) {
            return parsedTimeout;
        }
        return Math.max(parsedTimeout, effectiveDefault);
    }
}
