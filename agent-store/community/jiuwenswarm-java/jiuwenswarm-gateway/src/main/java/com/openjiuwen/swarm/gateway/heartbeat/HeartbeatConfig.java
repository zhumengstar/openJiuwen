/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.heartbeat;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/**
 * Configuration for {@link GatewayHeartbeatService}.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.heartbeat.heartbeat.HeartbeatConfig} dataclass. Mutable POJO
 * (the Python dataclass is mutable by default).
 *
 * @since 0.2.0
 */
public class HeartbeatConfig {

    @JsonProperty("interval_seconds")
    private double intervalSeconds;
    @JsonProperty("timeout_seconds")
    private Double timeoutSeconds;
    @JsonProperty("channel_id")
    private String channelId = HeartbeatConfig.HEARTBEAT_CHANNEL_ID;
    @JsonProperty("relay_channel_id")
    private String relayChannelId;
    @JsonProperty("active_hours")
    private Map<String, String> activeHours;

    /** Default heartbeat channel id (mirrors Python {@code HEARTBEAT_CHANNEL_ID = "__heartbeat__"}). */
    public static final String HEARTBEAT_CHANNEL_ID = "__heartbeat__";

    /** Heartbeat success sentinel (mirrors Python {@code HEARTBEAT_OK = "HEARTBEAT_OK"}). */
    public static final String HEARTBEAT_OK = "HEARTBEAT_OK";

    /** Heartbeat prompt text (mirrors Python {@code HEARTBEAT_PROMPT}). */
    public static final String HEARTBEAT_PROMPT = "如果你的workspace目录存在HEARTBEAT.md文件, 读取文件内容并且根据文件内容执行任务. "
            + "如果没有HEARTBEAT.md文件, 仅回复HEARTBEAT_OK";

    public HeartbeatConfig() {
    }

    /**
     * Required-fields constructor.
     *
     * @param intervalSeconds interval in seconds
     * @since 0.2.0
     */
    public HeartbeatConfig(double intervalSeconds) {
        this.intervalSeconds = intervalSeconds;
    }

    /**
     * All-fields constructor.
     *
     * @param intervalSeconds interval in seconds
     * @param timeoutSeconds timeout in seconds (nullable disables)
     * @param channelId heartbeat channel id
     * @param relayChannelId relay channel id (nullable disables relay)
     * @param activeHours active-hours window (nullable → always active)
     * @since 0.2.0
     */
    public HeartbeatConfig(double intervalSeconds, Double timeoutSeconds, String channelId, String relayChannelId,
            Map<String, String> activeHours) {
        this.intervalSeconds = intervalSeconds;
        this.timeoutSeconds = timeoutSeconds;
        this.channelId = channelId != null ? channelId : HEARTBEAT_CHANNEL_ID;
        this.relayChannelId = relayChannelId;
        this.activeHours = activeHours;
    }

    public double getIntervalSeconds() {
        return intervalSeconds;
    }

    public void setIntervalSeconds(double intervalSeconds) {
        this.intervalSeconds = intervalSeconds;
    }

    public Double getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(Double timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public String getChannelId() {
        return channelId;
    }

    public void setChannelId(String channelId) {
        this.channelId = channelId;
    }

    public String getRelayChannelId() {
        return relayChannelId;
    }

    public void setRelayChannelId(String relayChannelId) {
        this.relayChannelId = relayChannelId;
    }

    public Map<String, String> getActiveHours() {
        return activeHours;
    }

    public void setActiveHours(Map<String, String> activeHours) {
        this.activeHours = activeHours;
    }
}
