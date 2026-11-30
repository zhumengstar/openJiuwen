/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.multiagent;

/**
 * Member ids of the travel-assistant group — shared by the controller member, the child agents
 * and the handoff frames' {@code target_agent} payloads.
 *
 * @since 0.1.1
 */
public final class TravelAgentIds {
    /** member id of the main controller agent (LLM 意图识别 → 工作流 / 子 Agent 转交). */
    public static final String MAIN_ID = "travel-main";

    /** member id of the flight-query child agent (机票查询). */
    public static final String FLIGHT_QUERY_ID = "flight-query";

    /** member id of the trip-change child agent (退改签). */
    public static final String TRIP_CHANGE_ID = "trip-change";

    private TravelAgentIds() {
    }
}
