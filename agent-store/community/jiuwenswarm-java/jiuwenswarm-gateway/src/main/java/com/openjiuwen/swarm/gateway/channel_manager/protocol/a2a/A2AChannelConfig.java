/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.protocol.a2a;

/**
 * Configuration for the A2A (Agent-to-Agent) protocol channel.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.protocol.a2a.a2a_connect.A2AChannelConfig} dataclass.
 * Mutable POJO (the Python dataclass is mutable by default).
 *
 * @since 0.2.0
 */
public class A2AChannelConfig {

    private boolean enabled = false;
    private String host = "127.0.0.1";
    private int port = 19100;
    private String rpcPath = "/a2a";
    private String cardPath = "/.well-known/agent-card.json";
    private String extendedCardPath = "/agent/authenticatedExtendedCard";
    private String protocolVersion = "1.0.0";
    private String channelId = "a2a";
    private String appName = "JiuwenClaw Gateway A2A Server";
    private String appDescription = "A2A ingress for JiuwenClaw Gateway";
    private String appVersion = "0.1.0";

    public A2AChannelConfig() {
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public String getHost() { return host; }
    public void setHost(String host) { this.host = host; }

    public int getPort() { return port; }
    public void setPort(int port) { this.port = port; }

    public String getRpcPath() { return rpcPath; }
    public void setRpcPath(String rpcPath) { this.rpcPath = rpcPath; }

    public String getCardPath() { return cardPath; }
    public void setCardPath(String cardPath) { this.cardPath = cardPath; }

    public String getExtendedCardPath() { return extendedCardPath; }
    public void setExtendedCardPath(String extendedCardPath) { this.extendedCardPath = extendedCardPath; }

    public String getProtocolVersion() { return protocolVersion; }
    public void setProtocolVersion(String protocolVersion) { this.protocolVersion = protocolVersion; }

    public String getChannelId() { return channelId; }
    public void setChannelId(String channelId) { this.channelId = channelId; }

    public String getAppName() { return appName; }
    public void setAppName(String appName) { this.appName = appName; }

    public String getAppDescription() { return appDescription; }
    public void setAppDescription(String appDescription) { this.appDescription = appDescription; }

    public String getAppVersion() { return appVersion; }
    public void setAppVersion(String appVersion) { this.appVersion = appVersion; }
}
