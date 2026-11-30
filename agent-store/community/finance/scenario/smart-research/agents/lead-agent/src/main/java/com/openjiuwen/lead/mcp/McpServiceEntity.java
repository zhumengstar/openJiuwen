/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.mcp;

import java.time.LocalDateTime;

/**
 * MCP 服务 Entity（批次B 入库）。对应表 mcp_service。
 * 字段对齐前端模型 + jiuwenswarm：transport/url/command/args/env/headers/timeoutS/roles/enabled。
 * headers/env 敏感值 AES 加密存（AesUtil），列表脱敏返回。
 *
 * @since v1.0.0
 */
public class McpServiceEntity {
    private String name;

    private String transport = "sse";

    private String url;

    private String command;

    private String args;

    private String cwd;

    private String env;

    private String headers;

    private Integer timeoutS;

    private String roles;

    private boolean isShared = true;

    private boolean isEnabled = true;

    private String description;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    // --- getter/setter ---
    public String getName() {
        return name;
    }
    public void setName(String name) {
        this.name = name;
    }
    public String getTransport() {
        return transport;
    }
    public void setTransport(String transport) {
        this.transport = transport;
    }
    public String getUrl() {
        return url;
    }
    public void setUrl(String url) {
        this.url = url;
    }
    public String getCommand() {
        return command;
    }
    public void setCommand(String command) {
        this.command = command;
    }
    public String getArgs() {
        return args;
    }
    public void setArgs(String args) {
        this.args = args;
    }
    public String getCwd() {
        return cwd;
    }
    public void setCwd(String cwd) {
        this.cwd = cwd;
    }
    public String getEnv() {
        return env;
    }
    public void setEnv(String env) {
        this.env = env;
    }
    public String getHeaders() {
        return headers;
    }
    public void setHeaders(String headers) {
        this.headers = headers;
    }
    public Integer getTimeoutS() {
        return timeoutS;
    }
    public void setTimeoutS(Integer timeoutS) {
        this.timeoutS = timeoutS;
    }
    public String getRoles() {
        return roles;
    }
    public void setRoles(String roles) {
        this.roles = roles;
    }
    public boolean isShared() {
        return isShared;
    }
    public void setShared(boolean isShared) {
        this.isShared = isShared;
    }
    public boolean isEnabled() {
        return isEnabled;
    }
    public void setEnabled(boolean isEnabled) {
        this.isEnabled = isEnabled;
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
