/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.mcp.transport;

/**
 * MCP 工具业务错误：envelope {ok:false, errorCode, message} 或工具未返回文本结果。
 *
 * <p>对齐 Python backend/app/api/mcp_client.py 中 _data()/_call_tool() 抛出的 RuntimeError
 * （契约见 wealth-mcp/wealth_mcp/contract.py 的 error_envelope）。调用方决定语义：
 * WealthMcpClient.getCustomerFull 捕获后 → Mono.empty()（404），listProducts 捕获后 → 空结果兜底。</p>
 *
 * <p>网络/超时/JSON 解析等基础设施异常<b>不</b>属于本类型，按 Python 语义向上传播（500）。</p>
 *
 * @since 0.1.0
 */
public class McpToolException extends RuntimeException {
    /**
     * envelope 的 errorCode（如 CUSTOMER_NOT_FOUND）；无文本结果等场景为 null
     */
    private final String errorCode;

    /**
     * McpToolException.
     *
     * @param errorCode errorCode
     * @param message message
     */
    public McpToolException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    /**
     * getErrorCode.
     *
     * @return result
     */
    public String getErrorCode() {
        return errorCode;
    }
}
