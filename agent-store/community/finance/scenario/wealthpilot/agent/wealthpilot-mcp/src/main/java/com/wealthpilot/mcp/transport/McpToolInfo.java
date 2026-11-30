/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.mcp.transport;

/**
 * MCP 工具摘要（tools/list 结果的 name/description 投影）。
 * Phase 5 的 admin MCP test 端点复用。
 *
 * @param name name
 * @param description description
 * @return result
 * @since 0.1.0
 */
public record McpToolInfo(String name, String description) {
}
