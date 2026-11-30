/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.schema.agent;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Agent response chunk (AgentServer → Gateway, streaming).
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.schema.agent.AgentResponseChunk} dataclass.
 * Field names follow the Python snake_case wire form so that Jackson serialization
 * (e.g. {@code WireCodec.asDict}) matches Python's {@code dataclasses.asdict}.
 *
 * @since 0.2.0
 */
public class AgentResponseChunk {
    @JsonProperty("request_id")
    private String requestId;
    @JsonProperty("channel_id")
    private String channelId;
    private Map<String, Object> payload;
    @JsonProperty("is_complete")
    private boolean complete;
    @JsonProperty("agent_ref")
    private Object agentRef;
    private Map<String, Object> metadata = new LinkedHashMap<>();

    public AgentResponseChunk() {
    }

    public AgentResponseChunk(String requestId, String channelId) {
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

    public Map<String, Object> getPayload() {
        return payload;
    }

    public void setPayload(Map<String, Object> payload) {
        this.payload = payload;
    }

    public boolean isComplete() {
        return complete;
    }

    public void setComplete(boolean complete) {
        this.complete = complete;
    }

    public Object getAgentRef() {
        return agentRef;
    }

    public void setAgentRef(Object agentRef) {
        this.agentRef = agentRef;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata != null ? metadata : new LinkedHashMap<>();
    }
}
