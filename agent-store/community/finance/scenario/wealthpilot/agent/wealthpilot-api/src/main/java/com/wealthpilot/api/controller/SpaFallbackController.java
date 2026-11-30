/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller;

import com.wealthpilot.common.config.WealthpilotProperties;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.File;

/**
 * SPA 前端路由回退：命中前端路由路径时返回 dist/index.html，由前端路由接管。
 * dist 路径只读 wealthpilot.frontend-dist-path 配置（start-backend.sh 自动注入仓库
 * frontend/dist）；未配置或 index.html 不存在 → 404（不硬编码盘路径，对齐 Python main.py 的
 * "dist.exists() 才 mount StaticFiles" 语义）。
 *
 * @since 0.1.0
 */
@RestController
@RequiredArgsConstructor
public class SpaFallbackController {
    private final WealthpilotProperties properties;

    @GetMapping(value = {
            "/", "/login", "/chat", "/sessions/**", "/admin/**", "/settings/**"
    })
    /**
     * serveSpa.
     *
     * @param request request
     * @return result
     */
    public ResponseEntity<Resource> serveSpa(HttpServletRequest request) {
        String distPath = properties.getFrontendDistPath();
        if (distPath == null || distPath.isBlank()) {
            return ResponseEntity.notFound().build();
        }
        File index = new File(distPath, "index.html");
        if (!index.exists()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_HTML)
                .body(new FileSystemResource(index));
    }
}
