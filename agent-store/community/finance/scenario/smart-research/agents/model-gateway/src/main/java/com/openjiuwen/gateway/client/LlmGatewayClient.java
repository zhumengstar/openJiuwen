/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.gateway.config.ModelConfigEntity;
import com.openjiuwen.gateway.config.TokenRecorder;
import com.openjiuwen.gateway.config.TokenRecorder.TokenFailure;
import com.openjiuwen.gateway.config.TokenRecorder.TokenUsage;
import com.openjiuwen.gateway.format.ApiFormatRegistry;
import com.openjiuwen.gateway.format.ApiFormatSpec;
import com.openjiuwen.gateway.format.PayloadTranslator;
import com.openjiuwen.gateway.route.CredentialDecrypter;
import com.openjiuwen.gateway.route.LlmParams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * LLM 网关客户端（M2 收编）——/api/llm/chat 代理通道的上游转发 + SSE 透传 + 记账。
 * M1 前逻辑在 lead LlmProxyController（RestTemplate 同步 + JDK 流式），收编后 controller
 * 只剩鉴权 + 选模型 + SSE emitter 推送，HTTP 转发/usage 解析/失败分类/记账全部在本类。
 * 
 * <p><b>记账维度</b>：agentId + role（调用方岗位）+ routeKey="proxy"（代理通道标记，与直连通道
 * 的 P1.planner/P3.writer 等路由键区分）+ provider（model_config 供应商列）。
 * 
 * <p><b>沿用两条血泪经验</b>（原实现注释原样保留语义）：
 * <ul>
 *   <li>流式强制 HTTP/1.1——默认版本下 JDK client 与上游协商 HTTP/2，多路并发流复用同一条连接，
 *       连接级 RST 会 1~3ms 内同时打死全部流；HTTP/1.1 每路独立连接，单路 reset 不再连坐。</li>
 *   <li>超时配比：同步 read 上限 180s（长报告子智能体稳定超 90s），流式总超时 600s（覆盖综合报告
 *       260s+ 与上游慢响应），且 180s/600s &lt; 调用方 200s 客户端超时——lead 先断返回错误，
 *       不致 lead 线程被调用方超时后仍挂着。</li>
 * </ul>
 * 
 * <p><b>上游需是 OpenAI 兼容端点</b>：messages 透传不硬解析 content 结构（文本/多模态留口子）。
 *
 * @since v1.0.0
 */
public final class LlmGatewayClient {
    /** 代理通道 route_key 标记——token_usage.route_key 上与直连路由键（P1.planner 等）区分。 */
    public static final String ROUTE_KEY_PROXY = "proxy";

    /** 代理通道温度兜底（原 controller 0.0 默认显式化为网关常量——默认值不漂移）。 */
    public static final double PROXY_DEFAULT_TEMPERATURE = 0.0;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Logger log = LoggerFactory.getLogger(LlmGatewayClient.class);

