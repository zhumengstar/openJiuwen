/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.config;

import java.time.LocalDateTime;

/**
 * 平台级键值设置 Entity（表 system_setting）——存不进既有领域表的管理端配置项。
 * 
 * <p>与 config/database.yml 文件型配置的分工：数据库配置在 DataSource 启动前就要读（不能依赖 DB），
 * 本表存的是<b>运行时可热读</b>的业务配置（如用户库默认接入连接），改完即生效无需重启。
 * key=设置键（如 userKbDefaultConnectionId），value=字符串值（调用方自行解释/校验）。
 *
 * @since v1.0.0
 */
public class SystemSettingEntity {
    /** 设置键（如 userKbDefaultConnectionId）。 */
    private String id;

    /** 设置值（字符串；复杂结构由调用方自行序列化）。 */
    private String value;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    // --- getter/setter ---
    public String getId() {
        return id;
    }
    public void setId(String id) {
        this.id = id;
    }
    public String getValue() {
        return value;
    }
    public void setValue(String value) {
        this.value = value;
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
