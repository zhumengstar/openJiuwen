/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.registry.entity;

import java.io.Serializable;
import java.util.Objects;

/**
 * Agent 注册复合主键（agentId + endpoint）。
 * <p>支持同 agentId 多端点（多副本/多实例水平扩展）——DB 主键为 agent_id+endpoint 联合，
 * 与内存 L1 的 entryKey(agentId|endpoint) 语义对齐。
 * <p>去 JPA 后不再需要 {@code @IdClass} 的「Serializable + 无参构造 + equals/hashCode」三件套，
 * 但仍保留：Serializable（兼容既有序列化面）、equals/hashCode（作 Map 键用）。
 *
 * @since v1.0.0
 */
public class AgentPk implements Serializable {
    private static final long serialVersionUID = 1L;

    private String agentId;
    private String endpoint;

    public AgentPk() { }

    public AgentPk(String agentId, String endpoint) {
        this.agentId = agentId;
        this.endpoint = endpoint;
    }

    public String getAgentId() {
        return agentId;
    }

    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof AgentPk pk)) {
            return false;
        }
        return Objects.equals(agentId, pk.agentId) && Objects.equals(endpoint, pk.endpoint);
    }

    @Override
    public int hashCode() {
        return Objects.hash(agentId, endpoint);
    }
}
