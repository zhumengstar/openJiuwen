/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.List;

/**
 * CorsConfig — 全局 CORS 配置（骨架阶段允许所有来源，便于前端本地开发直连 lead-agent）。
 * 
 * <p><b>机制：CorsFilter Bean（HIGHEST_PRECEDENCE）</b>，不用 WebMvcConfigurer。
 * 原因：JwtAuthFilter 在 dispatcher 之前直接写 401/403 响应，WebMvc 层的 CORS 头不会加到
 * 这些响应上 → 浏览器把 401 当 CORS 错误读不到。CorsFilter 跑在所有 filter 之前，
 * 保证 filter 直接返回的 401/403 也带 CORS 头。
 * 
 * <p>策略不变（仍 allowedOriginPatterns("*") + allowCredentials(true)）。
 * 生产环境应收紧为具体前端域名。JWT 走 Authorization 头不走 cookie，CSRF 风险低。
 *
 * @since v1.0.0
 */
@Configuration
public class CorsConfig {
    /**
     * 执行 corsFilterRegistration 相关逻辑。
     *
     * @return 返回处理结果。
     */
    @Bean
    public FilterRegistrationBean<CorsFilter> corsFilterRegistration() {
        CorsConfiguration cfg = new CorsConfiguration();
        cfg.setAllowedOriginPatterns(List.of("*"));
        cfg.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        cfg.setAllowedHeaders(List.of("*"));
        cfg.setAllowCredentials(true);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", cfg);

        FilterRegistrationBean<CorsFilter> reg = new FilterRegistrationBean<>(new CorsFilter(source));
        // 必须在 JwtAuthFilter 之前，让 CORS 头先加到响应
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE);
        reg.addUrlPatterns("/*");
        return reg;
    }
}
