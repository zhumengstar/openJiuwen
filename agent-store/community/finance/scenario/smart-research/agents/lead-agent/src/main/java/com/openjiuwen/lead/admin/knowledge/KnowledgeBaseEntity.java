/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.knowledge;

import java.time.LocalDateTime;

/**
 * 知识库 Entity（岗位管理/C13 入库）。对应表 knowledge_base。
 * 
 * <p>知识库元数据入库 + 通过 {@code rag_connection_id} 关联 RAG 接入配置。
 * 文档不入库（框架不提供解析，由外部 RAG 产品自管）。
 * roles 用 TEXT 存 JSON 数组（绑岗位，同 mcp_service.roles 模式）。
 * 检索/入库经 KnowledgeRetrieveController 代理调 RagClient（按 rag_connection 的 provider 路由）。
 *
 * @since v1.0.0
 */
public class KnowledgeBaseEntity {
    private String id;

    private String name;

    /** 向量库类型：in_memory / chroma / milvus / elasticsearch（信息性，实际由外部 RAG 管）。 */
    private String storeType = "in_memory";

    /** 文档数（外部 RAG 维护，框架只读展示，默认0）。 */
    private int docCount = 0;

    /** JSON 数组 ["credit_analyst"]，绑岗位（空=所有岗位可用，同 MCP.roles）。 */
    private String roles;

    /** 关联的 RAG 接入配置 ID（rag_connection.id，空=未接入外部 RAG → NoopRagClient fallback）。 */
    private String ragConnectionId;

    /** 外部 RAG 的知识库/dataset ID（rag_connection 指向的 RAG 里的 dataset ID）。 */
    private String externalKbId;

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
    public String getStoreType() {
        return storeType;
    }
    public void setStoreType(String storeType) {
        this.storeType = storeType;
    }
    public int getDocCount() {
        return docCount;
    }
    public void setDocCount(int docCount) {
        this.docCount = docCount;
    }
    public String getRoles() {
        return roles;
    }
    public void setRoles(String roles) {
        this.roles = roles;
    }
    public String getRagConnectionId() {
        return ragConnectionId;
    }
    public void setRagConnectionId(String ragConnectionId) {
        this.ragConnectionId = ragConnectionId;
    }
    public String getExternalKbId() {
        return externalKbId;
    }
    public void setExternalKbId(String externalKbId) {
        this.externalKbId = externalKbId;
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
