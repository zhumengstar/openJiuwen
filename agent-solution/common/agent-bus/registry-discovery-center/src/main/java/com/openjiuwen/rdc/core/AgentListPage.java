/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import java.util.List;

/**
 * D3 answer page (FEAT-048 L2 §2.1): one chunk of the tenant's registered
 * agents with their cards; the token is passed through verbatim until it
 * comes back null or blank.
 *
 * @param agents the listed agents of this page
 * @param continuationToken the token for the next page, null when exhausted
 * @since 0.1.0 (2026)
 */
public record AgentListPage(List<AgentListItem> agents, String continuationToken) {

    /**
     * Creates the page with a defensively copied agent list.
     *
     * @param agents the listed agents of this page
     * @param continuationToken the token for the next page, null when exhausted
     */
    public AgentListPage {
        agents = agents == null ? List.of() : List.copyOf(agents);
    }
}
