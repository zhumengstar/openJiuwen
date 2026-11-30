/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.protocol.acp;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Configuration for the ACP (Agent Client Protocol) stdio channel.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.protocol.acp.acp_connect.AcpChannelConfig} dataclass.
 * Mutable POJO (the Python dataclass is mutable by default).
 *
 * @since 0.2.0
 */
public class AcpChannelConfig {

    private boolean enabled = true;
    private String channelId = "acp";
    private String defaultSessionId = "acp_cli_session";
    private Map<String, Object> metadata = new LinkedHashMap<>();

    public AcpChannelConfig() {
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public String getChannelId() { return channelId; }
    public void setChannelId(String channelId) { this.channelId = channelId; }

    public String getDefaultSessionId() { return defaultSessionId; }
    public void setDefaultSessionId(String defaultSessionId) { this.defaultSessionId = defaultSessionId; }

    public Map<String, Object> getMetadata() { return metadata; }
    public void setMetadata(Map<String, Object> metadata) { this.metadata = metadata; }
}
