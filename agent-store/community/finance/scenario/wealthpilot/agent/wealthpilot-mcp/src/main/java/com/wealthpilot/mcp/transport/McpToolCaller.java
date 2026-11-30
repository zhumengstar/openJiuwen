/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.mcp.transport;

import com.wealthpilot.common.json.JsonUtils;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * MCP streamable-http 工具调用器：每次调用建立<b>独立会话</b>（build client → initialize →
 * callTool/listTools → closeGracefully），对齐 Python backend/app/api/mcp_client.py 的
 * {@code _call_tool}（async with streamable_http_client → ClientSession → initialize → call_tool）。
 *
 * <p>无常驻连接：wealth-mcp 服务端为 stateless_http 模式（每请求独立 initialize，不留会话），
 * 客户端同样用完即关，避免连接陈旧。连接超时 5s、单次调用超时 30s（Mono.timeout + doFinally 关闭）。</p>
 *
 * <p>返回的 Mono 已由本类完成 envelope 解包：{ok:true,data} → data；{ok:false,errorCode,message}
 * → 抛 {@link McpToolException}（调用方决定 404/空结果语义，对齐 Python {@code _data}）。</p>
 *
 * @since 0.1.0
 */
@Component
@Slf4j
public class McpToolCaller {
    /**
     * 建连（TCP/HTTP 握手）超时，对齐 Python 无显式值但取短超时；此处 5s
     */
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

    /**
     * 单次调用（initialize + callTool/listTools 合计）超时，对齐远端 ~2s 请求留足余量
     */
    static final Duration CALL_TIMEOUT = Duration.ofSeconds(30);

    /**
     * 调用工具并返回解包后的 data（Map）。
     *
     * @param url      MCP server 完整端点，如 http://localhost:3101/mcp
     * @param toolName 工具名，如 wealth_assistant_customer_list
     * @param args     工具入参（透传，键名不做命名策略转换）
     */
    public Mono<Map<String, Object>> callTool(String url, String toolName, Map<String, Object> args) {
        return withSession(url, null, client ->
                client.callTool(new McpSchema.CallToolRequest(toolName, args))
                        .map(result -> parseToolResult(toolName, result)));
    }

    /**
     * 列出工具（tools/list），返回 name/description 投影，供 Phase 5 admin test 端点复用。
     *
     * @param url url
     * @return result
     */
    public Mono<List<McpToolInfo>> listTools(String url) {
        return listTools(url, null);
    }

    /**
     * 列出工具（可带鉴权）：bearerToken 非空时每个 HTTP 请求注入 {@code Authorization: Bearer <token>}
     * （对齐 Python admin_mcp.py test_mcp 的 httpx.AsyncClient(headers={"Authorization": ...})；
     * 数据面 callTool 的服务端无鉴权，仅管理页连通性测试会传 token）。
     *
     * @param url url
     * @param bearerToken bearerToken
     * @return result
     */
    public Mono<List<McpToolInfo>> listTools(String url, String bearerToken) {
        return withSession(url, bearerToken, client ->
                client.listTools().map(result -> result.tools().stream()
                        .map(tool -> new McpToolInfo(tool.name(), tool.description()))
                        .toList()));
    }

    /**
     * 独立会话生命周期封装：Mono.defer 内建 client → initialize → action → doFinally closeGracefully。
     * Mono.timeout(CALL_TIMEOUT) 覆盖整个 initialize+action；subscribeOn(boundedElastic) 防止
     * 任何潜在阻塞落到事件循环线程（async client 本身非阻塞，此处为防御性）。
     *
     * @param bearerToken 非空时每个请求注入 Authorization: Bearer 头（admin 连通性测试用）；null 表示无鉴权
     * @param url url
     * @param action action
     * @return result
     */
    private <T> Mono<T> withSession(String url, String bearerToken, Function<McpAsyncClient, Mono<T>> action) {
        return Mono.defer(() -> {
                    McpAsyncClient client = buildClient(url, bearerToken);
                    return client.initialize()
                            .then(Mono.defer(() -> action.apply(client)))

                            // doFinally：complete/error/cancel（含 timeout）三种终止都关闭会话，
                            // closeGracefully 失败吞掉（尽力而为，不影响主结果/异常语义）
                            .doFinally(signal -> client.closeGracefully()
                                    .onErrorResume(e -> Mono.empty())
                                    .subscribe());
                })
                .timeout(CALL_TIMEOUT)
                .subscribeOn(Schedulers.boundedElastic());
    }

