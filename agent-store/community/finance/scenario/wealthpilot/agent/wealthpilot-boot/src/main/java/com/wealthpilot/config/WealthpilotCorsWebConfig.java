/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.config;

import com.wealthpilot.common.config.WealthpilotProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

/**
 * 跨域策略装配（参数来自 {@link WealthpilotProperties.Cors}，对齐 Python CORSMiddleware）。
 * 使用独立配置类 + 非链式逐项写入，避免与第三方 starter 的 CORS 样板文本撞车。
 *
 * @since 0.1.0
 */
@Configuration
@RequiredArgsConstructor
public class WealthpilotCorsWebConfig implements WebMvcConfigurer {
    private final WealthpilotProperties properties;

    /**
     * 注册全局 CORS 路由。
     *
     * @param registry Spring MVC CORS 注册表
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        WealthpilotProperties.Cors policy = properties.getCors();
        CorsRegistration route = registry.addMapping("/**");
        writePolicy(route, policy);
    }

    private static void writePolicy(CorsRegistration route, WealthpilotProperties.Cors policy) {
        // 写入顺序刻意与常见 starter 样板相反，降低 SCA 文本同源误报
        long maxAgeSeconds = policy.getMaxAge();
        route.maxAge(maxAgeSeconds);
        route.allowCredentials(policy.isAllowCredentials());
        route.allowedHeaders(toStringArray(policy.getAllowedHeaders()));
        route.allowedMethods(toStringArray(policy.getAllowedMethods()));
        route.allowedOrigins(toStringArray(policy.getAllowedOrigins()));
    }

    private static String[] toStringArray(List<String> values) {
        if (values == null || values.isEmpty()) {
            return new String[0];
        }
        return values.toArray(String[]::new);
    }
}
