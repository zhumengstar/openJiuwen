/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 静态资源托管 — 前端管理后台打包后放 static/ 目录，lead-agent 同源托管。
 * 
 * <p>静态资源路径在 application.yml 配 spring.web.resources.static-locations。
 * 本类只配 SPA fallback：根路径转发到 index.html（前端路由处理）。
 *
 * @since v1.0.0
 */
@Configuration
public class StaticResourceConfig implements WebMvcConfigurer {
    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        // 管理后台根路径 → index.html（SPA 入口）
        registry.addViewController("/").setViewName("forward:/index.html");
        // 用户前端尾斜杠 → /user/index.html（SpaErrorController 通配不匹配尾斜杠，显式处理）
        registry.addViewController("/user/").setViewName("forward:/user/index.html");
    }
}
