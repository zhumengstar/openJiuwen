/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 服务间认证过滤器：/agent/** 入站请求校验 X-Engine-Secret 共享密钥。
 *
 * <p>常量时间比对（MessageDigest.isEqual）防时序侧信道；拒绝体为通用
 * {error:"unauthorized"}（不区分缺失与不匹配）。仅守护 DA 兼容端点
 * （/agent/**），A2A 入口与健康探活端点 posture 不变；密钥经配置面注入，
 * FEAT-043 体系化认证合入后升级。</p>
 *
 * @since 0.1.1
 */
public class DaServiceAuthFilter extends OncePerRequestFilter {
    /** 认证头名（DA 后端到宿主的共享密钥）。 */
    public static final String SECRET_HEADER = "X-Engine-Secret";

    private final byte[] expectedSecret;

    /**
     * 构造过滤器。
     *
     * @param engineSecret 共享密钥（装配层已校验非空）
     */
    public DaServiceAuthFilter(String engineSecret) {
        this.expectedSecret = engineSecret.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 过滤：非 /agent/** 放行；/agent/** 校验共享密钥。
     *
     * <p>路径判定用 getServletPath（不含 context path）：部署到非根 context
     * 时认证分支照常命中（评审整改——getRequestURI 含 context path 会绕过）。</p>
     *
     * @param request 请求
     * @param response 响应
     * @param chain 过滤链
     * @throws ServletException 容器异常
     * @throws IOException 写响应异常
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getServletPath();
        if (!path.startsWith("/api/agents/") && !"/api/agents".equals(path)) {
            chain.doFilter(request, response);
            return;
        }
        String presented = request.getHeader(SECRET_HEADER);
        byte[] presentedBytes = presented == null ? new byte[0] : presented.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expectedSecret, presentedBytes)) {
            response.setStatus(401);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write("{\"error\":\"unauthorized\"}");
            return;
        }
        chain.doFilter(request, response);
    }
}
