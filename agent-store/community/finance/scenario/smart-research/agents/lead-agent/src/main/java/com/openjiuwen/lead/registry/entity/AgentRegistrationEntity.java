/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.registry.entity;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * Agent 注册 Entity（批次A 入库）。对应表 agents。
 * 
 * <p>简化方案：intents/tags/requiredTools/skills 用 TEXT 存 JSON 进主表
 * （和 ModelConfigEntity.roles 一致），不建子表 Entity。
 * 内存 L1（RegistryService.ConcurrentMap）+ 库 L2（本 Entity）双写。
 *
 * @since v1.0.0
 */
public class AgentRegistrationEntity implements Serializable {
    private static final long serialVersionUID = 1L;

    private String agentId;

    private String displayName;

    private String role;

    private String version;

    private String endpoint;

    private String status = "online";

    private int trafficWeight = 100;

    private String canaryTag;

    private double loadRatio;

    private long avgLatencyMs;

    private long totalCalls;

    private long successCalls;

    private String tenantId = "default";

    /** JSON 数组 ["credit_report"] */
    private String intents;

    /** JSON 数组 ["信贷","尽调"] */
    private String tags;

    /** JSON 数组 ["生成信贷报告","分析财务指标"] */
    private String capabilities;

    /** JSON 数组，示例 ["DEMO_DATA_SOURCE_A","DEMO_DATA_SOURCE_B"] */
    private String dataSources;

    /** Agent 描述 */
    private String description;

    /** lead-agent 签发的 per-agent secret（注册时生成，子智能体后续请求带 X-Agent-Secret 校验）。
     *  明文存（DB 由 .env 保护），ddl-auto:update 自动加列，老数据 NULL。 */
    private String agentSecret;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    // --- getter/setter ---
    public String getAgentId() {
        return agentId;
    }
    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }
    public String getDisplayName() {
        return displayName;
    }
    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }
    public String getRole() {
        return role;
    }
    public void setRole(String role) {
        this.role = role;
    }
    public String getVersion() {
        return version;
    }
    public void setVersion(String version) {
        this.version = version;
    }
    public String getEndpoint() {
        return endpoint;
    }
    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }
    public String getStatus() {
        return status;
    }
    public void setStatus(String status) {
        this.status = status;
    }
    public int getTrafficWeight() {
        return trafficWeight;
    }
    public void setTrafficWeight(int trafficWeight) {
        this.trafficWeight = trafficWeight;
    }
    public String getCanaryTag() {
        return canaryTag;
    }
    public void setCanaryTag(String canaryTag) {
        this.canaryTag = canaryTag;
    }
    public double getLoadRatio() {
        return loadRatio;
    }
    public void setLoadRatio(double loadRatio) {
        this.loadRatio = loadRatio;
    }
    public long getAvgLatencyMs() {
        return avgLatencyMs;
    }
    public void setAvgLatencyMs(long avgLatencyMs) {
        this.avgLatencyMs = avgLatencyMs;
    }
    public long getTotalCalls() {
        return totalCalls;
    }
    public void setTotalCalls(long totalCalls) {
        this.totalCalls = totalCalls;
    }
    public long getSuccessCalls() {
        return successCalls;
    }
    public void setSuccessCalls(long successCalls) {
        this.successCalls = successCalls;
    }
    public String getTenantId() {
        return tenantId;
    }
    public void setTenantId(String tenantId) {
        this.tenantId = tenantId;
    }
    public String getIntents() {
        return intents;
    }
    public void setIntents(String intents) {
        this.intents = intents;
    }
    public String getTags() {
        return tags;
    }
    public void setTags(String tags) {
        this.tags = tags;
    }
    public String getCapabilities() {
        return capabilities;
    }
    public void setCapabilities(String capabilities) {
        this.capabilities = capabilities;
    }
    public String getDataSources() {
        return dataSources;
    }
    public void setDataSources(String dataSources) {
        this.dataSources = dataSources;
    }
    public String getDescription() {
        return description;
    }
    public void setDescription(String description) {
        this.description = description;
    }
    public String getAgentSecret() {
        return agentSecret;
    }
    public void setAgentSecret(String agentSecret) {
        this.agentSecret = agentSecret;
    }
    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }
    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
