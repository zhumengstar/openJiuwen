/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import java.util.regex.Pattern;

/**
 * agentId naming gate for the nacos backend (moved up from
 * agent-registry-nacos): Nacos 3.x indexes SERVICE agents by
 * {@code AgentCard.name}, so the unified face's agentId must satisfy the
 * same storage-key constraints.
 *
 * @since 0.1.0 (2026)
 */
public final class AgentIdNaming {
    private static final int MAX_LEN = 64;

    private static final Pattern PRINTABLE_ASCII = Pattern.compile("^[\\x20-\\x7E]+$");

    private AgentIdNaming() {
        throw new AssertionError("utility class");
    }

    /**
     * Validates agentId length and printable ASCII pattern.
     *
     * @param agentId candidate
     * @throws IllegalArgumentException when invalid
     */
    public static void requireValid(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("agentId is required");
        }
        if (agentId.length() > MAX_LEN) {
            throw new IllegalArgumentException("agentId length must be <= " + MAX_LEN);
        }
        if (!PRINTABLE_ASCII.matcher(agentId).matches()) {
            throw new IllegalArgumentException("agentId must match printable ASCII [\\x20-\\x7E]+");
        }
    }
}
