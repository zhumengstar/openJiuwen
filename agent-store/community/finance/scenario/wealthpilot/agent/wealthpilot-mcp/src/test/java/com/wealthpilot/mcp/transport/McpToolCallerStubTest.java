/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.mcp.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.wealthpilot.common.json.JsonUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * McpToolCaller 对 com.sun.net.httpserver 桩验证：走真实 mcp-core SDK + streamable-http，
 * 覆盖 initialize 握手（回 Mcp-Session-Id 头）、notifications/initialized、tools/call 的请求序列，
 * content[0].text 的 JSON 解析，envelope {ok,data} 解包与 ok=false → McpToolException。
 *
 * <p>桩行为对齐真实 wealth-mcp 服务端（FastMCP streamable-http）：POST 回 application/json、
 * initialize 下发 Mcp-Session-Id、GET 回 200 text/event-stream 监听流（此处空流立即结束）。</p>
 */
class McpToolCallerStubTest {
    private HttpServer server;
    private String url;
    private final List<String> methods = new CopyOnWriteArrayList<>();

    /**
     * tools/call 时 content[0].text 内返回的 envelope JSON（每个用例前设置）
     */
    private volatile String toolResultEnvelope;

    /**
     * 直接指定 tools/call 的 result JSON（设置后优先于 toolResultEnvelope，用于空 content 等场景）
     */
    private volatile String toolCallResultOverride;

    /**
     * tools/list 时返回的 result.tools 数组 JSON
     */
    private volatile String toolsListJson;

    /**
     * tools/call 请求携带的 Mcp-Session-Id 头（应为 initialize 时下发的会话 id）
     */
    private volatile String seenSessionIdOnToolCall;

