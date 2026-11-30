/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.security;

/**
 * 认证主体 — JWT 解析后存入 request attribute，供 Controller 取当前用户身份。
 * 
 * <p>JwtAuthFilter 解析 Authorization: Bearer <token> 成功后，构造 UserPrincipal 并
 * {@code req.setAttribute("userPrincipal", p)}。Controller 通过 {@link AuthContext#current}
 * 取，不再信任前端 body 传的 userId/role（防伪造）。
 * 
 * <p>roleId == "admin" 视为管理员（与前端 isAdmin 判定一致）。
 *
 * @since v1.0.0
 */
public record UserPrincipal(String userId, String username, String roleId) {
    /**
     * 判断是否 admin。
     *
     * @return 返回布尔结果。
     */
    public boolean isAdmin() {
        return "admin".equals(roleId);
    }
}
