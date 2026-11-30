/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import com.openjiuwen.core.foundation.tool.mcp.McpClient;
import com.openjiuwen.core.foundation.tool.mcp.McpClientProvider;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;

/**
 * openapi-da 客户端 Provider（宿主侧 SPI，META-INF/services 注册）。
 *
 * <p>core 0.1.17 线放开 clientType 白名单后，ServiceLoader 注册的本类型即可
 * 经 mcps 配置消费（client-type: openapi-da），与内置 openapi 类型同路径，
 * 不需要任何 core 侧改动。core 的 OpenApiClient 修复上下文头缺口后本类型退役。</p>
 *
 * @since 0.1.1
 */
public final class DaOpenApiClientProvider implements McpClientProvider {
    /**
     * typeName.
     *
     * @return the result
     */
    @Override
    public String typeName() {
        return "openapi-da";
    }

    /**
     * 创建 Header 感知的 OpenAPI 客户端。
     *
     * @param config the MCP server configuration
     * @return a new DaOpenApiClient instance
     */
    @Override
    public McpClient create(McpServerConfig config) {
        return new DaOpenApiClient(config);
    }
}
