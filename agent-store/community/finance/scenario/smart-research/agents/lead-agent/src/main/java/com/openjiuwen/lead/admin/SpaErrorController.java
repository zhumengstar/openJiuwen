/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * SPA fallback — 修复前端 BrowserRouter 路由刷新 Whitelabel 404。
 * 
 * <p>前端用真实路径（/knowledge /agents 等），刷新时浏览器直接请求该路径，后端无对应 @RequestMapping。
 * 本控制器用通配 GET 兜底（Spring Boot 4 移除了 ErrorController/BasicErrorController，
 * 改用纯 Spring MVC 通配映射，版本稳定）：
 * <ul>
 *   <li>{@code /api} / {@code /admin} / {@code /registry} 前缀 → 返回 404 JSON（保持 API 错误语义，不被 HTML 吞）</li>
 *   <li>其余 SPA 路由 → {@code forward:/index.html}，交前端 React Router 处理</li>
 * </ul>
 * 
 * <p>通配模式 {@code [^\\.]*} 只匹配不含点的路径；带点的静态资源（/assets/index-abc.js、/index.html、
 * /favicon.ico）落到静态资源 handler。后端有显式 @RequestMapping 的 GET 路径（如 /admin/models、
 * /registry/agents）比通配更具体，RequestMappingHandlerMapping 优先匹配它们，不会被兜底拦截。
 * 仅 GET（SPA 导航是 GET）。
 *
 * @since v1.0.0
 */
@Controller
public class SpaErrorController {
    /**
     * 执行 spaFallback 相关逻辑。
     *
     * @param request 请求。
     * @return 返回处理结果。
     */
    @GetMapping({"/{path:[^\\.]*}", "/**/{path:[^\\.]*}"})
    public Object spaFallback(HttpServletRequest request) {
        String uri = request.getRequestURI();
        // API 前缀 → 404 JSON（保持 API 语义）
        if (uri.startsWith("/api/") || uri.startsWith("/admin/") || uri.startsWith("/registry/")) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("message", "not found");
            body.put("path", uri);
            body.put("status", 404);
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
        }
        // 用户前端（/user/**，HashRouter）→ forward 到 /user/index.html
        if (uri.equals("/user") || uri.startsWith("/user/")) {
            return "forward:/user/index.html";
        }
        // 管理后台 SPA 前端路由 → 交前端 index.html
        return "forward:/index.html";
    }
}
