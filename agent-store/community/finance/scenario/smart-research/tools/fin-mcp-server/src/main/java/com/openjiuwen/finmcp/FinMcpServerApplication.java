/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.finmcp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * fin-mcp-server — 通用 MCP 能力服务容器入口。
 * 
 * <p>能力可插拔：{@code capabilities/} 下每个能力一个 {@code @Component} 工具集（@Tool 方法），
 * 经现成 Spring AI MCP Server 自动暴露 {@code /mcp/{capability}[/{variant}]} 端点（不手写 JSON-RPC）。
 * 搜索（search-sdk 多源）为首个能力；DB/应用 API 后续按同一机制接入（见 doc/plans/search-sdk-mcp-server-plan-2026-09-15.md §2.4）。
 *
 * @since v1.0.0
 */
@SpringBootApplication
public class FinMcpServerApplication {
    public static void main(String[] args) {
        SpringApplication.run(FinMcpServerApplication.class, args);
    }
}