    // 调上游 LLM 的共享 HttpClient：加 timeout 避免上游慢响应时 lead 线程无限挂起。
    // 强制 HTTP/1.1：默认版本下 JDK client 与上游协商 HTTP/2，4 路并发子报告流复用同一条连接，
    // 连接级 RST 会 1~3ms 内同时打死全部流（日志多次复现 4 路同毫秒 Connection reset by peer）；
    // HTTP/1.1 每路流独立 TCP 连接，单路 reset 不再连坐。
    private final java.net.http.HttpClient httpClient = java.net.http.HttpClient.newBuilder()
            .version(java.net.http.HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10)).build();

    private final TokenRecorder recorder;
    private final CredentialDecrypter decrypter;

    public LlmGatewayClient(TokenRecorder recorder, CredentialDecrypter decrypter) {
        this.recorder = recorder;
        this.decrypter = decrypter;
    }

    /** 上游模型装配：model_config 行解密后的调用要素（provider 供记账）。 */
    public record UpstreamModel(String model, String apiKey, String apiBase, String provider) {}

    /** 调用方上下文：记账 agentId + 岗位（框架侧反查的 effectiveRole）。 */
    /** 代理通道记账上下文：sessionId（MR-2 加，=lead conversationId，token_usage 按会话聚合）+ 调用方 + 岗位。 */
    public record CallContext(String sessionId, String agentId, String role) {}

    /**
     * 同步调用结果。reasoningContent=思考内容（message.reasoning_content；无思考模型/未开思考为 null，
     * generic 格式也尽力读，读不到自然无值）。
     */
    public record ChatResult(String content, String reasoningContent, String model,
                            int promptTokens, int completionTokens, int totalTokens) {
        /**
         * 5 参旧构造（存量调用点零改动）。 
         *
         * @param content 内容。
         * @param model 模型。
         * @param promptTokens 参数 promptTokens。
         * @param completionTokens 参数 completionTokens。
         * @param totalTokens 参数 totalTokens。
         */
        public ChatResult(String content, String model, int promptTokens, int completionTokens, int totalTokens) {
            this(content, null, model, promptTokens, completionTokens, totalTokens);
        }
    }

    /**
     * 流式回调：onToken 逐 delta.content；onThinking 逐 delta.reasoning_content（批1 新增，
     * 顺序与 token 帧序一致）；onDone 正常结束；onError 失败结束。
     */
    public interface StreamListener {
        /**
         * 执行 onToken 相关逻辑。
         *
         * @param token 令牌。
         */
        void onToken(String token);

        /**
         * 执行 onDone 相关逻辑。
         *
         * @param model 模型。
         * @param totalTokens 参数 totalTokens。
         */
        void onDone(String model, int totalTokens);

        /**
         * 执行 onError 相关逻辑。
         *
         * @param message 消息。
         */
        void onError(String message);

        /**
         * 思考增量（delta.reasoning_content）：默认空实现兼容存量监听者；思考帧与正文帧按上游帧序回调。 
         *
         * @param delta 参数 delta。
         */
        default void onThinking(String delta) { }
    }

    /**
     * 同步代理聊天：调上游 chat/completions，解析 content+usage，记账后返回。
     * 失败（上游非 200 / 超时 / 解析失败）已记 failed 账后抛 {@link LlmGatewayException}。
     * 
     * <p>批1：temperature 参数升级为 {@link LlmParams}（统一参数模型），payload 经
     * {@link PayloadTranslator} 按「接口格式」翻译（思考三态/effort/budget/token 字段名/范围钳制）；
     * 格式判定 provider 列优先、apiBase 探测兜底（存量行 provider 失真不影响正确性）。
     * 温度兜底：params.temperature null → {@link #PROXY_DEFAULT_TEMPERATURE}。
     *
     * @param chosen 已选。
     * @param messages 消息。
     * @param params 参数。
     * @param ctx 上下文。
     * @return 返回处理结果。
     */
    public ChatResult chat(ModelConfigEntity chosen, Object messages, LlmParams params, CallContext ctx) {
        UpstreamModel upstream = new UpstreamModel(chosen.getModel(), decrypter.decrypt(chosen.getApiKeyEncrypted()),
                chosen.getApiBase(), chosen.getProvider());
        Map<String, Object> payload = buildChatPayload(chosen, upstream, messages, params);
        try {
            java.net.http.HttpResponse<String> resp = sendChatRequest(upstream, payload);
            if (resp.statusCode() != 200) {
                String errorType = classifyByStatus(resp.statusCode());
                recordFailure(ctx, upstream, errorType, truncate(resp.body(), 500).orElse(""));
                throw new LlmGatewayException("上游 HTTP " + resp.statusCode() + ": "
                        + truncate(resp.body(), 300).orElse(""));
            }

            JsonNode root = MAPPER.readTree(resp.body());
            JsonNode usage = root.path("usage");
            int promptTokens = usage.path("prompt_tokens").asInt(0);
            int completionTokens = usage.path("completion_tokens").asInt(0);
            int totalTokens = usage.path("total_tokens").asInt(0);

            // 记 token 用量（成功路径）
            recordSuccess(ctx, upstream, promptTokens, completionTokens, totalTokens);
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            String reasoning = root.path("choices").path(0).path("message").path("reasoning_content").asText(null);
            return new ChatResult(content, reasoning, upstream.model(), promptTokens, completionTokens, totalTokens);
        } catch (LlmGatewayException e) {
            throw e;
        } catch (IOException | InterruptedException | IllegalArgumentException e) {
            // 失败也落库：记 status=failed + errorType + errorMessage，便于管理后台看模型成功率/失败率
            recordFailure(ctx, upstream, classify(e), truncate(e.getMessage(), 500).orElse(""));
            throw new LlmGatewayException(e.getMessage(), e);
        }
    }

    /**
     * 构造 chat/completions 请求体：model/messages 基础字段 + 格式翻译参数段
     * （透传 messages 不硬解析 content 结构）。
     *
     * @param chosen 已选模型配置。
     * @param upstream 上游模型信息。
     * @param messages 消息体。
     * @param params 统一参数模型。
     * @return 请求体字段。
     */
    private Map<String, Object> buildChatPayload(ModelConfigEntity chosen, UpstreamModel upstream, Object messages,
            LlmParams params) {
        LlmParams effective = params != null ? params : LlmParams.EMPTY;
        if (effective.temperature() == null) {
            effective = effective.withTemperature(PROXY_DEFAULT_TEMPERATURE);
        }
        ApiFormatSpec spec = ApiFormatRegistry.forModelConfig(chosen.getProvider(), chosen.getApiBase(),
                chosen.getModel());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", upstream.model());
        com.openjiuwen.gateway.format.PayloadTranslator.TranslationResult tr =
                PayloadTranslator.apply(payload, effective, spec, upstream.model());
        if (!tr.warnings().isEmpty()) {
            log.warn("LlmGatewayClient format translation warning ({}): {}",
                spec.id(), String.join("; ", tr.warnings()));
        }
        payload.put("messages", messages);
        return payload;
    }

    /**
     * 发送同步 chat/completions 请求。
     *
     * @param upstream 上游模型信息。
     * @param payload 请求体字段。
     * @return 上游响应。
     * @throws IOException IO 异常。
     * @throws InterruptedException 线程中断。
     */
    private java.net.http.HttpResponse<String> sendChatRequest(UpstreamModel upstream, Map<String, Object> payload)
            throws IOException, InterruptedException {
        String url = upstream.apiBase().replaceAll("/+$", "") + "/chat/completions";
        java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(url))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + upstream.apiKey())
                // 同步总超时 180s：长报告子智能体稳定超 90s，给足时间；小于调用方 200s 客户端超时，
                // lead 先断返回错误，不致 lead 线程被调用方超时后仍挂着。
                .timeout(Duration.ofSeconds(180))
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(payload),
                        StandardCharsets.UTF_8))
                .build();
        return httpClient.send(req,
                java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /**
     * 成功路径记 token 用量；记账失败不阻断响应。
     *
     * @param ctx 调用上下文。
     * @param upstream 上游模型信息。
     * @param promptTokens 输入 token 数。
     * @param completionTokens 输出 token 数。
     * @param totalTokens 总 token 数。
     */
    private void recordSuccess(CallContext ctx, UpstreamModel upstream, int promptTokens, int completionTokens,
            int totalTokens) {
        try {
            recorder.record(new TokenUsage(ctx.sessionId(), ctx.agentId(), ctx.role(), upstream.model(),
                    ROUTE_KEY_PROXY, upstream.provider(), promptTokens, completionTokens, totalTokens));
        } catch (DataAccessException ex) {
            // 记账失败不阻断响应（与原 recordUsage 的容错一致）
        }
    }

    /**
     * 流式代理聊天（阻塞式）：调上游 stream:true + include_usage，逐 delta.content 回调
     * {@link StreamListener#onToken}，最后一帧 usage 记账后回调 onDone；失败已记 failed 账后回调
     * onError。调用方（controller）自带异步执行器，本方法在调用线程上阻塞直到流结束。
     *
     * @param chosen 已选。
     * @param messages 消息。
     * @param params 参数。
     * @param ctx 上下文。
     * @param listener 监听器。
     */
    public void chatStream(ModelConfigEntity chosen, Object messages, LlmParams params,
                           CallContext ctx, StreamListener listener) {
        UpstreamModel upstream = new UpstreamModel(chosen.getModel(), decrypter.decrypt(chosen.getApiKeyEncrypted()),
                chosen.getApiBase(), chosen.getProvider());
        LlmParams effective = params != null ? params : LlmParams.EMPTY;
        if (effective.temperature() == null) {
            effective = effective.withTemperature(PROXY_DEFAULT_TEMPERATURE);
        }
        ApiFormatSpec spec = ApiFormatRegistry.forModelConfig(chosen.getProvider(), chosen.getApiBase(),
                chosen.getModel());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", upstream.model());
        PayloadTranslator.TranslationResult tr =
                PayloadTranslator.apply(payload, effective, spec, upstream.model());
        if (!tr.warnings().isEmpty()) {
            log.warn("LlmGatewayClient format translation warning ({}): {}",
                spec.id(), String.join("; ", tr.warnings()));
        }
        payload.put("messages", messages);
        payload.put("stream", true);
        payload.put("stream_options", Map.of("include_usage", true));
        try {
            String url = upstream.apiBase().replaceAll("/+$", "") + "/chat/completions";
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + upstream.apiKey())
                    .timeout(Duration.ofSeconds(
                            600))  // 流式总超时：覆盖综合报告 260s+ 与上游慢响应（JDK timeout 含流式读取；日志复现子报告 300s 超时失败，放宽到 600s）
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(payload),
                            StandardCharsets.UTF_8))
                    .build();
            java.net.http.HttpResponse<java.io.InputStream> resp = httpClient.send(req,
                    java.net.http.HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() != 200) {
                String err = readAll(resp.body());
                recordFailure(ctx, upstream, classifyByStatus(resp.statusCode()), truncate(err, 500).orElse(""));
                listener.onError("上游 HTTP " + resp.statusCode());
                return;
            }
            streamSseDelta(upstream, ctx, resp.body(), listener);
        } catch (IOException | InterruptedException | IllegalArgumentException e) {
            // 边界兜底：HTTP 调用（IO/中断/URL）+ SSE 流解析（JSON）
            recordFailure(ctx, upstream, classify(e), truncate(e.getMessage(), 500).orElse(""));
            listener.onError("LLM 流式调用失败: " + e.getMessage());
        }
    }

    /**
     * 读上游 SSE 流：逐 delta.content 回调 token；最后一帧 usage 记账；结束回调 done。 
     *
     * @param upstream 上游。
     * @param ctx 上下文。
     * @param body 请求体。
     * @param listener 监听器。
     * @throws IOException SSE 流读取或 JSON 解析失败。
     */
    private void streamSseDelta(UpstreamModel upstream, CallContext ctx,
                                java.io.InputStream body, StreamListener listener) throws IOException {
        int prompt = 0;
        int completion = 0;
        int total = 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) {
                    continue;
                }
                JsonNode root = MAPPER.readTree(data);
                JsonNode deltaObj = root.path("choices").path(0).path("delta");
                // 思考帧与正文帧按上游帧序回调（reasoning_content 为 deepseek/glm/qwen 统一响应字段名）
                JsonNode reasoning = deltaObj.path("reasoning_content");
                if (!reasoning.isMissingNode() && !reasoning.isNull() && !reasoning.asText().isEmpty()) {
                    listener.onThinking(reasoning.asText());
                }
                JsonNode content = deltaObj.path("content");
                if (!content.isMissingNode() && !content.isNull() && !content.asText().isEmpty()) {
                    listener.onToken(content.asText());
                }
                JsonNode usage = root.path("usage");
                if (!usage.isMissingNode() && !usage.isNull()) {
                    prompt = usage.path("prompt_tokens").asInt(0);
                    completion = usage.path("completion_tokens").asInt(0);
                    total = usage.path("total_tokens").asInt(0);
                }
            }
        }
        try {
            recorder.record(new TokenUsage(ctx.sessionId(), ctx.agentId(), ctx.role(), upstream.model(),
                    ROUTE_KEY_PROXY, upstream.provider(), prompt, completion, total));
        } catch (DataAccessException ex) {
            // 记账失败不阻断流结束
        }
        listener.onDone(upstream.model(), total);
    }

    /**
     * 失败记账（error_message 截断 500，防 VARCHAR 溢出；记账自身失败仅告警不抛）。 
     *
     * @param ctx 上下文。
     * @param upstream 上游。
     * @param errorType 错误类型。
     * @param errorMessage 错误消息。
     */
    private void recordFailure(CallContext ctx, UpstreamModel upstream, String errorType, String errorMessage) {
        try {
            recorder.recordFailure(new TokenFailure(ctx.sessionId(), ctx.agentId(), ctx.role(), upstream.model(),
                    ROUTE_KEY_PROXY, upstream.provider(), errorType, errorMessage));
        } catch (DataAccessException ex) {
            // 记账失败不影响主流程
        }
    }

    /**
     * 按 HTTP 状态码归一 error_type（语义与原 RestTemplate 分类对齐：429/5xx/client_4xx）。 
     *
     * @param statusCode 状态编码。
     * @return 返回处理结果。
     */
    private static String classifyByStatus(int statusCode) {
        if (statusCode == 429) {
            return "429";
        }
        if (statusCode >= 500) {
            return "5xx";
        }
        if (statusCode >= 400) {
            return "client_4xx";
        }
        return "other";
    }

    /**
     * 按 JDK HttpClient 异常归一 error_type（对齐原 RestTemplate 分类词汇：timeout/connection/other）。 
     *
     * @param e 异常。
     * @return 返回处理结果。
     */
    private static String classify(Exception e) {
        if (e == null) {
            return "other";
        }
        // HttpConnectTimeoutException extends HttpTimeoutException，connect 超时也归 timeout（与原
        // RestTemplate SocketTimeoutException cause 分类一致）
        if (e instanceof HttpTimeoutException) {
            return "timeout";
        }
        Throwable t = e;
        while (t != null) {
            if (t instanceof ConnectException || t instanceof UnknownHostException) {
                return "connection";
            }
            t = t.getCause();
        }
        return "other";
    }

    /**
     * 截断错误消息到 maxLen 字符。null 安全（入参 null 返回 {@link Optional#empty()}）。 
     *
     * @param msg 消息。
     * @param maxLen 最大值长度。
     * @return 截断后的消息；入参 null 返回空 Optional。
     */
    private static Optional<String> truncate(String msg, int maxLen) {
        if (msg == null) {
            return Optional.empty();
        }
        return Optional.of(msg.length() <= maxLen ? msg : msg.substring(0, maxLen));
    }

    /**
     * 读尽 InputStream 为 UTF-8 字符串（上游错误响应体）。 
     *
     * @param is 是否。
     * @return 返回读取全部的结果。
     * @throws IOException 读取失败。
     */
    private static String readAll(java.io.InputStream is) throws IOException {
        return new String(is.readAllBytes(), StandardCharsets.UTF_8);
    }

    /** LLM 上游调用失败（已记 failed 账）。message 供 controller 包装为响应 error 字段。 */
    public static class LlmGatewayException extends RuntimeException {
        public LlmGatewayException(String message) {
            super(message);
        }
        public LlmGatewayException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
