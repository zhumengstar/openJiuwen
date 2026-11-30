/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Gateway server configuration (mirrors Python {@code GatewayServerConfig}).
 *
 * @since 0.2.0
 */
public class GatewayServerConfig {

    private boolean enabled = true;
    private String host = "127.0.0.1";
    private int port = 19002;
    private final Map<String, RouteConfig> routes = new LinkedHashMap<>();
    private String path;
    private String channelId;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getHost() { return host; }
    public void setHost(String host) { this.host = host; }
    public int getPort() { return port; }
    public void setPort(int port) { this.port = port; }
    public Map<String, RouteConfig> getRoutes() { return routes; }
    public String getPath() { return path; }
    public void setPath(String path) { this.path = path; }
    public String getChannelId() { return channelId; }
    public void setChannelId(String channelId) { this.channelId = channelId; }

    /**
     * Post-init: if no routes and path/channelId are set, create a default route.
     */
    public void postInit() {
        if (!routes.isEmpty()) {
            return;
        }
        String p = path == null ? "" : path.strip();
        String cid = channelId == null ? "" : channelId.strip();
        if (!p.isEmpty() && !cid.isEmpty()) {
            routes.put(p, new RouteConfig(p, cid));
        }
    }
}
