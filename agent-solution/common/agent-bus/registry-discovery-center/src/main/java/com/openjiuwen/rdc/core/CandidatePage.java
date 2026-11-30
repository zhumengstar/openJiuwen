/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import java.util.List;

/**
 * D1 answer envelope (FEAT-048 L2 §2.1). The three contract states are
 * distinguishable: 404 (agent card absent), 200 with empty instances
 * (upgrade window — card present, zero live instances), 200 with candidates.
 *
 * @param agentId the queried agent identifier
 * @param instances the live candidates; empty means the upgrade window
 * @since 0.1.0 (2026)
 */
public record CandidatePage(String agentId, List<CandidateEntry> instances) {

    /**
     * Creates the page with a defensively copied instance list.
     *
     * @param agentId the queried agent identifier
     * @param instances the live candidates
     */
    public CandidatePage {
        instances = instances == null ? List.of() : List.copyOf(instances);
    }
}
