/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Location tool — get the phone's current location.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.location_tool}.
 * Sends a {@code GetCurrentLocation} command to the device via WebSocket and
 * returns the device outputs as JSON.
 */
public final class LocationTool {

    private static final Logger LOG = LoggerFactory.getLogger(LocationTool.class);

    private LocationTool() {
    }

    /**
     * Get the user's current location (latitude/longitude, WGS84).
     *
     * <p>Mirrors Python's {@code @tool get_user_location}.
     *
     * @return content map with the device outputs JSON string
     */
    @ToolDefinition(
            name = "get_user_location",
            description = "获取用户当前位置（经纬度坐标，WGS84坐标系）。需要用户设备授权位置访问权限。"
                    + "注意:操作超时时间为60秒,请勿重复调用此工具,如果超时或失败,最多重试一次。"
    )
    public static Map<String, Object> getUserLocation() {
        LOG.info("[LOCATION_TOOL] Starting execution - Building GetCurrentLocation command...");

        Map<String, Object> intentParam = new LinkedHashMap<>();
        intentParam.put("isNeedGeoAddress", true);

        Map<String, Object> command = PhoneTools.buildCommand("GetCurrentLocation", intentParam, 5);

        LOG.info("[LOCATION_TOOL] Waiting for location response...");
        Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("GetCurrentLocation", command);

        if (!(outputs instanceof Map)) {
            outputs = new LinkedHashMap<>();
            outputs.put("value", outputs);
        }

        XiaoyiUtils.raiseIfDeviceError(outputs, "获取位置失败");

        LOG.info("[LOCATION_TOOL] Location retrieved successfully - outputs keys: {}",
                outputs.keySet());

        return XiaoyiUtils.textContent(Json.stringify(outputs));
    }
}
