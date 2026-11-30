/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/**
 * Inbound channel metadata payload.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.base.ChannelMetadata} dataclass. Mutable POJO
 * (the Python dataclass is mutable by default).
 *
 * @since 0.2.0
 */
public class ChannelMetadata {

    @JsonProperty("channel_id")
    private String channelId;
    private String source;
    @JsonProperty("user_id")
    private String userId;
    private Map<String, Object> extra;

    public ChannelMetadata() {
    }

    public ChannelMetadata(String channelId, String source) {
        this.channelId = channelId;
        this.source = source;
    }

    public String getChannelId() {
        return channelId;
    }

    public void setChannelId(String channelId) {
        this.channelId = channelId;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public Map<String, Object> getExtra() {
        return extra;
    }

    public void setExtra(Map<String, Object> extra) {
        this.extra = extra;
    }
}
