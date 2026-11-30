/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

/**
 * Maps tenantId → Nacos namespaceId — the isolation dimension of the nacos
 * backend (FEAT-048 L2 §3.5, moved up from agent-registry-nacos).
 *
 * @since 0.1.0 (2026)
 */
@FunctionalInterface
public interface TenantNamespaceMapper {
    /**
     * Maps a tenant id to a Nacos namespace id.
     *
     * @param tenantId tenant
     * @return namespace id
     */
    String toNamespace(String tenantId);

    /**
     * Identity mapping (tenantId == namespaceId).
     *
     * @return mapper
     */
    static TenantNamespaceMapper identity() {
        return tenantId -> {
            if (tenantId == null || tenantId.isBlank()) {
                throw new IllegalArgumentException("tenantId is required");
            }
            return tenantId;
        };
    }

    /**
     * Template mapping, e.g. {@code {env}-{tenantId}} with {@code {tenantId}} placeholder.
     *
     * @param template template containing {@code {tenantId}}
     * @return mapper
     */
    static TenantNamespaceMapper template(String template) {
        if (template == null || template.isBlank() || !template.contains("{tenantId}")) {
            throw new IllegalArgumentException("template must contain {tenantId}");
        }
        return tenantId -> {
            if (tenantId == null || tenantId.isBlank()) {
                throw new IllegalArgumentException("tenantId is required");
            }
            return template.replace("{tenantId}", tenantId);
        };
    }
}
