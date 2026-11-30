/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.gateway.route.LlmParams;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 远程形态标准客户端（M2 收编，设计 §3.7 下发模式）——A2A 子智能体调 lead LLM 代理
 * （/api/llm/chat 与 /api/llm/chat/stream）的统一 HTTP 客户端，纯 JDK 无 Spring 依赖，
 * 供 dd 等子智能体复用（原 dd LlmProxyClient 的 HTTP/SSE/重试内核收编于此）。
 * 
 * <p><b>凭证零落地</b>：本客户端不持密钥，不传 apiKey——lead 按岗位选模型调上游；
 * 调用方经 {@link CredentialSupplier} 提供 agentId/secret 请求头（未就绪返回 null 走内网信任）。
 * 
 * <p><b>沿用血泪经验</b>：强制 HTTP/1.1——默认版本下 JDK client 与 lead 协商 HTTP/2，
 * 4 路并发子报告流复用同一条连接，连接级 RST 会 1~3ms 内同时打死全部流（日志多次复现
 * 4 路同毫秒 Connection reset）；HTTP/1.1 每路独立连接，单路 reset 不再连坐。
 * 超时：同步 200s（&gt; lead 侧 180s，lead 先断返回错误）、流式 600s（覆盖综合报告 260s+）。
 *
 * @since v1.0.0
 */
public final class ProxyChatClient {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(ProxyChatClient.class);

    private final String chatUrl;
    private final String streamUrl;
    private final CredentialSupplier credentials;

