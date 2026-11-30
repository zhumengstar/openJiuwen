/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.ext.skillhub.SkillHubErrorCategory;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

/**
 * Hub failure cooldown starts at the design floor, grows exponentially and stops at five minutes.
 *
 * @since 2026-10-28
 */
class HubRequestBackoffTest {
    @Test
    void failureCooldownStartsAtThirtySecondsAndCapsAtFiveMinutes() {
        var backoff = new HubRequestBackoff(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        List<Long> expected = List.of(30L, 60L, 120L, 240L, 300L, 300L);

        for (long seconds : expected) {
            backoff.onFailure(new SkillHubException(SkillHubErrorCategory.CONNECT_FAILED, "hub failed"));

            assertThat(backoff.retryAfterSeconds()).isEqualTo(seconds);
        }
    }
}