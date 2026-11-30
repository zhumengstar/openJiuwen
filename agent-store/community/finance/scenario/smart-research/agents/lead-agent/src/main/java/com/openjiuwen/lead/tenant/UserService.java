/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.tenant;

import java.util.List;
import java.util.Optional;

/**
 * UserService — 用户管理接口（契约 C11.4，B 档预留，当前不实现）。
 * 
 * <p>复用 agent-studio user-space 多对多方案。user-tenant 多对多（一个用户可属多个租户）。
 * 当前单租户跑通，接口签名定好，方法体 TODO，后续 Phase 3 实现（JWT/LDAP/SSO 对接）。
 *
 * @author lead-agent
 * @since v1.0.0
 */
public interface UserService {
    /**
     * 创建用户（归属租户 + 角色）。 
     *
     * @param tenantId 租户ID。
     * @param name 名称。
     * @param role 岗位。
     * @return 返回创建用户的结果。
     */
    User createUser(String tenantId, String name, String role);

    /**
     * 查询用户。 
     *
     * @param userId 用户ID。
     * @return 返回用户。
     */
    Optional<User> getUser(String userId);

    /**
     * 查询用户所属的租户列表（user-tenant 多对多）。 
     *
     * @param userId 用户ID。
     * @return 返回处理结果。
     */
    List<String> getUserTenants(String userId);

    /**
     * 分配角色。 
     *
     * @param userId 用户ID。
     * @param role 岗位。
     */
    void assignRole(String userId, String role);

    /** 用户数据模型（对齐 agent-studio UserDB）。 */
    class User {
        /**
         * 用户ID。
         */
        public final String userId;

        /**
         * 名称。
         */
        public final String name;

        /**
         * 岗位。
         */
        public final String role;

        /**
         * 租户ID。
         */
        public final String tenantId;

        public User(String userId, String name, String role, String tenantId) {
            this.userId = userId;
            this.name = name;
            this.role = role;
            this.tenantId = tenantId;
        }
    }
}
