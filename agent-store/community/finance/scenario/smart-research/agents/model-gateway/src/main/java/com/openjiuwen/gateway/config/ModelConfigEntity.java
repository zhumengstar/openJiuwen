/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.config;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.LocalDateTime;

/**
 * 模型配置 Entity（C14 统一 LLM 网关，批次1；M1 自 lead admin/model 迁入 gateway config 域，
 * 仅包名变更逻辑不动）。
 * 
 * <p>对应表 model_config（见 deploy/schema.sql）。apiKey 以 api_key_encrypted 加密存储，
 * 任何出口均需经统一网关鉴权并按最小必要原则返回脱敏值。
 * roles 用 TEXT 存 JSON 数组（MySQL，不用 JSONB）。
 *
 * @since v1.0.0
 */
public class ModelConfigEntity {
    private String id;

    private String name;

    private String provider;

    private String model;

    private String apiBase;

    /** AES 加密后的 apiKey。 */
    private String apiKeyEncrypted;

    private String category = "llm";

    /** JSON 数组 ["credit_analyst"]。 */
    private String roles;

    private boolean isDefault;

    private String status = "active";

    /** 属主用户（M3 用户侧 BYOK）：null=平台模型（管理面建）；非空=用户自建（BYOK）。 */
    private String userId;

    /** 平台模型开放给用户选用（用户面列表可见+可选用，但不可编辑/删除）。 */
    private boolean isUserSelectable = false;

    /**
     * 采样/思考参数 JSON（批1 网关参数方案 §三/§七）：LlmParams.toMap 结构
     * {temperature, top_p, max_tokens, thinking:{mode,effort,budgetTokens}, extra:{...}}。
     * null=未配置走合并链下层（通道默认）；模型级入口，作用于所有走该模型的调用。
     */
    private String params;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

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

    // --- 标准 getter/setter ---
    public String getId() {
        return id;
    }
    public void setId(String id) {
        this.id = id;
    }
    public String getName() {
        return name;
    }
    public void setName(String name) {
        this.name = name;
    }
    public String getProvider() {
        return provider;
    }
    public void setProvider(String provider) {
        this.provider = provider;
    }
    public String getModel() {
        return model;
    }
    public void setModel(String model) {
        this.model = model;
    }
    public String getApiBase() {
        return apiBase;
    }
    public void setApiBase(String apiBase) {
        this.apiBase = apiBase;
    }
    public String getApiKeyEncrypted() {
        return apiKeyEncrypted;
    }
    public void setApiKeyEncrypted(String apiKeyEncrypted) {
        this.apiKeyEncrypted = apiKeyEncrypted;
    }
    public String getCategory() {
        return category;
    }
    public void setCategory(String category) {
        this.category = category;
    }
    public String getRoles() {
        return roles;
    }
    public void setRoles(String roles) {
        this.roles = roles;
    }
    @JsonProperty("isDefault")
    public boolean isDefault() {
        return isDefault;
    }
    @JsonProperty("isDefault")
    public void setDefault(boolean isDefault) {
        this.isDefault = isDefault;
    }
    public String getUserId() {
        return userId;
    }
    public void setUserId(String userId) {
        this.userId = userId;
    }
    @JsonProperty("userSelectable")
    public boolean isUserSelectable() {
        return isUserSelectable;
    }
    @JsonProperty("userSelectable")
    public void setUserSelectable(boolean isUserSelectable) {
        this.isUserSelectable = isUserSelectable;
    }
    public String getStatus() {
        return status;
    }
    public void setStatus(String status) {
        this.status = status;
    }
    public String getParams() {
        return params;
    }
    public void setParams(String params) {
        this.params = params;
    }
}
