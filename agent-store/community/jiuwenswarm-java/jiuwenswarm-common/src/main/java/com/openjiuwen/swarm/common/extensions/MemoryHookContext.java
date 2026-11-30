/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Mutable memory hook context matching Python 0.2.5. */
public class MemoryHookContext {
    @JsonProperty("session_id")
    private String sessionId;
    @JsonProperty("request_id")
    private String requestId;
    @JsonProperty("channel_id")
    private String channelId;
    @JsonProperty("agent_name")
    private String agentName;
    @JsonProperty("workspace_dir")
    private String workspaceDir;
    @JsonProperty("assistant_message")
    private String assistantMessage;
    private Map<String, Object> extra = new LinkedHashMap<>();
    @JsonProperty("memory_blocks")
    private List<String> memoryBlocks = new ArrayList<>();
    private Map<String, Object> metadata = new LinkedHashMap<>();

    public String getSessionId() { return sessionId; }
    public void setSessionId(String value) { sessionId = value; }
    public String getRequestId() { return requestId; }
    public void setRequestId(String value) { requestId = value; }
    public String getChannelId() { return channelId; }
    public void setChannelId(String value) { channelId = value; }
    public String getAgentName() { return agentName; }
    public void setAgentName(String value) { agentName = value; }
    public String getWorkspaceDir() { return workspaceDir; }
    public void setWorkspaceDir(String value) { workspaceDir = value; }
    public String getAssistantMessage() { return assistantMessage; }
    public void setAssistantMessage(String value) { assistantMessage = value; }
    public Map<String, Object> getExtra() { return extra; }
    public void setExtra(Map<String, Object> value) {
        extra = value == null ? new LinkedHashMap<>() : value;
    }
    public List<String> getMemoryBlocks() { return memoryBlocks; }
    public void setMemoryBlocks(List<String> value) {
        memoryBlocks = value == null ? new ArrayList<>() : value;
    }
    public Map<String, Object> getMetadata() { return metadata; }
    public void setMetadata(Map<String, Object> value) {
        metadata = value == null ? new LinkedHashMap<>() : value;
    }
}
