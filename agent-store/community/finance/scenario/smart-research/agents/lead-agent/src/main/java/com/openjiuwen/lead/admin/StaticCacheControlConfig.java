/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 静态资源缓存策略 — 对齐 nginx 的 SPA 缓存约定（见 dryrun/scripts/nginx/smart-research.conf）。
 *
 * <p><b>背景</b>：lead-agent 同源托管前端（static/ 根=管理后台，static/user/=用户前端），
 * 公网经前端机反代到 lead:8080 直接访问 /user/，<b>不经过前置 nginx</b>，故 nginx 的
 * no-cache 规则对 lead 直服务的 /user/index.html 不生效。
 *
 * <p><b>复发根因</b>：此前 lead 服务 /user/index.html 不带 Cache-Control，浏览器启发式缓存
 * 旧 HTML（引用旧 Vite content-hash），新部署 rsync --delete 删除旧 hash 文件后，缓存未过期
 * 的浏览器仍请求已删除的 /user/assets/index-{old}.js → 404 白屏（2026-09-12/09-15 各复发）。
 *
 * <p><b>策略</b>：
 * <ul>
 *   <li>{@code *.html}（/index.html、/user/index.html）→ no-cache, no-store, must-revalidate：
 *       每次回源取最新 HTML，HTML 自身只引用当前 hash，永不指向已删除文件</li>
 *   <li>{@code /assets/**}、{@code /user/assets/**
 * }（Vite content-hash 文件名）→
 *       public, max-age=31536000, immutable：文件名即指纹，永久强缓存</li>
 *   <li>其余（favicon 等）不干预，由 Spring 默认处理</li>
 * </ul>
 *
 * @since v1.0.0
 */
@Configuration
public class StaticCacheControlConfig {
    private static final Logger log = LoggerFactory.getLogger(StaticCacheControlConfig.class);

    /**
     * 执行 staticCacheControlFilter 相关逻辑。
     *
     * @return 返回处理结果。
     */
    @Bean
    public FilterRegistrationBean<OncePerRequestFilter> staticCacheControlFilter() {
        OncePerRequestFilter filter = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp,
                                            FilterChain chain) throws ServletException, IOException {
                String uri = req.getRequestURI();
                if (uri.endsWith(".html")) {
                    resp.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
                    resp.setHeader("Pragma", "no-cache");
                    resp.setHeader("Expires", "0");
                } else if (uri.startsWith("/assets/") || uri.startsWith("/user/assets/")) {
                    resp.setHeader("Cache-Control", "public, max-age=31536000, immutable");
                } else {
                    // 其余路径（favicon 等）不干预缓存头，交由 Spring 默认处理（G.CTL.02 补全 else，行为不变）
                    log.debug("static cache-control: no explicit headers for {}", uri);
                }
                chain.doFilter(req, resp);
            }
        };
        FilterRegistrationBean<OncePerRequestFilter> reg = new FilterRegistrationBean<>(filter);
        reg.addUrlPatterns("/*");
        // CORS 之后、业务之前；缓存头与鉴权无关，仅作用于静态资源路径
        reg.setOrder(10);
        reg.setName("staticCacheControlFilter");
        return reg;
    }
}
