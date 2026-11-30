/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.web;

import java.util.ArrayList;
import java.util.List;

/**
 * Configuration for {@link WebChannel}.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.web.web_connect.WebChannelConfig} dataclass.
 * Mutable POJO (mirrors the Python dataclass, which is mutable by default).
 *
 * @since 0.2.0
 */
public class WebChannelConfig {

    private boolean enabled = false;
    private String host = "127.0.0.1";
    private int port = 18999;
    private String path = "/ws";
    private List<String> allowFrom = new ArrayList<>();
    private long sendTimeoutMillis = 10_000;

    public long getSendTimeoutMillis() {
        return sendTimeoutMillis;
    }

    public void setSendTimeoutMillis(long value) {
        if (value < 1 || value > 120_000) throw new IllegalArgumentException("Invalid WebSocket send timeout");
        sendTimeoutMillis = value;
    }

    /**
     * Optional filesystem directory of static web assets (the built frontend,
     * e.g. a {@code dist/} folder). When set and non-null, the WebChannel's
     * Jetty server serves these files on all paths other than the WebSocket
     * path — letting a packaged desktop shell load {@code http://host:port/}
     * directly. Null (default) keeps the previous WebSocket-only behavior.
     *
     * @since 0.2.5
     */
    private String staticDir;

    public WebChannelConfig() {
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public List<String> getAllowFrom() {
        return allowFrom;
    }

    public void setAllowFrom(List<String> allowFrom) {
        this.allowFrom = allowFrom == null ? new ArrayList<>() : allowFrom;
    }

    public String getStaticDir() {
        return staticDir;
    }

    public void setStaticDir(String staticDir) {
        this.staticDir = staticDir;
    }
}
