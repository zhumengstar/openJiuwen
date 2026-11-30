/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.LinkedHashMap;
import java.util.Map;

/** Mutable context for agent-server chat hooks. */
public class AgentServerChatHookContext {
    @JsonProperty("request_id")
    private String requestId;
    @JsonProperty("channel_id")
    private String channelId;
    @JsonProperty("session_id")
    private String sessionId;
    @JsonProperty("req_method")
    private String reqMethod;
    private Map<String, Object> params = new LinkedHashMap<>();

    public AgentServerChatHookContext() {
    }

    public AgentServerChatHookContext(String requestId, String channelId, String sessionId, String reqMethod,
            Map<String, Object> params) {
        this.requestId = requestId;
        this.channelId = channelId;
        this.sessionId = sessionId;
        this.reqMethod = reqMethod;
        setParams(params);
    }

    public String getRequestId() { return requestId; }
    public void setRequestId(String value) { requestId = value; }
    public String getChannelId() { return channelId; }
    public void setChannelId(String value) { channelId = value; }
    public String getSessionId() { return sessionId; }
    public void setSessionId(String value) { sessionId = value; }
    public String getReqMethod() { return reqMethod; }
    public void setReqMethod(String value) { reqMethod = value; }
    public Map<String, Object> getParams() { return params; }
    public void setParams(Map<String, Object> value) {
        params = value == null ? new LinkedHashMap<>() : value;
    }
}
