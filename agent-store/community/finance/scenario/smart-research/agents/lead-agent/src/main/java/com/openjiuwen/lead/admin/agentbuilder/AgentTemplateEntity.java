/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.agentbuilder;

import java.time.LocalDateTime;

/**
 * Agent 模板实体 —— 存储「已发布框架构建子智能体」的 agent-def.json 快照，供导入/导出与创建时选用。
 * 对应 agent_templates 表，管理面用。
 * 
 * <p>与 {@link AgentDefinitionEntity}（智能体本身）解耦：模板是快照，源智能体删除/重发布不影响模板；
 * 一个子智能体（agentId）只保留一条模板记录（UNIQUE），重复标记/导入覆盖为最新（仅取最新一次版本）。
 *
 * @since v1.0.0
 */
public class AgentTemplateEntity {
    private String id;

    /** 去重键：标记时=源 agentId，导入时=文件内 def.agentId。一个子智能体一份模板。 */
    private String agentId;

    private String templateName;

    /** agent-def.json 快照（已剥离 model.apiKey/apiBase）。 */
    private String definitionJson;

    /** 标记来源（agent_definitions.id）；导入为 null。 */
    private String sourceDefinitionId;

    /** 模板版本：每次覆盖自增，标记/导入同源仅取最新。 */
    private Integer version = 1;

    private String createdBy;

    private LocalDateTime createdAt = LocalDateTime.now();

    private LocalDateTime updatedAt = LocalDateTime.now();

    public AgentTemplateEntity() {}

    public String getId() {
        return id;
    }
    public void setId(String id) {
        this.id = id;
    }
    public String getAgentId() {
        return agentId;
    }
    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }
    public String getTemplateName() {
        return templateName;
    }
    public void setTemplateName(String templateName) {
        this.templateName = templateName;
    }
    public String getDefinitionJson() {
        return definitionJson;
    }
    public void setDefinitionJson(String definitionJson) {
        this.definitionJson = definitionJson;
    }
    public String getSourceDefinitionId() {
        return sourceDefinitionId;
    }
    public void setSourceDefinitionId(String sourceDefinitionId) {
        this.sourceDefinitionId = sourceDefinitionId;
    }
    public Integer getVersion() {
        return version;
    }
    public void setVersion(Integer version) {
        this.version = version;
    }
    public String getCreatedBy() {
        return createdBy;
    }
    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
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
