/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.knowledge;

import java.time.LocalDateTime;

/**
 * RAG 接入配置 Entity（独立实体，可复用）。对应表 rag_connection。
 * 
 * <p>把"RAG 提供方 + url + apikey"从 knowledge_base 行抽出来成独立配置：测试通过后保存，
 * "添加知识库"时选接入配置 → 拉外部 dataset 列表 → 选 externalKbId。
 * knowledge_base 通过 rag_connection_id 引用本表。apiKey AES 加密存储、脱敏返回（同 mcp headers 模式）。
 *
 * @since v1.0.0
 */
public class RagConnectionEntity {
    private String id;

    private String name;

    /** RAG 产品类型：fastgpt / ragflow / none。 */
    private String provider = "none";

    /** 外部 RAG API 地址，如 __RAG_BASE_URL__。 */
    private String apiBase;

    /** 外部 RAG API Key（AES 加密存储）。 */
    private String apiKey;

    private String status = "active";

    private String description;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    // --- getter/setter ---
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
    public String getApiBase() {
        return apiBase;
    }
    public void setApiBase(String apiBase) {
        this.apiBase = apiBase;
    }
    public String getApiKey() {
        return apiKey;
    }
    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }
    public String getStatus() {
        return status;
    }
    public void setStatus(String status) {
        this.status = status;
    }
    public String getDescription() {
        return description;
    }
    public void setDescription(String description) {
        this.description = description;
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
