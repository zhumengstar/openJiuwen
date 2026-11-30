/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.e2a;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link AgentCompat} timestamp parsing, focusing on sub-second
 * precision (regression for the {@code toEpochMilli()/1000.0} fix).
 *
 * @since 0.2.0
 */
class AgentCompatTest {

    @Test
    void e2aTimestampToFloat_preservesSubSecondPrecision() {
        String ts = "2026-08-24T12:34:56.789Z";
        double f = AgentCompat.e2aTimestampToFloat(ts);
        // Sub-second part .789 must survive (was truncated to .0 before the fix).
        double frac = f - Math.floor(f);
        assertTrue(frac > 0.7 && frac < 0.8,
                "fractional part should be ~0.789 but was " + frac);
    }

    @Test
    void e2aTimestampToFloat_wholeSecondTimestampHasZeroFraction() {
        String ts = "2026-01-01T00:00:00Z";
        double f = AgentCompat.e2aTimestampToFloat(ts);
        assertEquals(0.0, f - Math.floor(f), 1e-9);
    }

    @Test
    void e2aTimestampToFloat_offsetFormParsed() {
        // +00:00 form (non-Z) should also parse.
        String ts = "2026-01-01T00:00:00.500+00:00";
        double f = AgentCompat.e2aTimestampToFloat(ts);
        double frac = f - Math.floor(f);
        assertTrue(Math.abs(frac - 0.5) < 0.01, "expected ~0.5, got " + frac);
    }

    @Test
    void e2aTimestampToFloat_nullOrEmptyReturnsZero() {
        assertEquals(0.0, AgentCompat.e2aTimestampToFloat(null));
        assertEquals(0.0, AgentCompat.e2aTimestampToFloat(""));
    }

    @Test
    void e2aTimestampToFloat_invalidReturnsZero() {
        assertEquals(0.0, AgentCompat.e2aTimestampToFloat("not-a-timestamp"));
    }

    @Test
    void e2aTimestampToFloat_monotonicForIncreasingTimestamps() {
        double a = AgentCompat.e2aTimestampToFloat("2026-01-01T00:00:00.100Z");
        double b = AgentCompat.e2aTimestampToFloat("2026-01-01T00:00:00.200Z");
        assertTrue(b > a);
        assertTrue(b - a > 0.05, "diff should be ~0.1s but was " + (b - a));
    }
}
