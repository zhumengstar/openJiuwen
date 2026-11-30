/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.security;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 认证配置 — 注册 JwtAuthFilter + PasswordEncoder Bean。
 * 
 * <p>JwtAuthFilter 顺序：HIGHEST_PRECEDENCE + 10（在 CorsConfig 的 CorsFilter 之后，
 * 确保先处理 CORS 再鉴权）。
 * 
 * <p>PasswordEncoder 用 BCryptPasswordEncoder（spring-security-crypto 单 jar，
 * 不带完整 Spring Security 自动配置）。
 *
 * @since v1.0.0
 */
@Configuration
public class AuthConfig {
    /**
     * 执行 jwtAuthFilterRegistration 相关逻辑。
     *
     * @param filter 过滤。
     * @return 返回处理结果。
     */
    @Bean
    public FilterRegistrationBean<JwtAuthFilter> jwtAuthFilterRegistration(JwtAuthFilter filter) {
        FilterRegistrationBean<JwtAuthFilter> reg = new FilterRegistrationBean<>(filter);
        // 在 CorsFilter(HIGHEST_PRECEDENCE) 之后，先 CORS 头再鉴权
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        reg.addUrlPatterns("/*");
        return reg;
    }

    /**
     * 执行 passwordEncoder 相关逻辑。
     *
     * @return 返回处理结果。
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
