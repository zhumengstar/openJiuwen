/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.mcp;

import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * 财富数据 MCP 客户端接口（客户/产品数据统一经 MCP 工具获取，与 Agent 同源）。
 *
 * <p>实现 {@link WealthMcpClient} 语义对齐 Python backend/app/api/mcp_client.py。
 * 返回的 Map 为 MCP envelope {ok,data} 解包后的 data 段（透传，键名保持服务端原样）。</p>
 *
 * @since 0.1.0
 */
public interface McpClient {
    /**
     * 客户列表（wealth_assistant_customer_list）。
     *
     * @param search 搜索词；null/空串时省略该入参键（对齐 Python `if search:`，不传 ""）
     * @return data 段（含 customers/total 等键）；MCP 失败时异常向上传播（对齐 Python 无兜底 → 500）
     */
    Mono<Map<String, Object>> listCustomers(String search, Integer page, Integer pageSize);

    /**
     * 客户完整画像（wealth_assistant_customer_detail）：customer/assetInfo/heldProducts/
     * maturedProducts/recommendations 等。
     *
     * @return data 段；<b>{@link Mono#empty()} 表示客户不存在</b>（工具返回 ok=false，
     */
    Mono<Map<String, Object>> getCustomerFull(Integer customerId);

    /**
     * 产品检索（wealth_assistant_product_search）。keyword/product_type/risk_rating 为 null/空串时省略对应入参键。
     *
     * @return data 段；工具返回 ok=false 时兜底 {@code {products:[]}}（对齐 Python，弹框有前端过滤）；
     */
    Mono<Map<String, Object>> listProducts(String keyword, String type, String riskRating, Integer page, Integer pageSize);
}
