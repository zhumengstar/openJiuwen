/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.agentscopehotel.agent.mock;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Room offer as it appears in <code>mock/hotels.json</code>. Copied verbatim from
 * multi-react-travel-demo/agent-hotel to keep the AgentScope hotel demo data-compatible
 * with the openJiuwen native hotel agent — the two can be swapped one-for-one.
 *
 * @since 2026-08-25
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Room(
        String roomId,
        String roomName,
        String bedTypeName,
        String area,
        String window,
        @JsonProperty("breakfastIncluded")
        boolean isBreakfastIncluded,
        @JsonProperty("cancellable")
        boolean isCancellable,
        double rmbPrice) {
}
