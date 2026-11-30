/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.extensions.agentos.auth;

import java.util.Map;

/**
 * Authentication context (mirrors Python {@code AuthContext}).
 *
 * @since 0.2.0
 */
public class AuthContext {

    private String channelType = "";
    private Map<String, Object> credentials;
    private Map<String, Object> headers;
    private String remoteAddr = "";

    public AuthContext() {
    }

    public AuthContext(String channelType, Map<String, Object> credentials,
                       Map<String, Object> headers, String remoteAddr) {
        this.channelType = channelType;
        this.credentials = credentials;
        this.headers = headers;
        this.remoteAddr = remoteAddr;
    }

    public String getChannelType() { return channelType; }
    public void setChannelType(String channelType) { this.channelType = channelType; }
    public Map<String, Object> getCredentials() { return credentials; }
    public void setCredentials(Map<String, Object> credentials) { this.credentials = credentials; }
    public Map<String, Object> getHeaders() { return headers; }
    public void setHeaders(Map<String, Object> headers) { this.headers = headers; }
    public String getRemoteAddr() { return remoteAddr; }
    public void setRemoteAddr(String remoteAddr) { this.remoteAddr = remoteAddr; }

    @Override
    public String toString() {
        return "AuthContext(channelType=" + channelType
                + ", credentials=<redacted>, headers=<redacted>, remoteAddr=" + remoteAddr + ")";
    }
}
