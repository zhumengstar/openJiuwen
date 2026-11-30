/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.security;

import jakarta.servlet.http.HttpServletRequest;

import java.util.Optional;

/**
 * 从 HttpServletRequest 取当前认证主体（JwtAuthFilter 解析 JWT 后设置）。
 * 未认证请求返回空 Optional（filter 已拦截，Controller 不会走到；保险起见返回空）。
 *
 * @since v1.0.0
 */
public final class AuthContext {
    private static final String ATTR = "userPrincipal";

    private AuthContext() {}

    /**
     * 当前。
     *
     * @param req 请求。
     * @return 返回当前的结果。
     */
    public static Optional<UserPrincipal> current(HttpServletRequest req) {
        Object p = req.getAttribute(ATTR);
        return p instanceof UserPrincipal up ? Optional.of(up) : Optional.empty();
    }

    /**
     * JwtAuthFilter 内部用：把解析出的 principal 挂到 request 上。 
     *
     * @param req 请求。
     * @param p 参数 p。
     */
    static void set(HttpServletRequest req, UserPrincipal p) {
        req.setAttribute(ATTR, p);
    }
}
