/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import java.util.Set;

/**
 * Configurable registration-path policy (FEAT-048 L2 §3.1): the unified
 * registration face (A1~A3) honours exactly one of {@code push} (agent-initiated,
 * the delivery default) or {@code reconciliation} (deployment-platform path).
 * Requests on the disabled path answer 410 REGISTRATION_DISABLED instead of
 * being silently dropped; configuring both paths (or none) fails startup.
 *
 * @since 0.1.0 (2026)
 */
public final class RegistrationPathGuard {
    /**
     * Agent-initiated registration path (the unified API main path).
     */
    public static final String PUSH = "push";

    /**
     * Deployment-platform reconciliation path.
     */
    public static final String RECONCILIATION = "reconciliation";

    private final boolean pushEnabled;

    /**
     * Builds the guard from the configured path set.
     *
     * @param configuredPaths the configured registration paths; must name
     *        exactly one of {@code push} / {@code reconciliation}
     * @throws IllegalStateException when the set is empty, names both paths,
     *         or contains an unknown value
     */
    public RegistrationPathGuard(Set<String> configuredPaths) {
        Set<String> normalized = configuredPaths == null ? Set.of() : Set.copyOf(configuredPaths);
        if (normalized.isEmpty()) {
            throw new IllegalStateException("openjiuwen.registry.registration-paths must name exactly one of: "
                    + PUSH + ", " + RECONCILIATION);
        }
        if (normalized.contains(PUSH) && normalized.contains(RECONCILIATION)) {
            throw new IllegalStateException("openjiuwen.registry.registration-paths must not enable both "
                    + PUSH + " and " + RECONCILIATION + " (mutually exclusive paths)");
        }
        if (!normalized.contains(PUSH) && !normalized.contains(RECONCILIATION)) {
            throw new IllegalStateException("openjiuwen.registry.registration-paths contains unknown values "
                    + normalized + "; expected exactly one of: " + PUSH + ", " + RECONCILIATION);
        }
        this.pushEnabled = normalized.contains(PUSH);
    }

    /**
     * Asserts that the agent-initiated registration face (A1~A3) accepts
     * requests under the configured policy.
     *
     * @throws RegistryApiException REGISTRATION_DISABLED when the push path
     *         is disabled (reconciliation mode)
     */
    public void assertPushRegistrationAllowed() {
        if (!pushEnabled) {
            throw RegistryApiException.registrationDisabled(
                    "the push registration path is disabled; this server runs the " + RECONCILIATION
                            + " registration path (FEAT-048 RegistrationPathGuard)");
        }
    }

    /**
     * Reports whether the push registration path accepts requests.
     *
     * @return true when push registration is enabled
     */
    public boolean isPushRegistrationAllowed() {
        return pushEnabled;
    }
}