    @BeforeEach
    void setUp() throws IOException {
        methods.clear();
        seenSessionIdOnToolCall = null;
        toolResultEnvelope = null;
        toolCallResultOverride = null;
        toolsListJson = null;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

        // G.CON.12：禁 Executors.newCachedThreadPool——显式 ThreadPoolExecutor 等价构造
        server.setExecutor(new ThreadPoolExecutor(0, Integer.MAX_VALUE, 60L, TimeUnit.SECONDS,
                new SynchronousQueue<>()));
        server.createContext("/mcp", this::handle);
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private void handle(HttpExchange ex) throws IOException {
        switch (ex.getRequestMethod()) {
            case "DELETE" -> {
                // closeGracefully 发 DELETE 终止会话；回 200 让 close 正常完成
                ex.sendResponseHeaders(200, -1);
                ex.close();
            }
            case "GET" -> {
                // 桩不提供 server-initiated SSE 监听流：按 MCP 规范回 405，SDK 落到
                // request-response 模式（POST 自包含 JSON）。resumableStreams(false) 保证不重连。
                // 真实 wealth-mcp 服务端 GET 回 200 且保持流打开；桩难以稳定保持长连接，
                // 故用 405 表达"不支持 SSE 流"这一合法服务端画像，聚焦验证 POST 请求序列与解析。
                ex.sendResponseHeaders(405, -1);
                ex.close();
            }
            default -> handlePost(ex);
        }
    }

    private void handlePost(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode req = JsonUtils.readTree(body);
        String method = req.path("method").asText("");
        JsonNode id = req.get("id");
        methods.add(method);

        switch (method) {
            case "initialize" -> {
                // 回显客户端请求的 protocolVersion，保证与 SDK 支持列表一致
                String proto = req.path("params").path("protocolVersion").asText("2025-06-18");
                ex.getResponseHeaders().add("Mcp-Session-Id", "stub-session-1");
                String result = "{\"protocolVersion\":\"" + proto + "\","
                        + "\"capabilities\":{\"tools\":{}},"
                        + "\"serverInfo\":{\"name\":\"stub\",\"version\":\"1.0\"}}";
                sendJsonRpc(ex, id, result);
            }
            case "tools/call" -> {
                seenSessionIdOnToolCall = ex.getRequestHeaders().getFirst("Mcp-Session-Id");
                String result;
                if (toolCallResultOverride != null) {
                    result = toolCallResultOverride;
                } else {
                    String text = toolResultEnvelope == null ? "{\"ok\":true,\"data\":{}}" : toolResultEnvelope;
                    String escaped = JsonUtils.writeValueAsString(text); // 作为 JSON 字符串值转义
                    result = "{\"content\":[{\"type\":\"text\",\"text\":" + escaped + "}],\"isError\":false}";
                }
                sendJsonRpc(ex, id, result);
            }
            case "tools/list" -> {
                String tools = toolsListJson == null ? "[]" : toolsListJson;
                sendJsonRpc(ex, id, "{\"tools\":" + tools + "}");
            }
            default -> {
                if (method.startsWith("notifications/")) {
                    // 通知（如 notifications/initialized）：202 无体
                    ex.sendResponseHeaders(202, -1);
                    ex.close();
                } else {
                    sendJsonRpc(ex, id, "{}");
                }
            }
        }
    }

    private void sendJsonRpc(HttpExchange ex, JsonNode id, String resultJson) throws IOException {
        String idPart = id == null || id.isNull() ? "null" : id.toString();
        String resp = "{\"jsonrpc\":\"2.0\",\"id\":" + idPart + ",\"result\":" + resultJson + "}";
        byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
        ex.close();
    }

    @Test
    void callTool_parsesEnvelopeData_andRequestSequence() {
        toolResultEnvelope = "{\"ok\":true,\"data\":{\"customers\":[{\"id\":1,\"name\":\"客户A\"}],\"total\":1},"
                + "\"source\":\"stub\",\"updatedAt\":\"2026-09-07\"}";
        McpToolCaller caller = new McpToolCaller();

        Map<String, Object> data = caller
                .callTool(url, "wealth_assistant_customer_list", Map.of("page", 1, "page_size", 50))
                .block(Duration.ofSeconds(20));

        assertThat(data).isNotNull();
        assertThat(data).containsEntry("total", 1);
        assertThat(data.get("customers")).isInstanceOf(List.class);

        // envelope 解包后只剩 data 段（不含 ok/source/updatedAt）
        assertThat(data).doesNotContainKeys("ok", "source", "updatedAt");

        // 请求序列：initialize → notifications/initialized → tools/call
        assertThat(methods).containsSubsequence("initialize", "notifications/initialized", "tools/call");

        // tools/call 携带 initialize 下发的会话 id
        assertThat(seenSessionIdOnToolCall).isEqualTo("stub-session-1");
    }

    @Test
    void callTool_okFalse_throwsMcpToolExceptionWithErrorCode() {
        toolResultEnvelope = "{\"ok\":false,\"errorCode\":\"CUSTOMER_NOT_FOUND\",\"message\":\"客户不存在\"}";
        McpToolCaller caller = new McpToolCaller();

        McpToolException ex = catchThrowableOfType(
                () -> caller.callTool(url, "wealth_assistant_customer_detail", Map.of("customer_id", 999))
                        .block(Duration.ofSeconds(20)),
                McpToolException.class);

        assertThat(ex).isNotNull();
        assertThat(ex.getErrorCode()).isEqualTo("CUSTOMER_NOT_FOUND");
        assertThat(ex.getMessage()).contains("客户不存在");
    }

    @Test
    void callTool_noTextContent_throwsIllegalState() {
        // content 为空数组 → 无 text 块（对齐 Python _call_tool 的 RuntimeError "未返回文本结果"：
        // 在 try 块之外抛出 → 向上传播 500，不被 detail/products 的 404/空结果分支吞掉）
        toolCallResultOverride = "{\"content\":[],\"isError\":false}";
        McpToolCaller caller = new McpToolCaller();
        assertThatThrownBy(() -> caller.callTool(url, "some_tool", Map.of()).block(Duration.ofSeconds(20)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未返回文本结果");
    }

    @Test
    void listTools_mapsNameAndDescription() {
        toolsListJson = "[{\"name\":\"wealth_assistant_customer_list\",\"description\":\"获取客户列表\"},"
                + "{\"name\":\"wealth_assistant_customer_detail\",\"description\":\"获取客户画像\"}]";
        McpToolCaller caller = new McpToolCaller();

        List<McpToolInfo> tools = caller.listTools(url).block(Duration.ofSeconds(20));

        assertThat(tools).hasSize(2);
        assertThat(tools.get(0).name()).isEqualTo("wealth_assistant_customer_list");
        assertThat(tools.get(0).description()).isEqualTo("获取客户列表");
        assertThat(methods).containsSubsequence("initialize", "tools/list");
    }
}
