/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.mcp;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * MCP 服务探活工具 — 供 {@link McpHealthMonitor} 定时探针用。
 * 
 * <p>按传输类型分流探活方式：
 * <ul>
 *   <li><b>streamable_http / streamable-http</b>：按 MCP 协议发 {@code POST initialize} 握手。
 *       Streamable HTTP 传输要求先建 session（拿到 Mcp-Session-Id），裸 GET /health 会返回
 *       404 "Invalid session id" 被误判为 dead。initialize 成功（2xx 且响应含 jsonrpc）才算可用。</li>
 *   <li><b>sse / 其他 HTTP 类</b>：裸 {@code GET /health}（这些服务有独立 health 端点）。</li>
 * </ul>
 * 
 * <p>失败时抛异常（带可读 message），由调用方 catch 累计失败次数。成功正常返回。
 * 与 {@code McpServiceController.test()} 的区别：test() 给前端返回更细的诊断（区分连接/auth/jsonrpc），
 * 本工具只做"可用与否"的二元判定，供探针高频调用。
 *
 * @author lead-agent
 * @since v1.0.0
 */
public final class McpProbeUtil {
    /** MCP initialize 请求体（JSON-RPC）。与 McpServiceController.test() 对齐。 */
    private static final String INIT_PAYLOAD = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
            + "\"params\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
            + "\"clientInfo\":{\"name\":\"framework-probe\",\"version\":\"1.0\"}}}";

    private McpProbeUtil() {}

    /**
     * 探活：成功正常返回，失败抛异常（message 供日志）。stdio 类不应调本方法。 
     *
     * @param url URL。
     * @param clientType 客户端类型。
     * @param authHeaders 认证请求头。
     * @throws IOException 探活失败（含地址非法、HTTP 非 2xx、响应非 JSON-RPC）。
     */
    public static void probe(String url, String clientType, Map<String, String> authHeaders) throws IOException {
        if (url == null || url.isBlank()) {
            throw new IOException("no url configured");
        }
        boolean isStreamable = clientType != null
                && (clientType.equalsIgnoreCase("streamable_http")
                    || clientType.equalsIgnoreCase("streamable-http"));
        if (isStreamable) {
            probeInitialize(url, authHeaders);
        } else {
            probeHealth(url);
        }
    }

    /**
     * Streamable HTTP：POST initialize，成功=2xx 且响应含 jsonrpc。 
     *
     * @param url URL。
     * @param authHeaders 认证请求头。
     * @throws IOException 探活失败。
     */
    private static void probeInitialize(String url, Map<String, String> authHeaders) throws IOException {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                // Streamable HTTP 规范要求 Accept 同时接受 application/json 和 text/event-stream，
                // 否则 modelscope 等服务返回 406 "Not Acceptable: Client must accept both ..."。
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(INIT_PAYLOAD));
        if (authHeaders != null && !authHeaders.isEmpty()) {
            authHeaders.forEach(b::header);
        }
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpResponse<String> resp;
        try {
            resp = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException ie) {
            throw new IOException("initialize probe interrupted", ie);
        }
        int code = resp.statusCode();
        String body = resp.body();
        if (code == 401 || code == 403) {
            // 诊断：打出探针实际带的鉴权头 key + 响应体，定位 test 通/探针 401 的差异根因
            String bodyPreview = body != null ? body.substring(0, Math.min(body.length(), 300)) : "null";
            throw new IOException("initialize auth failed HTTP " + code
                    + " authHeaderKeys=" + (authHeaders == null ? "null" : authHeaders.keySet())
                    + " body=" + bodyPreview);
        }
        if (code < 200 || code >= 300) {
            throw new IOException("initialize failed HTTP " + code
                    + (body != null && body.length() > 120 ? ": " + body.substring(0, 120) : ""));
        }
        if (body == null || !body.contains("jsonrpc")) {
            throw new IOException("initialize response not JSON-RPC (HTTP " + code + ")");
        }
    }

    /**
     * SSE/其他 HTTP 类：GET /health，2xx=可用。 
     *
     * @param url URL。
     * @throws IOException 探活失败。
     */
    private static void probeHealth(String url) throws IOException {
        String healthUrl = url.replaceAll("/mcp$", "/health");
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(healthUrl))
                .timeout(Duration.ofSeconds(10))
                .GET().build();
        HttpResponse<String> resp;
        try {
            resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException ie) {
            throw new IOException("health probe interrupted", ie);
        }
        int code = resp.statusCode();
        if (code < 200 || code >= 300) {
            throw new IOException("GET /health failed HTTP " + code);
        }
    }
}
