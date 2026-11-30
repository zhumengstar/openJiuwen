/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.schema.agent;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/**
 * Agent response (AgentServer → Gateway, non-streaming complete response).
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.schema.agent.AgentResponse} dataclass.
 * Field names follow the Python snake_case wire form so that Jackson serialization
 * (e.g. {@code WireCodec.asDict}) matches Python's {@code dataclasses.asdict}.
 *
 * @since 0.2.0
 */
public class AgentResponse {
    @JsonProperty("request_id")
    private String requestId;
    @JsonProperty("channel_id")
    private String channelId;
    private boolean ok = true;
    private Map<String, Object> payload;
    private Map<String, Object> metadata;
    @JsonProperty("agent_ref")
    private Object agentRef;

    public AgentResponse() {
    }

    public AgentResponse(String requestId, String channelId) {
        this.requestId = requestId;
        this.channelId = channelId;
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

    public boolean isOk() {
        return ok;
    }

    public void setOk(boolean ok) {
        this.ok = ok;
    }

    public Map<String, Object> getPayload() {
        return payload;
    }

    public void setPayload(Map<String, Object> payload) {
        this.payload = payload;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata;
    }

    public Object getAgentRef() {
        return agentRef;
    }

    public void setAgentRef(Object agentRef) {
        this.agentRef = agentRef;
    }
}
