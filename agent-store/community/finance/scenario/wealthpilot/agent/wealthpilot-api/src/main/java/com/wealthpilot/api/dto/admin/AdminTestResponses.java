/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.dto.admin;

import com.wealthpilot.agent.ping.ModelPingService;
import com.wealthpilot.mcp.transport.McpToolInfo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin ping/test response factory (LinkedHashMap static helpers).
 * Keys are literals; null keys omitted to match Python admin semantics.
 *
 * <ul>
 * <li>Model ping ok: {"ok":true,"latency_ms":N,"preview":"..."} (+ optional "model")</li>
 * <li>Model ping fail: {"ok":false,"error":"..."} (+ optional "model")</li>
 * <li>MCP test ok/fail and delete {"ok":true} shapes match Python admin_mcp/admin_model</li>
 * </ul>
 *
 * @since 0.1.0
 */
public final class AdminTestResponses {
    private AdminTestResponses() {
    }

    /**
     * ModelPingService.PingResult → Python _ping 返回体。
     *
     * @param result ping 结果
     * @param model 非 null 时追加尾键 "model"（行测试）；null 表示草稿测试（不带 model 键）
     * @return 响应体
     */
    public static Map<String, Object> ping(ModelPingService.PingResult result, String model) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (result.ok()) {
            body.put("ok", true);
            body.put("latency_ms", result.latencyMs());
            body.put("preview", result.preview());
        } else {
            body.put("ok", false);
            body.put("error", result.error());
        }
        if (model != null) {
            body.put("model", model);
        }
        return body;
    }

    /**
     * Python test_mcp 成功分支：{"ok":True,"tools":[{"name":t.name,"description":t.description or ""}]}
     *
     * @param tools MCP 工具列表
     * @return 响应体
     */
    public static Map<String, Object> mcpTestOk(List<McpToolInfo> tools) {
        List<Map<String, Object>> toolList = new ArrayList<>();
        if (tools != null) {
            for (McpToolInfo tool : tools) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", tool.name());
                item.put("description", tool.description() == null ? "" : tool.description());
                toolList.add(item);
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("tools", toolList);
        return body;
    }

    /**
     * Python test_mcp 失败分支。
     *
     * @param error 错误信息
     * @return 响应体
     */
    public static Map<String, Object> mcpTestFail(String error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", false);
        body.put("tools", new ArrayList<>());
        body.put("error", error);
        return body;
    }

    /**
     * Python delete_model / delete_mcp 成功体：{"ok":True}
     *
     * @return 响应体
     */
    public static Map<String, Object> ok() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        return body;
    }
}
