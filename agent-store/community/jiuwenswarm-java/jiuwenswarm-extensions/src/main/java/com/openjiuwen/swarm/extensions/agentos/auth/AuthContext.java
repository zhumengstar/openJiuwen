/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.auth;

import java.util.Map;

/** Authentication input. Its string form never exposes credentials or headers. */
public record AuthContext(String channelType, Map<String, Object> credentials, Map<String, String> headers,
        String remoteAddress) {
    public AuthContext {
        channelType = channelType == null ? "" : channelType;
        credentials = Map.copyOf(credentials == null ? Map.of() : credentials);
        headers = Map.copyOf(headers == null ? Map.of() : headers);
        remoteAddress = remoteAddress == null ? "" : remoteAddress;
    }

    @Override
    public String toString() {
        return "AuthContext[channelType=" + channelType
                + ", credentials=<redacted>, headers=<redacted>, remoteAddress=" + remoteAddress + "]";
    }
}
