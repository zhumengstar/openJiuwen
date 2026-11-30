/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * One cooldown shared by startup, polling, recovery and management requests.
 *
 * @since 2026-10-23
 */
public final class HubRequestBackoff {
    private final Clock clock;
    private Instant nextAllowed = Instant.EPOCH;
    private int failures;

    public HubRequestBackoff() {
        this(Clock.systemUTC());
    }

    public HubRequestBackoff(Clock clock) {
        this.clock = clock;
    }

    public synchronized Instant nextAllowedAt() {
        return nextAllowed;
    }

    /**
     * Returns how long callers should wait before the next hub request.
     *
     * @return remaining cooldown in seconds, 0 when requests are allowed
     */
    public synchronized long retryAfterSeconds() {
        return Math.max(0, (Duration.between(clock.instant(), nextAllowed).toMillis() + 999) / 1000);
    }

    /**
     * Extends the cooldown after a hub failure, honouring a server supplied retry-after.
     *
     * @param failure hub failure carrying the error category and optional retry hint
     */
    public synchronized void onFailure(SkillHubException failure) {
        failures = Math.min(10, failures + 1);
        Duration delay = Duration.ofSeconds(Math.min(300, 30L << (failures - 1)));
        if (failure.retryAfter() != null && failure.retryAfter().compareTo(delay) > 0) {
            delay = failure.retryAfter();
        }
        Instant proposed = clock.instant().plus(delay);
        if (proposed.isAfter(nextAllowed)) {
            nextAllowed = proposed;
        }
    }

    public synchronized void onSuccess() {
        failures = 0;
        nextAllowed = Instant.EPOCH;
    }
}