    // 强制 HTTP/1.1：默认版本下 JDK client 与 lead 协商 HTTP/2，多路并发流复用同一条连接，
    // 连接级 RST 会 1~3ms 内同时打死全部流；HTTP/1.1 每路独立连接，单路 reset 不再连坐。
    private final java.net.http.HttpClient httpClient = java.net.http.HttpClient.newBuilder()
            .version(java.net.http.HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10)).build();

    public ProxyChatClient(String leadBaseUrl, CredentialSupplier credentials) {
        String base = leadBaseUrl == null ? "" : leadBaseUrl.trim();
        if (base.endsWith("/registry")) {
            base = base.substring(0, base.length() - "/registry".length());
        }
        this.chatUrl = base + "/api/llm/chat";
        this.streamUrl = base + "/api/llm/chat/stream";
        this.credentials = credentials;
    }

    /** agentId/secret 请求头快照（lead AutoRegistrar 注册成功后可提供；未就绪传 null）。 */
    public record Credentials(String agentIdHeader, String agentId, String secretHeader, String secret) {}

    /** 凭证供给：返回 null 表示本次不带凭证头（内网信任兜底）。 */
    @FunctionalInterface
    public interface CredentialSupplier {
        /**
         * 获取。
         *
         * @return 返回获取的结果。
         */
        Credentials get();
    }

    /**
     * 一次代理调用请求。temperature null 走代理默认（0.1 惯例）；params 非空时整体透传为
     * body.params（请求级参数入口，lead 侧经合并链归并；temperature 为 params.temperature
     * 的兼容快捷方式——两者都给时 params 优先）。
     */
    public record ProxyRequest(String agentId, String role, String modelId,
                                String system, String user, Double temperature, LlmParams params) {
        /**
         * 6 参旧构造（存量调用点零改动）。 
         *
         * @param agentId 智能体ID。
         * @param role 岗位。
         * @param modelId 模型ID。
         * @param system 系统。
         * @param user 用户。
         * @param temperature 温度。
         */
        public ProxyRequest(String agentId, String role, String modelId,
                            String system, String user, Double temperature) {
            this(agentId, role, modelId, system, user, temperature, null);
        }
    }

    /** 代理不可用异常——调用方据此返回"模型不可用"话术，不继续流水线。 */
    public static class ProxyChatException extends RuntimeException {
        public ProxyChatException(String message) {
            super(message);
        }
        public ProxyChatException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * 同步调 LLM 生成文本。
     *
     * @param req 请求。
     * @return LLM 产出文本（content）；失败抛 {@link ProxyChatException}
     */
    public String chat(ProxyRequest req) {
        long start = System.nanoTime();
        try {
            String body = MAPPER.writeValueAsString(payload(req));
            java.net.http.HttpResponse<String> resp = send(chatUrl, body, Duration.ofSeconds(200),
                    java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 401) {
                throw new ProxyChatException("LLM 代理返回 401（agentId=" + req.agentId() + " 未注册或离线）");
            }
            if (resp.statusCode() != 200) {
                throw new ProxyChatException("LLM 代理调用失败 HTTP " + resp.statusCode()
                        + ": " + truncate(resp.body(), 200));
            }
            JsonNode root = MAPPER.readTree(resp.body());
            if (root.has("error") && !root.get("error").isNull()) {
                throw new ProxyChatException("LLM 代理返回错误: " + root.get("error").asText());
            }
            return root.path("content").asText("").trim();
        } catch (ProxyChatException e) {
            throw e;
        } catch (IOException | InterruptedException | IllegalArgumentException e) {
            // 边界兜底：HTTP 调用（IO/中断/URL）+ 响应解析（JSON）
            throw new ProxyChatException("LLM 调用异常: " + e.getMessage(), e);
        } finally {
            logReturn("chat", start);
        }
    }

    /**
     * 流式调 LLM：逐 token 推给 tokenSink（供写作层打字机式输出），返回完整拼接文本。
     * <p>解析 event:token 的 content；event:error 抛异常。计 0-token 失败自动重试一次
     * （连接级 RST 等前端尚未见内容的失败；已推过 token 则重试会让正文重复，直接降级不重试）。
     *
     * @param req 请求。
     * @param tokenSink 令牌接收器。
     * @return 完整拼接文本（供写作层返回 + 落库）；失败抛 {@link ProxyChatException}
     */
    public String chatStream(ProxyRequest req, Consumer<String> tokenSink) {
        return chatStream(req, tokenSink, null);
    }

    /**
     * 流式调 LLM（批1 出口）：tokenSink 收正文 token；thinkingSink 非空时收思考增量
     * （event:thinking 的 content）。重试语义同 2 参重载（已推 token 后失败不重试）。
     *
     * @param req 请求。
     * @param tokenSink 令牌接收器。
     * @param thinkingSink 思考接收器。
     * @return 返回处理结果。
     */
    public String chatStream(ProxyRequest req, Consumer<String> tokenSink, Consumer<String> thinkingSink) {
        long start = System.nanoTime();
        java.util.concurrent.atomic.AtomicInteger pushed = new java.util.concurrent.atomic.AtomicInteger();
        Consumer<String> countingSink = t -> {
            pushed.incrementAndGet();
            tokenSink.accept(t);
        };
        try {
            return doChatStream(req, countingSink, thinkingSink, start);
        } catch (IOException | InterruptedException | IllegalArgumentException | ProxyChatException first) {
            // 边界兜底：SSE 流消费失败，按是否已推 token 决定重试
            if (pushed.get() > 0) {
                throw asProxyException(first, start);
            }
            log.warn("ProxyChatClient chatStream 0-token failed, auto retry once: elapsed={}ms, err={}",
                    (System.nanoTime() - start) / 1_000_000, first.getMessage());
            try {
                return doChatStream(req, countingSink, thinkingSink, start);
            } catch (IOException | InterruptedException | IllegalArgumentException | ProxyChatException second) {
                // 边界兜底：重试仍失败，统一包装为 ProxyChatException
                log.warn("ProxyChatClient chatStream retry still failed: elapsed={}ms, err={}",
                        (System.nanoTime() - start) / 1_000_000, second.getMessage());
                throw asProxyException(second, start);
            }
        }
    }

    /**
     * 单次流式调用：建请求→发送→读 SSE。 
     *
     * @param req 请求。
     * @param tokenSink 令牌接收器。
     * @param thinkingSink 思考接收器。
     * @param start 开始。
     * @return 返回处理结果。
     * @throws IOException 请求体序列化或 SSE 读取失败。
     * @throws InterruptedException HTTP 调用被中断。
     */
    private String doChatStream(ProxyRequest req, Consumer<String> tokenSink, Consumer<String> thinkingSink,
                                long start) throws IOException, InterruptedException {
        String body = MAPPER.writeValueAsString(payload(req));
        java.net.http.HttpResponse<java.io.InputStream> resp = send(streamUrl, body, Duration.ofSeconds(600),
                java.net.http.HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() == 401) {
            throw new ProxyChatException("LLM 流式代理返回 401（agentId=" + req.agentId() + " 未注册或离线）");
        }
        if (resp.statusCode() != 200) {
            String err = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
            throw new ProxyChatException("LLM 流式代理调用失败 HTTP " + resp.statusCode() + ": " + truncate(err, 200));
        }
        return readStreamSse(resp.body(), tokenSink, thinkingSink, start);
    }

    // ===================== 内部 =====================

    private Map<String, Object> payload(ProxyRequest req) {
        Map<String, Object> bodyMap = new LinkedHashMap<>();
        bodyMap.put("agentId", req.agentId());
        if (req.role() != null && !req.role().isBlank()) {
            bodyMap.put("role", req.role());
        }
        bodyMap.put("messages", java.util.List.of(
                Map.of("role", "system", "content", req.system() == null ? "" : req.system()),
                Map.of("role", "user", "content", req.user() == null ? "" : req.user())));
        bodyMap.put("temperature", req.temperature() == null ? 0.1 : req.temperature());
        // 请求级参数入口（批1）：LlmParams 整体透传为 body.params（lead 侧 LlmProxyController
        // 解析归并；temperature 是 params.temperature 的兼容快捷方式，两者都给时 params 优先）
        if (req.params() != null) {
            java.util.Map<String, Object> pm = req.params().toMap();
            if (!pm.isEmpty()) {
                bodyMap.put("params", pm);
            }
        }
        if (req.modelId() != null && !req.modelId().isBlank()) {
            bodyMap.put("modelId", req.modelId());
        }
        return bodyMap;
    }

    private <T> java.net.http.HttpResponse<T> send(String url, String body, Duration timeout,
                                                   java.net.http.HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        java.net.http.HttpRequest.Builder rb = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(url))
                .header("Content-Type", "application/json")
                .timeout(timeout)
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        Credentials c = credentials != null ? credentials.get() : null;
        if (c != null && c.agentIdHeader() != null && c.secretHeader() != null) {
            rb.header(c.agentIdHeader(), c.agentId());
            rb.header(c.secretHeader(), c.secret());
        }
        return httpClient.send(rb.build(), handler);
    }

    /**
     * 读 lead SSE 流：token → tokenSink（进正文）；thinking → thinkingSink（不进正文）；error 抛异常。 
     *
     * @param body 请求体。
     * @param tokenSink 令牌接收器。
     * @param thinkingSink 思考接收器。
     * @param start 开始。
     * @return 返回处理结果。
     * @throws IOException SSE 读取或 JSON 解析失败。
     */
    private String readStreamSse(java.io.InputStream body, Consumer<String> tokenSink,
                                 Consumer<String> thinkingSink, long start) throws IOException {
        StringBuilder full = new StringBuilder();
        String currentEvent = null;
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(body, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("event:")) {
                    currentEvent = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    String data = line.substring(5).trim();
                    if (data.isEmpty()) {
                        currentEvent = null;
                        continue;
                    }
                    Optional<String> content = extractSseData(currentEvent, data);
                    if (content.isPresent()) {
                        full.append(content.get());
                        tokenSink.accept(content.get());
                        currentEvent = null;
                        continue;
                    }
                    Optional<String> think = extractThinkingData(currentEvent, data);
                    if (think.isPresent() && thinkingSink != null) {
                        thinkingSink.accept(think.get());
                    }
                    currentEvent = null;
                } else {
                    // 其余行（id:/retry:/SSE 注释行与空行事件分隔符）不携带业务数据，直接跳过
                    log.debug("ProxyChatClient SSE non-data line (id/retry/comment/blank separator), skipped");
                }
            }
        }
        logReturn("chatStream", start);
        return full.toString();
    }

    /**
     * event:thinking 的 data 解析（{"content":"…"}）；非 thinking 事件返回 {@link Optional#empty()}。 
     *
     * @param event 事件。
     * @param data 数据。
     * @return 思考内容；非 thinking 事件返回空 Optional。
     * @throws IOException JSON 解析失败。
     */
    private Optional<String> extractThinkingData(String event, String data) throws IOException {
        if (!"thinking".equals(event)) {
            return Optional.empty();
        }
        return Optional.of(MAPPER.readTree(data).path("content").asText(""));
    }

    /**
     * 按 SSE 事件名解析 data：token 取 content 推送；error 抛异常；done/其他返回 {@link Optional#empty()}。 
     *
     * @param event 事件。
     * @param data 数据。
     * @return token 内容；非 token/error 事件返回空 Optional。
     * @throws IOException JSON 解析失败。
     */
    private Optional<String> extractSseData(String event, String data) throws IOException {
        if ("token".equals(event)) {
            return Optional.of(MAPPER.readTree(data).path("content").asText(""));
        }
        if ("error".equals(event)) {
            String err = MAPPER.readTree(data).path("error").asText("未知错误");
            throw new ProxyChatException("LLM 流式上游错误: " + err);
        }
        return Optional.empty();
    }

    private void logReturn(String op, long start) {
        log.info("ProxyChatClient {} returned: elapsed={}ms", op, (System.nanoTime() - start) / 1_000_000);
    }

    private ProxyChatException asProxyException(Exception e, long start) {
        if (e instanceof ProxyChatException pe) {
            log.warn("ProxyChatClient chatStream failed: elapsed={}ms, err={}",
                    (System.nanoTime() - start) / 1_000_000, pe.getMessage());
            return pe;
        }
        log.warn("ProxyChatClient chatStream exception: elapsed={}ms, err={}",
                (System.nanoTime() - start) / 1_000_000, e.getMessage());
        return new ProxyChatException("LLM 流式调用异常: " + e.getMessage(), e);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "[null]";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
