/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.tenant;

import java.util.List;
import java.util.Optional;

/**
 * TenantService — 租户管理接口（契约 C11.4，B 档预留，当前不实现）。
 * 
 * <p>复用 agent-studio space 方案（space→tenant 1:1 对应，user-tenant 多对多）。
 * 当前单租户跑通（退化场景），接口签名定好，方法体 TODO，后续 Phase 3 实现时不改架构。
 *
 * @author lead-agent
 * @since v1.0.0
 */
public interface TenantService {
    /**
     * 创建租户。 
     *
     * @param name 名称。
     * @return 返回创建租户的结果。
     */
    Tenant createTenant(String name);

    /**
     * 查询租户。 
     *
     * @param tenantId 租户ID。
     * @return 返回租户。
     */
    Optional<Tenant> getTenant(String tenantId);

    /**
     * 列出所有租户。 
     *
     * @return 返回处理结果。
     */
    List<Tenant> listTenants();

    /**
     * 禁用租户。 
     *
     * @param tenantId 租户ID。
     */
    void disableTenant(String tenantId);

    /** 租户数据模型（对齐 agent-studio SpaceDB）。 */
    class Tenant {
        /**
         * 租户ID。
         */
        public final String tenantId;

        /**
         * 名称。
         */
        public final String name;

        /**
         * active 字段。
         */
        public final boolean isActive;

        public Tenant(String tenantId, String name, boolean isActive) {
            this.tenantId = tenantId;
            this.name = name;
            this.isActive = isActive;
        }
    }
}
