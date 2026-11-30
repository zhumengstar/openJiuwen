/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.interceptor;

import com.wealthpilot.common.config.WealthpilotProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;

/**
 * Bearer token 鉴权拦截器。
 * 移植自 Python backend/app/api/auth.py 的 auth_middleware：
 * 放行 /api/health 与非 /api/* 路径；其余 /api/* 校验 Authorization: Bearer <token>；
 * 失败返回 401 {"detail":"未授权"}（FastAPI JSONResponse 同形状）。
 * WebMvcConfig 中注册：addPathPatterns("/api/**") + excludePathPatterns("/api/health")。
 *
 * @since 0.1.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuthInterceptor implements HandlerInterceptor {
    private static final String BEARER_PREFIX = "Bearer ";

    /**
     * 401 固定响应体（Python auth.py: JSONResponse(status_code=401, content={"detail": "未授权"})）
     */
    private static final String UNAUTHORIZED_BODY = "{\"detail\":\"未授权\"}";

    private final WealthpilotProperties properties;

    /**
     * preHandle.
     *
     * @param request request
     * @param response response
     * @param handler handler
     * @return result
     * @throws Exception when error
     */
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        String uri = request.getRequestURI();

        // 健康检查以及前端静态资源（非 /api/* 请求）不鉴权——对齐 Python auth.py OPEN_PATHS
        if (!uri.startsWith("/api/") || uri.startsWith("/api/health")) {
            return true;
        }

        String authorization = request.getHeader("Authorization");
        Optional<String> token = extractToken(authorization);
        String expected = properties.getApiToken();

        // 期望 token 为空串/未配置时一律拒绝（防空 Bearer 与空期望值互相匹配而放行）；
        // 常数时间比较，防时序侧信道（MessageDigest.isEqual 对等长数组逐位累积比较）
        if (token.isPresent() && !expected.isBlank() && MessageDigest.isEqual(
                token.get().getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8))) {
            return true;
        }

        log.warn("Unauthorized request to {} from {}", uri, request.getRemoteAddr());

        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(UNAUTHORIZED_BODY);
        return false;
    }

    private Optional<String> extractToken(String authorization) {
        return Optional.ofNullable(authorization)
                .filter(a -> a.startsWith(BEARER_PREFIX))
                .map(a -> a.substring(BEARER_PREFIX.length()).trim())
                .filter(t -> !t.isEmpty());
    }
}