    private McpAsyncClient buildClient(String url, String bearerToken) {
        // SDK 的最终请求 URI = Utils.resolveUri(baseUri, endpoint) = baseUri.resolve(endpoint)，
        // 且 Builder.endpoint(...) 要求非空串。为完整保留配置里的路径（如 /mcp 或自定义路径），
        // 把 url 拆成 scheme://authority 作 baseUri、path(+query) 作 endpoint，避免默认 "/mcp" 覆盖。
        java.net.URI uri = java.net.URI.create(url);
        String baseUri = uri.getScheme() + "://" + uri.getAuthority();
        String path = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
            path = path + "?" + uri.getRawQuery();
        }
        HttpClientStreamableHttpTransport.Builder transportBuilder = HttpClientStreamableHttpTransport.builder(baseUri)
                .endpoint(path)
                .connectTimeout(CONNECT_TIMEOUT)

                // wealth-mcp 为 stateless_http + json_response 模式：每次 POST 自包含 JSON 应答，
                // 不需要服务端主动推送的 GET SSE 长连接流；关闭可避免无谓的 reconnect 与 405 噪声
                .resumableStreams(false);
        if (bearerToken != null && !bearerToken.isBlank()) {
            // 对齐 Python admin_mcp.py：api_token 非空 → Authorization: Bearer <token>
            transportBuilder.customizeRequest(rb -> rb.header("Authorization", "Bearer " + bearerToken));
        }
        HttpClientStreamableHttpTransport transport = transportBuilder.build();
        return io.modelcontextprotocol.client.McpClient.async(transport)
                .requestTimeout(CALL_TIMEOUT)
                .build();
    }

    /**
     * 解析 CallToolResult：取 content 中首个 text 块的 JSON（对齐 Python _call_tool 的
     * "for blk in result.content: if type=='text': json.loads(blk.text)"），再做 envelope 解包。
     * 无 text 块 → 抛普通 RuntimeException（对齐 Python RuntimeError，向上传播为 500，
     * <b>不</b>用 McpToolException——那样会被 detail/products 的 404/空结果分支误吞）。
     */
    private Map<String, Object> parseToolResult(String toolName, McpSchema.CallToolResult result) {
        List<McpSchema.Content> contents = result.content();
        if (contents != null) {
            for (McpSchema.Content content : contents) {
                if (content instanceof McpSchema.TextContent text) {
                    Object parsed;
                    try {
                        // 对齐 Python json.loads(blk.text)：非法 JSON 抛 ValueError 向上传播（500），
                        // 故此处 UncheckedIOException 不归类为 McpToolException
                        parsed = JsonUtils.mapper().readValue(text.text(), Object.class);
                    } catch (IOException e) {
                        throw new UncheckedIOException("MCP 工具 " + toolName + " 结果 JSON 解析失败", e);
                    }
                    return unwrapEnvelope(toolName, parsed);
                }
            }
        }

        // 对齐 Python _call_tool 末尾 raise RuntimeError(f"MCP 工具 {tool} 未返回文本结果")：
        // 该 RuntimeError 在 Python 里于 try 块之外抛出 → 向上传播（500），不落入 404/空结果分支
        throw new IllegalStateException("MCP 工具 " + toolName + " 未返回文本结果");
    }

    /**
     * envelope 解包（对齐 Python mcp_client.py 的 _data）：契约 {ok, data, source, updatedAt}（成功）
     * 或 {ok:false, errorCode, message}（失败，见 wealth-mcp/contract.py error_envelope）。
     * resp 非对象 或 ok 非 true → 抛 McpToolException（调用方决定 404/空结果语义）；
     * 成功 → 返回 data（缺失/非对象时 {}，对齐 Python "resp.get('data') or {}"）。
     */
    private Map<String, Object> unwrapEnvelope(String toolName, Object resp) {
        if (!(resp instanceof Map<?, ?> map)) {
            // 对齐 Python _data 的 not isinstance(resp, dict) 分支：message = resp 本身
            String message = resp == null ? "" : String.valueOf(resp);
            throw new McpToolException(null, toolName + ": " + (message.isEmpty() ? "调用失败" : message));
        }
        Object ok = map.get("ok");
        if (!(ok instanceof Boolean b && b)) {
            Object errorCode = map.get("errorCode");
            Object message = map.get("message");
            String messageText = message == null ? "" : String.valueOf(message);
            throw new McpToolException(
                    errorCode == null ? null : String.valueOf(errorCode),

                    // 对齐 Python f"{tool}: {message or '调用失败'}"
                    toolName + ": " + (messageText.isEmpty() ? "调用失败" : messageText));
        }
        Object data = map.get("data");
        if (data instanceof Map<?, ?> dataMap) {
            Map<String, Object> typed = new LinkedHashMap<>();

            // 保持 Jackson 解析出的 LinkedHashMap 键序（透传语义），仅做键类型收敛
            dataMap.forEach((k, v) -> typed.put(String.valueOf(k), v));
            return typed;
        }
        return new LinkedHashMap<>();
    }
}
