/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.model;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Mutable AgentOS agent record mirroring the Python dataclass. */
public class AgentInfo {
    private String userId;
    private String agentType;
    private String agentId;
    private AgentStatus status;
    private String sandboxId;
    private String publicKey;
    private double createdAt;
    private double updatedAt;
    private Map<String, Object> metadata;
    private String error;

    public AgentInfo(String userId, String agentType) {
        this(userId, agentType, UUID.randomUUID().toString().replace("-", ""), AgentStatus.CREATING,
                null, null, now(Clock.systemUTC()), now(Clock.systemUTC()), Map.of(), null);
    }

    public AgentInfo(String userId, String agentType, String agentId, AgentStatus status, String sandboxId,
            String publicKey, double createdAt, double updatedAt, Map<String, Object> metadata, String error) {
        this.userId = userId;
        this.agentType = agentType;
        this.agentId = agentId;
        this.status = status == null ? AgentStatus.CREATING : status;
        this.sandboxId = sandboxId;
        this.publicKey = publicKey;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.metadata = new LinkedHashMap<>(metadata == null ? Map.of() : metadata);
        this.error = error;
    }

    public AgentInfo copy() {
        return new AgentInfo(userId, agentType, agentId, status, sandboxId, publicKey,
                createdAt, updatedAt, metadata, error);
    }

    public static double now(Clock clock) {
        return clock.millis() / 1000.0;
    }

    public String getUserId() { return userId; }
    public void setUserId(String value) { userId = value; }
    public String getAgentType() { return agentType; }
    public void setAgentType(String value) { agentType = value; }
    public String getAgentId() { return agentId; }
    public void setAgentId(String value) { agentId = value; }
    public AgentStatus getStatus() { return status; }
    public void setStatus(AgentStatus value) { status = value; }
    public String getSandboxId() { return sandboxId; }
    public void setSandboxId(String value) { sandboxId = value; }
    public String getPublicKey() { return publicKey; }
    public void setPublicKey(String value) { publicKey = value; }
    public double getCreatedAt() { return createdAt; }
    public void setCreatedAt(double value) { createdAt = value; }
    public double getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(double value) { updatedAt = value; }
    public Map<String, Object> getMetadata() { return metadata; }
    public void setMetadata(Map<String, Object> value) {
        metadata = new LinkedHashMap<>(value == null ? Map.of() : value);
    }
    public String getError() { return error; }
    public void setError(String value) { error = value; }
}
