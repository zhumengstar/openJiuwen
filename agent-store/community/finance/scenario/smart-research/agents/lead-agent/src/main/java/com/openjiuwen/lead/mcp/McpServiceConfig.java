/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.mcp;

import java.util.List;
import java.util.Map;

/**
 * McpServiceConfig — 框架级 MCP 服务声明（契约 C9.1）。
 * 
 * <p>描述一个跨 Agent 共享的 MCP 服务（如 traceability/memory），供 {@link McpServiceRegistry} 管理。
 * 与 {@code com.openjiuwen.framework.tools.McpEndpointConfig}（子 Agent 侧注入用）区分：
 * 本类是框架侧"有哪些 MCP 服务"的目录项，含 roles/tenantId/shared 做权限与隔离。
 * 
 * <p>角色绑定（C9.3）：{@code roles} 为空=所有角色可用；非空=仅这些角色可用，
 * 注入前框架校验角色，不匹配不注入（对齐设计§5.4 兜底）。
 *
 * @author lead-agent
 * @since v1.0.0
 */
public class McpServiceConfig {
    private final String name;
    private final String endpoint;
    private final String clientType;
    private final Map<String, String> authHeaders;
    private final List<String> roles;
    private final String tenantId;
    private final boolean isShared;

    public McpServiceConfig(String name, String endpoint, String clientType,
                            Map<String, String> authHeaders, List<String> roles,
                            String tenantId, boolean isShared) {
        this.name = name;
        this.endpoint = endpoint;
        this.clientType = clientType == null || clientType.isBlank() ? "sse" : clientType;
        this.authHeaders = authHeaders == null ? Map.of() : Map.copyOf(authHeaders);
        this.roles = roles == null ? List.of() : List.copyOf(roles);
        this.tenantId = tenantId;
        this.isShared = isShared;
    }

    public String getName() {
        return name;
    }
    public String getEndpoint() {
        return endpoint;
    }
    public String getClientType() {
        return clientType;
    }
    public Map<String, String> getAuthHeaders() {
        return authHeaders;
    }

    /**
     * 角色绑定（空=所有角色可用；非空=仅这些角色可用）。 
     *
     * @return 返回处理结果。
     */
    public List<String> getRoles() {
        return roles;
    }

    /**
     * C11 多租户：归属租户（独占非空 / 共享空或 shared=true）。 
     *
     * @return 返回租户ID。
     */
    public String getTenantId() {
        return tenantId;
    }

    /**
     * 是否跨租户共享。 
     *
     * @return 返回布尔结果。
     */
    public boolean isShared() {
        return isShared;
    }

    /**
     * 角色校验（C9.3）：roles 为空→所有角色可用；非空且不匹配→拒绝。 
     *
     * @param userRole 用户岗位。
     * @return 返回布尔结果。
     */
    public boolean isAvailableForRole(String userRole) {
        if (roles == null || roles.isEmpty()) {
            return true;
        }
        return userRole != null && roles.contains(userRole);
    }
}
