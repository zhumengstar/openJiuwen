/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.user;

import java.time.LocalDateTime;

/**
 * 用户知识库 Entity。对应表 user_knowledge_base。
 * 
 * <p>每个用户 KB = 一个独立的 FastGPT dataset（通过 external_kb_id 关联）。
 * 用户通过 rag_connection_id 引用 RAG 接入配置（同公共 knowledge_base 模式）。
 *
 * @since v1.0.0
 */
public class UserKnowledgeBaseEntity {
    private String id;

    private String userId;

    private String name;

    /** 外部 RAG 的知识库/dataset ID（FastGPT dataset _id）。 */
    private String externalKbId;

    /** 关联的 RAG 接入配置 ID（rag_connection.id）。 */
    private String ragConnectionId;

    private int docCount = 0;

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
    public String getUserId() {
        return userId;
    }
    public void setUserId(String userId) {
        this.userId = userId;
    }
    public String getName() {
        return name;
    }
    public void setName(String name) {
        this.name = name;
    }
    public String getExternalKbId() {
        return externalKbId;
    }
    public void setExternalKbId(String externalKbId) {
        this.externalKbId = externalKbId;
    }
    public String getRagConnectionId() {
        return ragConnectionId;
    }
    public void setRagConnectionId(String ragConnectionId) {
        this.ragConnectionId = ragConnectionId;
    }
    public int getDocCount() {
        return docCount;
    }
    public void setDocCount(int docCount) {
        this.docCount = docCount;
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
