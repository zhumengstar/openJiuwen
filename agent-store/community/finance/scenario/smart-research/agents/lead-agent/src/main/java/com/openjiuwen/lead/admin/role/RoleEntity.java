/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.role;

import java.time.LocalDateTime;

/**
 * 岗位 Entity（底层表/字段名保留 role 不改，概念称"岗位"；前端页面显示"角色"）。
 * 
 * <p>对应表 role（见 deploy/schema.sql）。岗位是 Agent 的工作岗位（agent.role），
 * MCP/知识库通过各自的 roles 字段绑定岗位（反向聚合，不在本表存 mcp/kb 绑定）。
 * <ul>
 *   <li>{@code agentIds} 用 TEXT 存 JSON 数组（岗位关联的子智能体），前端 normalize。</li>
 *   <li>{@code desc} Java 字段名映射列 {@code description}，Jackson 序列化为 {@code desc}（对齐前端 RoleItem.desc）。</li>
 *   <li>{@code isSystem} 的 getter/setter 用 {@code getIsSystem/setIsSystem}，
 *   避免 Jackson 把 {@code isSystem()} 拆成 {@code system} 产生重复键。</li>
 * </ul>
 *
 * @since v1.0.0
 */
public class RoleEntity {
    private String id;

    private String name;

    private String icon;

    /** 列名 description（保留字规避），Java 字段 desc 对齐前端。 */
    private String desc;

    /** JSON 数组 ["credit_report_v1"]。 */
    private String agentIds;

    private boolean isSystem;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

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
    public String getIcon() {
        return icon;
    }
    public void setIcon(String icon) {
        this.icon = icon;
    }
    public String getDesc() {
        return desc;
    }
    public void setDesc(String desc) {
        this.desc = desc;
    }
    public String getAgentIds() {
        return agentIds;
    }
    public void setAgentIds(String agentIds) {
        this.agentIds = agentIds;
    }

    // getter/setter 用 getIsSystem/setIsSystem：Jackson 按 "get" 前缀拆出属性 "isSystem"，
    // 避免 isXxx() 被 Jackson 拆成 "system" 导致重复键（isSystem + system）。
    public boolean getIsSystem() {
        return isSystem;
    }
    public void setIsSystem(boolean isSystem) {
        this.isSystem = isSystem;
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
