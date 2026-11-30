/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.config;

import com.wealthpilot.api.interceptor.AuthInterceptor;
import com.wealthpilot.common.config.WealthpilotProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web 装配：鉴权拦截器 + 前端静态资源。
 * CORS 见 {@link WealthpilotCorsWebConfig}。
 *
 * @since 0.1.0
 */
@Configuration
@RequiredArgsConstructor
public class WebMvcConfig implements WebMvcConfigurer {
    private final WealthpilotProperties properties;
    private final AuthInterceptor authInterceptor;

    /**
     * addInterceptors.
     *
     * @param registry registry
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // /api/** 全量鉴权，/api/health 放行（对齐 Python auth.py OPEN_PATHS）。
        // 注意：CORS 预检 OPTIONS 同样经过 AuthInterceptor——spring-webmvc 6.1.6
        // AbstractHandlerMapping.getCorsHandlerExecutionChain 字节码实证：预检分支构造
        // new HandlerExecutionChain(PreFlightHandler, chain.getInterceptors())，原拦截器全数保留，
        // PreFlightHandler（CorsInterceptor 子类，写完 CORS 头返回 true）之后 AuthInterceptor 照常执行。
        // 浏览器预检不带 Authorization → 401 覆盖 200，净效果与 Python 基线一致（main.py auth
        // middleware 包在 CORSMiddleware 外层，预检同样 401），故跨域前端部署两侧都不可用；
        // 如需支持跨域前端，须在 AuthInterceptor 显式放行 OPTIONS 预检（两侧同步改）。
        // 行为回归断言见 WebWiringSmokeTest#corsPreflight*。
        registry.addInterceptor(authInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/health");
    }

    /**
     * addResourceHandlers.
     *
     * @param registry registry
     */
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String distPath = properties.getFrontendDistPath();
        if (distPath == null || distPath.isBlank()) {
            // 未配置 frontend-dist-path：不注册静态资源处理器（不再硬编码盘路径兜底），
            // 未知路径由 GlobalExceptionHandler 统一 404。
            return;
        }
        registry.addResourceHandler("/**")
                .addResourceLocations("file:" + distPath + "/");
    }
}
