/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.tool;

import java.time.LocalDateTime;

/**
 * Tool Entity — 给人下载的独立资源(区别于 Skill:Skill 绑 Agent 给智能体用,Tool 不绑任何对象,用户直接下载)。
 * 对应表 tool。文件存 MinIO(bucket=tools,file_path=minio://tools/{name})。
 * 无 agentIds(不绑 Agent/岗位,全岗位可见)、无 status(上传即可见,无发布流程)。
 *
 * @since v1.0.0
 */
public class ToolEntity {
    private String name;

    private String description;

    private String filePath;

    private Long fileSize;

    /** 原始文件名(任意文件类型,下载时 Content-Disposition 用此名)。 */
    private String fileType;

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
    public String getFileType() {
        return fileType;
    }
    public void setFileType(String fileType) {
        this.fileType = fileType;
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
