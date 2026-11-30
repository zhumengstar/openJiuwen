/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.extensions;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Hook context constructed by the gateway and passed into {@link ExtensionRegistry#trigger(String, Object)}.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.extensions.hooks_context.GatewayChatHookContext} dataclass. Mutable POJO
 * (mirrors the Python dataclass, which is mutable by default). Field names follow the Python snake_case wire form
 * via {@link JsonProperty}.
 *
 * @since 0.2.0
 */
public class GatewayChatHookContext {

    @JsonProperty("request_id")
    private String requestId;
    @JsonProperty("channel_id")
    private String channelId;
    @JsonProperty("session_id")
    private String sessionId;
    @JsonProperty("req_method")
    private String reqMethod;
    private Map<String, Object> params = new LinkedHashMap<>();

    /**
     * No-arg constructor (for Jackson + mirroring dataclass defaults).
     *
     * @since 0.2.0
     */
    public GatewayChatHookContext() {
    }

    /**
     * All-fields constructor (mirrors the gateway's sole construction site).
     *
     * @param requestId request id
     * @param channelId channel id
     * @param sessionId session id (nullable)
     * @param reqMethod req method value (nullable)
     * @param params params (nullable → empty map)
     * @since 0.2.0
     */
    public GatewayChatHookContext(String requestId, String channelId, String sessionId, String reqMethod,
            Map<String, Object> params) {
        this.requestId = Objects.requireNonNull(requestId, "request_id");
        this.channelId = Objects.requireNonNull(channelId, "channel_id");
        this.sessionId = sessionId;
        this.reqMethod = reqMethod;
        this.params = params != null ? params : new LinkedHashMap<>();
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public String getChannelId() {
        return channelId;
    }

    public void setChannelId(String channelId) {
        this.channelId = channelId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getReqMethod() {
        return reqMethod;
    }

    public void setReqMethod(String reqMethod) {
        this.reqMethod = reqMethod;
    }

    public Map<String, Object> getParams() {
        return params;
    }

    public void setParams(Map<String, Object> params) {
        this.params = params;
    }
}
