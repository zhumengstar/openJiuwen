/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.controller;

import com.wealthpilot.mcp.McpClient;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 产品透传 API（同步阻塞风格，对齐 Python backend/app/api/products.py list_products）：
 * GET /api/products（快捷菜单产品选择弹框数据源）。
 *
 * <p>查询参数键名保持前端契约 camelCase：keyword/type/riskRating/page/pageSize
 * （page 默认 1、pageSize 默认 50）；MCP 工具参数名为 snake_case，键名转换在
 * WealthMcpClient 侧完成（riskRating → risk_rating 等）。
 * 响应直接透传 client.list_products 结果 Map（{products:[...]}；MCP ok=false 时
 * client 侧已兜底空列表）。.block() 于 Tomcat 线程可接受（MCP 30s 超时），
 * 与 CustomerController 同款消除 Mono 内 block 混用。</p>
 *
 * @since 0.1.0
 */
@RestController
@RequestMapping("/api/products")
@RequiredArgsConstructor
public class ProductController {
    private final McpClient mcpClient;

    /**
     * listProducts.
     *
     * @param keyword keyword
     * @param type type
     * @param riskRating riskRating
     * @param page page
     * @param pageSize pageSize
     * @return result
     */

    @GetMapping
    public Map<String, Object> listProducts(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String riskRating,
            @RequestParam(defaultValue = "1") Integer page,
            @RequestParam(defaultValue = "50") Integer pageSize) {
        return mcpClient.listProducts(keyword, type, riskRating, page, pageSize).block();
    }
}
