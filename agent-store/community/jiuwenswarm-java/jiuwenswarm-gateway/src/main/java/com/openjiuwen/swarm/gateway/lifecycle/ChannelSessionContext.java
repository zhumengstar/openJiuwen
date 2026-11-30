/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.lifecycle;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;

/** Safe, transport-neutral connection context exposed to gateway extensions. */
public final class ChannelSessionContext {
    private final String channelId;
    private final String path;
    private final String connectionId;
    private final String remoteAddress;
    private final Map<String, String> headers;
    private final BiConsumer<Integer, String> closeAction;
    private volatile String userId;

    public ChannelSessionContext(String channelId, String path, String remoteAddress,
            Map<String, String> headers, String unverifiedUserId,
            BiConsumer<Integer, String> closeAction) {
        this.channelId = Objects.requireNonNullElse(channelId, "");
        this.path = Objects.requireNonNullElse(path, "");
        this.connectionId = UUID.randomUUID().toString();
        this.remoteAddress = Objects.requireNonNullElse(remoteAddress, "");
        Map<String, String> normalized = new LinkedHashMap<>();
        if (headers != null) {
            headers.forEach((key, value) -> {
                if (key != null && value != null) {
                    normalized.put(key.toLowerCase(Locale.ROOT), value);
                }
            });
        }
        this.headers = Collections.unmodifiableMap(normalized);
        this.userId = Objects.requireNonNullElse(unverifiedUserId, "");
        this.closeAction = closeAction == null ? (code, reason) -> { } : closeAction;
    }

    public String channelId() { return channelId; }
    public String path() { return path; }
    public String connectionId() { return connectionId; }
    public String remoteAddress() { return remoteAddress; }
    public Map<String, String> headers() { return headers; }
    public String userId() { return userId; }
    public String header(String name) {
        return name == null ? "" : headers.getOrDefault(name.toLowerCase(Locale.ROOT), "");
    }

    /** Set the identity established by a trusted authenticator. */
    public void authenticateAs(String authenticatedUserId) {
        String value = Objects.requireNonNullElse(authenticatedUserId, "").strip();
        if (value.isEmpty()) throw new IllegalArgumentException("authenticated user id cannot be blank");
        this.userId = value;
    }

    public void close(int statusCode, String reason) {
        closeAction.accept(statusCode, Objects.requireNonNullElse(reason, ""));
    }

    @Override
    public String toString() {
        return "ChannelSessionContext[channelId=" + channelId + ", connectionId=" + connectionId
                + ", userId=" + userId + ", remoteAddress=" + remoteAddress + ", headers=<redacted>]";
    }
}
