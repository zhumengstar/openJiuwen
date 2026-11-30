/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.schema.agent;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.openjiuwen.swarm.common.schema.ReqMethod;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Agent request (Gateway → AgentServer).
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.schema.agent.AgentRequest} dataclass.
 * Field names follow the Python snake_case wire form so that Jackson serialization
 * matches Python's {@code dataclasses.asdict}.
 *
 * @since 0.2.0
 */
public class AgentRequest {
    @JsonProperty("request_id")
    private String requestId;
    @JsonProperty("channel_id")
    private String channelId = "";
    @JsonProperty("session_id")
    private String sessionId;
    @JsonProperty("chat_id")
    private String chatId;
    @JsonProperty("req_method")
    private ReqMethod reqMethod;
    private Map<String, Object> params = new LinkedHashMap<>();
    @JsonProperty("is_stream")
    private boolean stream;
    private double timestamp;
    private Map<String, Object> metadata;
    @JsonProperty("enable_memory")
    private Boolean enableMemory;
    @JsonProperty("permission_context")
    private PermissionContext permissionContext;
    @JsonProperty("agent_ref")
    private Object agentRef;
    @JsonProperty("user_id")
    private String userId = "";

    public AgentRequest() {
    }

    public AgentRequest(String requestId) {
        this.requestId = requestId;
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
        this.channelId = channelId == null ? "" : channelId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getChatId() {
        return chatId;
    }

    public void setChatId(String chatId) {
        this.chatId = chatId;
    }

    public ReqMethod getReqMethod() {
        return reqMethod;
    }

    public void setReqMethod(ReqMethod reqMethod) {
        this.reqMethod = reqMethod;
    }

    public Map<String, Object> getParams() {
        return params;
    }

    public void setParams(Map<String, Object> params) {
        this.params = params != null ? params : new LinkedHashMap<>();
    }

    public boolean isStream() {
        return stream;
    }

    public void setStream(boolean stream) {
        this.stream = stream;
    }

    public double getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(double timestamp) {
        this.timestamp = timestamp;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata;
    }

    public Boolean getEnableMemory() {
        return enableMemory;
    }

    public void setEnableMemory(Boolean enableMemory) {
        this.enableMemory = enableMemory;
    }

    public PermissionContext getPermissionContext() {
        return permissionContext;
    }

    public void setPermissionContext(PermissionContext permissionContext) {
        this.permissionContext = permissionContext;
    }

    public Object getAgentRef() {
        return agentRef;
    }

    public void setAgentRef(Object agentRef) {
        this.agentRef = agentRef;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId == null ? "" : userId;
    }
}
