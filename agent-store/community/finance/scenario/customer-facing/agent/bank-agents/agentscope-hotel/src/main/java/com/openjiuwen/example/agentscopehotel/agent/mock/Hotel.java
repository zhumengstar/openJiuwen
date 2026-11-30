/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.agentscopehotel.agent.mock;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * Hotel record as stored in <code>mock/hotels.json</code>. Copied verbatim from
 * multi-react-travel-demo/agent-hotel; see that module for the design doc.
 *
 * @since 2026-08-25
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Hotel(
        String hotelId,
        String chineseName,
        int star,
        String brand,
        double lowestPrice,
        double commentScore,
        String district,
        String address,
        List<String> facilityTags,
        List<Room> rooms) {
}
