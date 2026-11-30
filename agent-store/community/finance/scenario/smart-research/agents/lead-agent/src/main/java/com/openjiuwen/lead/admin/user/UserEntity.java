/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.user;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.LocalDateTime;

/**
 * 用户 Entity（C11 预留，当前单租户）。
 * 
 * <p>对应表 sys_user（{@code user} 是 MySQL 保留字，故表名加前缀）。
 * 字段：id/username/roleIds(多岗位)/status/passwordHash/createdAt。
 * 统一登录用 BCrypt 校验 passwordHash，JWT 签发 token。
 * 
 * <p>一个用户可分配**多个岗位**（roleIds 存 JSON 数组，同 {@code RoleEntity.agentIds} 模式），
 * 但任一时刻以**一个活动岗位**操作（活动 roleId 进 JWT，不在本表存）。
 * 前端发 roleIds 为 JSON 字符串、库存 TEXT、返回原样、前端 parse（与 RoleEntity 一致）。
 *
 * @since v1.0.0
 */
public class UserEntity {
    private String id;

    private String username;

    /** 用户可分配的多岗位，TEXT 存 JSON 数组如 ["credit_analyst","research_analyst"]（同 RoleEntity.agentIds 模式）。 */
    private String roleIds;

    private String status = "active";

    /** BCrypt 密码哈希。@JsonIgnore 永不序列化到响应，防泄露。密码设置走独立端点。 */
    @JsonIgnore
    private String passwordHash;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm")
    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public String getId() {
        return id;
    }
    public void setId(String id) {
        this.id = id;
    }
    public String getUsername() {
        return username;
    }
    public void setUsername(String username) {
        this.username = username;
    }
    public String getRoleIds() {
        return roleIds;
    }
    public void setRoleIds(String roleIds) {
        this.roleIds = roleIds;
    }
    public String getStatus() {
        return status;
    }
    public void setStatus(String status) {
        this.status = status;
    }
    public String getPasswordHash() {
        return passwordHash;
    }
    public void setPasswordHash(String passwordHash) {
        this.passwordHash = passwordHash;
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
