/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 手工集成测试（SmokeManualIT / IsolationManualIT）公共设施：以 HTTP 打**已运行的后端**，
 * 凭证一律从环境变量读取，代码与日志**绝不含任何 token 明文**（打印一律打码前 2 位 + ***）。
 *
 * <p>本类名不匹配 surefire 默认 includes（{@code *Test}/{@code Test*}/{@code *Tests}/{@code *TestCase}），
 * 也不会被 {@code -Dtest=*ManualIT} 命中，因此不会被当作测试独立运行。</p>
 *
 * <p>启用方式与前置条件见各 ManualIT 的 javadoc。缺凭证 / 后端不可达一律
 * {@link Assumptions#assumeTrue} 跳过，绝不在 CI 假失败。</p>
 */
final class ManualItSupport {
    /**
     * 被测后端基址（默认本机 8000，可用 WEALTHPILOT_IT_BASE_URL 覆盖）
     */
    static final String BASE_URL = env("WEALTHPILOT_IT_BASE_URL", "http://127.0.0.1:8000");

    /**
     * 后端鉴权 Bearer token（可能为 null；由 assumeBackendReady 决定是否跳过）
     */
    static final String TOKEN = System.getenv("WEALTHPILOT_API_TOKEN");

    static final ObjectMapper MAPPER = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private ManualItSupport() {
    }

    static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v;
    }

    static int envInt(String key, int fallback) {
        try {
            return Integer.parseInt(env(key, String.valueOf(fallback)));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * token 打码（前 2 位 + ***），严禁回显明文
     */
    static String maskedToken() {
        return TOKEN == null || TOKEN.length() < 2 ? "??" : TOKEN.substring(0, 2) + "***";
    }

    /**
     * 凭证缺失或后端不可达 → 跳过整条 IT，绝不假失败
     */
    static void assumeBackendReady() {
        Assumptions.assumeTrue(TOKEN != null && !TOKEN.isBlank(),
                "未注入 WEALTHPILOT_API_TOKEN，跳过（启用见各 ManualIT javadoc）");
        try {
            HttpResult h = get("/api/health");
            Assumptions.assumeTrue(h.status() == 200,
                    "后端 " + BASE_URL + "/api/health 未返回 200（是否已启动？），跳过");
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "后端 " + BASE_URL + " 不可达：" + e + "，跳过");
        }
    }

    /**
     * HTTP 结果值对象
     */
    record HttpResult(int status, String body) {
    }

    private static HttpRequest.Builder baseReq(String path) {
        return HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + path))

                // 该 timeout 只约束“收到响应头”阶段；SSE body 流式读取由其自身 EOF 结束
                .timeout(Duration.ofSeconds(120));
    }

    static HttpResult get(String path) throws Exception {
        HttpRequest req = baseReq(path)
                .header("Authorization", "Bearer " + TOKEN)
                .GET().build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        return new HttpResult(resp.statusCode(), resp.body());
    }

    /**
     * 不带 Authorization 头（专测 401）
     */
    static HttpResult getNoAuth(String path) throws Exception {
        HttpRequest req = baseReq(path).GET().build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        return new HttpResult(resp.statusCode(), resp.body());
    }

    /**
     * POST JSON（jsonBody 为 null → "{}"，供 test/ping 这类无体端点复用）
     */
    static HttpResult post(String path, Object jsonBody) throws Exception {
        String body = jsonBody == null ? "{}" : MAPPER.writeValueAsString(jsonBody);
        HttpRequest req = baseReq(path)
                .header("Authorization", "Bearer " + TOKEN)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        return new HttpResult(resp.statusCode(), resp.body());
    }

    /**
     * 读取一条 SSE 流为帧列表。data-only（前端只解析 data: 行），每行 data: 后是一段 JSON。
     * 服务端在 done 帧后 complete() 关流 → ofLines() 的 Stream 到达 EOF 自然结束。
     *
     * @param method   "POST"（chat，带 JSON 体）或 "GET"（first-impression/stream）
     * @param path     端点路径
     * @param jsonBody POST 体（GET 传 null）
     */
    static List<Map<String, Object>> sse(String method, String path, Object jsonBody) throws Exception {
        HttpRequest.Builder b = baseReq(path)
                .header("Authorization", "Bearer " + TOKEN)
                .header("Accept", "text/event-stream")

                // chat emitter 超时 600s，这里给足收到响应头的余量（body 流式不受此约束）
                .timeout(Duration.ofSeconds(650));
        if ("POST".equals(method)) {
            String body = jsonBody == null ? "{}" : MAPPER.writeValueAsString(jsonBody);
            b = b.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
        } else {
            b = b.GET();
        }
        HttpResponse<Stream<String>> resp = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofLines());
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("SSE " + path + " HTTP " + resp.statusCode());
        }
        List<Map<String, Object>> frames = new ArrayList<>();
        resp.body().forEach(line -> {
            if (line == null) {
                return;
            }
            String t = line.trim();
            if (!t.startsWith("data:")) {
                return;
            }
            String payload = t.substring("data:".length()).trim();
            if (payload.isEmpty() || "[DONE]".equals(payload)) {
                return;
            }
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> m = MAPPER.readValue(payload, Map.class);
                frames.add(m);
            } catch (Exception ignore) {
                // 非 JSON 的心跳/注释行忽略
            }
        });
        return frames;
    }

    static List<Map<String, Object>> chat(String sessionId, String message) throws Exception {
        return sse("POST", "/api/sessions/" + sessionId + "/chat", Map.of("message", message));
    }

    static List<Map<String, Object>> impression(int customerId) throws Exception {
        return sse("GET", "/api/customers/" + customerId + "/first-impression/stream", null);
    }

    /**
     * 聚合帧序列里所有人类可读文本：text/reasoning 的 text、final 的 content、
     * tool_call(end) 的 preview、error 帧的 error 键（服务端 SseStreamPump.errorFrame 产出
     * {type:error,error:...}，前端 api.ts 同读 d.error——勿写 "message"）。
     * rail 拦截文案经 tool_result → tool_call end preview 回流（见 AgentEventMapper），
     * 因此这里能确定性捕获“已拦截（跨客户访问）”。
     */
    static String aggregateText(List<Map<String, Object>> frames) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> f : frames) {
            Object type = f.get("type");
            if (type == null) {
                continue;
            }
            switch (String.valueOf(type)) {
                case "text", "reasoning" -> appendIfPresent(sb, f.get("text"));
                case "final" -> appendIfPresent(sb, f.get("content"));
                case "error" -> appendIfPresent(sb, f.get("error"));
                case "tool_call" -> {
                    Object tool = f.get("tool");
                    if (tool instanceof Map<?, ?> tm) {
                        appendIfPresent(sb, tm.get("preview"));
                    }
                }
                default -> {
                }
            }
        }
        return sb.toString();
    }

    private static void appendIfPresent(StringBuilder sb, Object v) {
        if (v != null) {
            sb.append(v).append('\n');
        }
    }

    static boolean hasFrameType(List<Map<String, Object>> frames, String type) {
        return frames != null && frames.stream().anyMatch(f -> type.equals(String.valueOf(f.get("type"))));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(String json) throws Exception {
        return MAPPER.readValue(json, Map.class);
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> asList(String json) throws Exception {
        return MAPPER.readValue(json, List.class);
    }

    /**
     * 从 summary 响应提取 customer.CUST_NAME（大小写不敏感回退），用于泄漏断言；提取不到 → Optional.empty()
     */
    static Optional<String> customerNameFromSummary(String summaryJson) throws Exception {
        Map<String, Object> root = asMap(summaryJson);
        Object c = root.get("customer");
        if (c instanceof Map<?, ?> cm) {
            for (Map.Entry<?, ?> e : cm.entrySet()) {
                if ("cust_name".equalsIgnoreCase(String.valueOf(e.getKey())) && e.getValue() != null) {
                    return Optional.of(String.valueOf(e.getValue()));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * 按 role 拼接消息内容（用于“assistant 落库不含对方数据”断言）
     */
    static String concatContentByRole(List<Map<String, Object>> msgs, String role) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> m : msgs) {
            if (role.equals(m.get("role")) && m.get("content") != null) {
                sb.append(m.get("content")).append('\n');
            }
        }
        return sb.toString();
    }
}
