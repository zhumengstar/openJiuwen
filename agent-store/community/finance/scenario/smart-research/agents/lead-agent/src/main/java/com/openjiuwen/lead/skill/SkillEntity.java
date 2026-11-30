/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.skill;

import java.time.LocalDateTime;

/**
 * Skill Entity（批次C 入库）。对应表 skill。
 * 文件存 MinIO（file_path=minio://skills/{name}.zip），元数据入库。
 *
 * @since v1.0.0
 */
public class SkillEntity {
    private String name;

    private String description;

    /** 技能中文名（展示用，如"投价估值分析章节技能包"）。可空。 */
    private String skillNameCn;

    /** JSON 数组 ["credit_report_v1"]：绑定的 Agent（空=所有 Agent 共享）。
     *  Skill 绑 Agent 不绑角色（角色经 Agent 间接关联，避免与 ownerAgent 冲突）。 */
    private String agentIds;

    private String filePath;

    private Long fileSize;

    private String status = "draft";

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    // --- getter/setter ---
    public String getName() {
        return name;
    }
    public void setName(String name) {
        this.name = name;
    }
    public String getDescription() {
        return description;
    }
    public void setDescription(String description) {
        this.description = description;
    }
    public String getSkillNameCn() {
        return skillNameCn;
    }
    public void setSkillNameCn(String skillNameCn) {
        this.skillNameCn = skillNameCn;
    }
    public String getAgentIds() {
        return agentIds;
    }
    public void setAgentIds(String agentIds) {
        this.agentIds = agentIds;
    }
    public String getFilePath() {
        return filePath;
    }
    public void setFilePath(String filePath) {
        this.filePath = filePath;
    }
    public Long getFileSize() {
        return fileSize;
    }
    public void setFileSize(Long fileSize) {
        this.fileSize = fileSize;
    }
    public String getStatus() {
        return status;
    }
    public void setStatus(String status) {
        this.status = status;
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
