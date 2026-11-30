/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.gateway.route.Route;
import com.openjiuwen.mvp.runtime.modelroute.ModelRoutes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * LlmClient — lead-agent 轻量 LLM 客户端，直接 HTTP 调 OpenAI 兼容 /chat/completions。
 * 被 IntentRouterAgent 注入用于意图路由等一次性推理；OrchestratorController 用于平台助手闲聊流式。
 * 
 * <p>意图路由收口（intent 路由行）：每次调用现解析 {@link ModelRoutes#INTENT}——
 * 路由表 intent 行 → 平台默认行活读 → MvpConfig env/yaml 兜底。管理面「用途路由」改绑定
 * 下一次调用即生效（退役 @PostConstruct 启动定死的旧行为，改模型不再需要重启 lead）。
 * 记账 agent_id=lead-intent，route_key='intent'（与代理/写作通道区分），provider 落值。
 *
 * @since v1.0.0
 */
@Component
public class LlmClient {
    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);

    /** 工具循环上限：模型可多次调 query_agents（先关键词查再翻页/查全量），超限终止防死循环。 */
    private static final int MAX_TOOL_ROUNDS = 5;

    private final com.openjiuwen.gateway.config.TokenUsageRepository tokenUsageRepo;

    @Value("${agent.llm.api-key:${API_KEY:}}")
    private String fallbackApiKey;
    @Value("${agent.llm.api-base:${API_BASE:}}")
    private String fallbackApiBase;
    @Value("${agent.llm.model:${MODEL_NAME:demo-model-a}}")
    private String fallbackModel;
    @Value("${agent.llm.provider:openai}")
    private String fallbackProvider;

    // 加超时避免上游慢响应挂起请求线程：意图分类秒级；发布前模型复核可能 30~60s，read 给足 120s
    private final RestTemplate rest = createRest();
    private final ObjectMapper mapper = new ObjectMapper();

    // 流式调用用 JDK HttpClient（RestTemplate 流式 SSE 解析繁，JDK HttpClient ofInputStream 简洁）
    private final java.net.http.HttpClient streamClient = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(10)).build();

    public LlmClient(com.openjiuwen.gateway.config.TokenUsageRepository tokenUsageRepo) {
        this.tokenUsageRepo = tokenUsageRepo;
    }

    private static RestTemplate createRest() {
        org.springframework.http.client.SimpleClientHttpRequestFactory f =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        f.setConnectTimeout(10_000);
        f.setReadTimeout(120_000);
        return new RestTemplate(f);
    }

    /**
     * 每次调用现解析 intent 路由：路由表 intent 行 → 平台默认行活读（gateway 解析链）→
     * env/yaml 兜底（resolve 的 bootstrap 段即 MvpConfig llm*；双保险再兜一层 @Value）。
     *
     * @return 返回当前路由的结果。
     */
    private Route currentRoute() {
        Route r = ModelRoutes.resolve(ModelRoutes.INTENT, null, null);
        if (r == null || r.apiKey() == null || r.apiKey().isBlank()) {
            return new Route(fallbackProvider, fallbackApiKey, fallbackApiBase, fallbackModel, null, null, null);
        }
        return r;
    }

    /**
     * 一次性聊天补全：system + user 消息，返回助手文本。temperature 默认 0。 
     *
     * @param systemPrompt 系统提示词。
     * @param userMessage 用户消息。
     * @return 返回处理结果；失败返回 {@link Optional#empty()}。
     */
    public Optional<String> chat(String systemPrompt, String userMessage) {
        return chat(systemPrompt, null, userMessage, 0.0);
    }

    /**
     * 执行 chat 相关逻辑。
     *
     * @param systemPrompt 系统提示词。
     * @param userMessage 用户消息。
     * @param temperature 温度。
     * @return 返回处理结果；失败返回 {@link Optional#empty()}。
     */
    public Optional<String> chat(String systemPrompt, String userMessage, double temperature) {
        return chat(systemPrompt, null, userMessage, temperature);
    }

    /**
     * 多轮聊天补全：system + 历史对话 + 当前 user 消息。
     * <p>history 为历史多轮消息（role=user/assistant，content），可空/空列表（退化为单轮）。
     * <p>用于意图识别等需要上下文的场景：单条消息（如追问"示例科技公司"）无法判断意图，
     * 带上历史（"生成信贷报告"→子智能体追问企业名）LLM 才能正确分类。
     *
     * @param history [{role:"user"/"assistant", content:"..."}]，role 非 user/assistant 的跳过
     * @param systemPrompt 系统提示词。
     * @param userMessage 用户消息。
     * @param temperature 温度。
     * @return 返回处理结果；失败返回 {@link Optional#empty()}。
     */
    public Optional<String> chat(String systemPrompt, List<Map<String, String>> history, String userMessage,
                                 double temperature) {
        Route route = currentRoute();
        if (route.apiKey() == null || route.apiKey().isBlank()) {
            log.warn("LLM api-key not configured (intent route and env both empty), skip LLM call");
            return Optional.empty();
        }
        try {
            List<Map<String, String>> messages = buildChatMessages(systemPrompt, history, userMessage);
            String resp = postChat(route, temperature, messages);
            JsonNode root = mapper.readTree(resp);
            // 解析 usage + 记 token_usage(agentId=lead-intent,意图识别 LLM 调用统计)
            recordUsage(route, root);
            return Optional.of(root.path("choices").get(0).path("message").path("content").asText(""));
        } catch (IOException | RestClientException | IllegalArgumentException | NullPointerException e) {
            // 失败也落库：记 status=failed + errorType，便于管理后台看意图识别模型成功率
            // 边界兜底：HTTP 调用（RestClient）+ Jackson 解析（IO）+ 消息构造/响应取值（运行时）
            recordIntentFailure(route, e);
            log.warn("LLM chat failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 流式聊天补全：逐 token（delta.content）推给 tokenConsumer，供 SSE 流式透传给前端。
     * <p>用 OpenAI 兼容 stream:true，JDK HttpClient ofInputStream 流式读 SSE。
     * 每行 data:{...choices[0].delta.content...}，提取 content 回调；[DONE] 结束。
     * <p>用于平台助手闲聊（streamSmallTalk），前端逐 token 渲染气泡（流式效果）。
     *
     * @param systemPrompt 系统提示词。
     * @param history 历史。
     * @param userMessage 用户消息。
     * @param temperature 温度。
     * @param tokenConsumer 逐 token 接收器（正文增量回调）。
     * @return 完整拼接文本（落库用）；失败返回 {@link Optional#empty()}
     */
    public Optional<String> chatStream(String systemPrompt, List<Map<String, String>> history, String userMessage,
                                       double temperature, java.util.function.Consumer<String> tokenConsumer) {
        Route route = currentRoute();
        if (route.apiKey() == null || route.apiKey().isBlank()) {
            log.warn("LLM api-key not configured (intent route and env both empty), skip stream chat");
            return Optional.empty();
        }
        try {
            String url = route.apiBase().replaceAll("/+$", "") + "/chat/completions";
            java.net.http.HttpRequest request = buildStreamRequest(route, temperature,
                    buildChatMessages(systemPrompt, history, userMessage), url);
            java.net.http.HttpResponse<java.io.InputStream> response = streamClient.send(request,
                    java.net.http.HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                logStreamHttpFailure(response);
                return Optional.empty();
            }
            return Optional.of(readSseStream(response.body(), tokenConsumer));
        } catch (IOException | InterruptedException | RestClientException
                 | IllegalArgumentException | IllegalStateException | NullPointerException e) {
            // 边界兜底：HTTP 流式调用/流读取（IO、中断）+ 消息构造与响应取值（运行时）
            recordIntentFailure(route, e);
            log.warn("LLM stream chat failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 带 tool-calling 的对话补全（OpenAI function calling，非流式）。
     * <p>工具循环（最多 {@link #MAX_TOOL_ROUNDS} 轮）：模型回 tool_calls → 执行工具 → 追加
     * assistant(tool_calls)+tool 结果 → 再问，直到模型返回 content（纯回答/最终决策）或超轮数。
     * 不调工具时退化为普通单轮。tools 全程保留（模型可多次调，如先关键词查再翻页）。
     * <p>用于聊天入口路由 Agent（IntentRouterAgent，2026-09-16）：一般问题模型直接答，
     * 要生成报告才调 query_agents 工具按需查在线智能体。
     * <p><b>必须带 tool_choice="auto"</b>：agent-core 直连客户端（OpenAiCompatibleModelClient →
     * BaseModelClient.buildRequestParams）发原生 tools 时带 tool_choice=auto，灰度实测缺失它
     * （或格式不齐）会导致上游返回占位工具名 example_function_name 而非真实 tool_calls。
     * <p><b>空 content 处理</b>：模型可能返回 content=null（纯思考/还想调工具）——无 tool_calls 且
     * content 空则终止返回 null（调用方回退），不静默给空串。
     *
     * @param req 对话参数（systemPrompt / history / userMessage / temperature / tools）。
     * @param executor 工具执行器：给定工具名 + 参数 JSON，返回结果字符串
     * @return 最终助手文本（纯回答或路由决策 JSON）；失败返回 {@link Optional#empty()}（调用方回退）
     */
    public Optional<String> chatWithTools(ToolChatRequest req, ToolExecutor executor) {
        Route route = currentRoute();
        if (route.apiKey() == null || route.apiKey().isBlank()) {
            log.warn("LLM api-key not configured (intent route and env both empty), skip tool chat");
            return Optional.empty();
        }
        try {
            List<Map<String, Object>> messages = buildMessages(req.systemPrompt(), req.history(), req.userMessage());
            String url = route.apiBase().replaceAll("/+$", "") + "/chat/completions";

            int rounds = 0;
            while (rounds < MAX_TOOL_ROUNDS) {
                Map<String, Object> payload = basePayload(route, req.temperature(), messages);
                if (req.tools() != null && !req.tools().isEmpty()) {
                    payload.put("tools", req.tools());
                    payload.put("tool_choice", "auto");  // 对齐 agent-core buildRequestParams，缺它上游返回占位工具名
                }
                JsonNode root = mapper.readTree(rest.postForObject(url, authEntity(payload, route), String.class));
                recordUsage(route, root);

                JsonNode message = root.path("choices").get(0).path("message");
                JsonNode toolCalls = message.path("tool_calls");
                if (toolCalls.isArray() && !toolCalls.isEmpty()) {
                    // 执行全部工具调用，追加 assistant(tool_calls) + 各 tool 结果，继续下一轮
                    messages.add(assistantMessageWithToolCalls(message, toolCalls));
                    for (JsonNode call : toolCalls) {
                        String callId = call.path("id").asText("");
                        String name = call.path("function").path("name").asText("");
                        String args = call.path("function").path("arguments").asText("");
                        String toolResult = executor != null ? executor.execute(name, args) : "工具执行失败";
                        messages.add(toolMessage(callId, toolResult));
                    }
                    rounds++;
                    continue;
                }
                JsonNode content = message.path("content");
                if (content != null && !content.isNull() && !content.asText("").isBlank()) {
                    return Optional.of(content.asText(""));
                }
                // 无 content 也无 tool_calls（如纯思考/空响应）→ 终止防死循环，调用方回退
                log.warn("LLM tool chat: round {} has no content and no tool_calls, terminate", rounds);
                return Optional.empty();
            }
            log.warn("LLM tool chat: tool loop exceeded {} rounds, terminate", MAX_TOOL_ROUNDS);
            return Optional.empty();
        } catch (IOException | RestClientException | IllegalArgumentException | NullPointerException e) {
            // 边界兜底：HTTP 调用（RestClient）+ Jackson 解析（IO）+ 消息构造/响应取值（运行时）
            recordIntentFailure(route, e);
            log.warn("LLM tool chat failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * tool-calling 对话参数对象。
     *
     * @param systemPrompt 系统提示词。
     * @param history 历史。
     * @param userMessage 用户消息。
     * @param temperature 温度。
     * @param tools OpenAI function schema 列表（[{type:"function",function:{name,description,parameters}}]）。
     */
    public record ToolChatRequest(String systemPrompt, List<Map<String, String>> history, String userMessage,
                                double temperature, List<Map<String, Object>> tools) {
    }

    /** 工具执行器：给定工具名与参数 JSON，返回工具结果字符串。 */
    @FunctionalInterface
    public interface ToolExecutor {
        /**
         * 执行。
         *
         * @param toolName 工具名称。
         * @param argsJson 参数JSON。
         * @return 返回执行的结果。
         */
        String execute(String toolName, String argsJson);
    }

    /**
     * 组装 messages：[system, ...history(仅 user/assistant), user]。 
     *
     * @param systemPrompt 系统提示词。
     * @param history 历史。
     * @param userMessage 用户消息。
     * @return 返回构建消息的结果。
     */
    private static List<Map<String, Object>> buildMessages(String systemPrompt,
                                                           List<Map<String, String>> history, String userMessage) {
        List<Map<String, Object>> messages = new java.util.ArrayList<>();
        messages.add(Map.of("role", "system", "content", systemPrompt));
        if (history != null) {
            for (Map<String, String> m : history) {
                String role = m.get("role");
                String content = m.get("content");
                if (content == null || content.isBlank()) {
                    continue;
                }
                if ("user".equals(role) || "assistant".equals(role)) {
                    messages.add(Map.of("role", role, "content", content));
                }
            }
        }
        messages.add(Map.of("role", "user", "content", userMessage == null ? "" : userMessage));
        return messages;
    }

    /**
     * 组装字符串消息：[system, ...history(仅 user/assistant), user]。
     * <p>与 {@link #buildMessages} 的差异：userMessage 不做 null 兜底，保持原 chat 的
     * NPE → recordIntentFailure 语义。
     *
     * @param systemPrompt 系统提示词。
     * @param history 历史。
     * @param userMessage 用户消息。
     * @return 返回构建消息的结果。
     */
    private static List<Map<String, String>> buildChatMessages(String systemPrompt,
                                                               List<Map<String, String>> history, String userMessage) {
        List<Map<String, String>> messages = new java.util.ArrayList<>();
        messages.add(Map.of("role", "system", "content", systemPrompt));
        if (history != null) {
            for (Map<String, String> m : history) {
                String role = m.get("role");
                String content = m.get("content");
                if (content == null || content.isBlank()) {
                    continue;
                }
                // 只透传 user/assistant 两种角色（system 由 systemPrompt 提供，其他角色 OpenAI 不认）
                if ("user".equals(role) || "assistant".equals(role)) {
                    messages.add(Map.of("role", role, "content", content));
                }
            }
        }
        messages.add(Map.of("role", "user", "content", userMessage));
        return messages;
    }

    /**
     * 非流式补全 POST：Bearer 鉴权 + JSON 负载，返回上游原始响应体。
     *
     * @param route 路由。
     * @param temperature 温度。
     * @param messages 消息（OpenAI 格式）。
     * @return 上游原始响应体。
     */
    private String postChat(Route route, double temperature, List<Map<String, String>> messages) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", route.model());
        payload.put("temperature", temperature);
        payload.put("messages", messages);
        String url = route.apiBase().replaceAll("/+$", "") + "/chat/completions";
        return rest.postForObject(url, authEntity(payload, route), String.class);
    }

    /**
     * 构造流式补全请求（stream:true，90s 超时，Bearer 鉴权）。
     *
     * @param route 路由。
     * @param temperature 温度。
     * @param messages 消息（OpenAI 格式）。
     * @param url 完整请求地址。
     * @return 待发送的 HTTP 请求。
     * @throws IOException JSON 序列化失败。
     */
    private java.net.http.HttpRequest buildStreamRequest(Route route, double temperature,
                                                         List<Map<String, String>> messages, String url)
            throws IOException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", route.model());
        payload.put("temperature", temperature);
        payload.put("messages", messages);
        payload.put("stream", true);  // 流式
        return java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(url))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + route.apiKey())
                .timeout(java.time.Duration.ofSeconds(90))
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload),
                        java.nio.charset.StandardCharsets.UTF_8))
                .build();
    }

    /**
     * 非 200 响应：读取错误体并记录告警。
     *
     * @param response 上游响应。
     * @throws IOException 错误体读取失败。
     */
    private static void logStreamHttpFailure(java.net.http.HttpResponse<java.io.InputStream> response)
            throws IOException {
        String err;
        try (java.io.InputStream is = response.body()) {
            err = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        log.warn("LLM stream chat failed HTTP {}: {}", response.statusCode(), err);
    }

    /**
     * 逐行读取 SSE 流：抽取 delta.content 回调并拼接。
     *
     * @param body 响应体输入流。
     * @param tokenConsumer 逐 token 接收器。
     * @return 完整拼接文本。
     * @throws IOException 流读取失败。
     */
    private String readSseStream(java.io.InputStream body, java.util.function.Consumer<String> tokenConsumer)
            throws IOException {
        StringBuilder full = new StringBuilder();
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(body, java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                Optional<String> dataOpt = sseData(line);
                if (dataOpt.isEmpty()) {
                    continue;
                }
                String data = dataOpt.get();
                try {
                    JsonNode delta = mapper.readTree(data).path("choices").path(0).path("delta").path("content");
                    if (delta != null && !delta.isMissingNode() && !delta.isNull() && !delta.asText().isEmpty()) {
                        String token = delta.asText();
                        full.append(token);
                        tokenConsumer.accept(token);
                    }
                } catch (IOException | IllegalStateException ignored) {
                    // 边界兜底：SSE 单行 JSON 解析（IO）或下游 token 消费失败，跳过不阻断后续 token
                }
            }
        }
        return full.toString();
    }

    /**
     * 提取 SSE 行中的 data 内容。
     *
     * @param line 原始行。
     * @return data 内容；非 data 行、空内容或 [DONE] 返回 Optional.empty()。
     */
    private static Optional<String> sseData(String line) {
        if (!line.startsWith("data:")) {
            return Optional.empty();
        }
        String data = line.substring(5).trim();
        return data.isEmpty() || "[DONE]".equals(data) ? Optional.empty() : Optional.of(data);
    }

    /**
     * 基础 payload：model + temperature + messages。 
     *
     * @param route 路由。
     * @param temperature 温度。
     * @param messages 消息。
     * @return 返回基础负载的结果。
     */
    private static Map<String, Object> basePayload(Route route, double temperature,
                                                   List<Map<String, Object>> messages) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", route.model());
        payload.put("temperature", temperature);
        payload.put("messages", messages);
        return payload;
    }

    /**
     * 带 Bearer 认证的请求实体。 
     *
     * @param payload 负载。
     * @param route 路由。
     * @return 返回认证实体的结果。
     */
    private static HttpEntity<Map<String, Object>> authEntity(Map<String, Object> payload, Route route) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(route.apiKey());
        return new HttpEntity<>(payload, headers);
    }

    /**
     * assistant 消息（含 tool_calls；JsonNode 须转纯 List，否则 RestTemplate 序列化成 toString 字符串）。
     *  <p>灰度实证（2026-09-16）：JsonNode 直接放 Map，round2 上游 400 "GPT3Message.tool_calls
     *  Input should be a valid list ... input_value={'array': True, 'bigDecim...}"——JsonNode 被
     *  序列化成其 toString 字符串而非 JSON 数组。mapper.convertValue 转纯 Java 对象 → 正确 JSON 数组。 
     *
     * @param message 消息。
     * @param toolCalls 工具调用列表。
     * @return 返回处理结果。
     */
    private Map<String, Object> assistantMessageWithToolCalls(JsonNode message, JsonNode toolCalls) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "assistant");
        JsonNode content = message.path("content");
        if (content != null && !content.isNull()) {
            m.put("content", content.asText(""));
        }
        m.put("tool_calls", mapper.convertValue(toolCalls, List.class));
        return m;
    }

    /**
     * tool 消息（OpenAI 工具结果回填）。 
     *
     * @param callId 调用ID。
     * @param result 结果。
     * @return 返回工具消息的结果。
     */
    private static Map<String, Object> toolMessage(String callId, String result) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "tool");
        m.put("tool_call_id", callId);
        m.put("content", result == null ? "" : result);
        return m;
    }

    /**
     * 解析 usage 记 token_usage（agent_id=lead-intent，与 chat/chatStream 一致）。 
     *
     * @param route 路由。
     * @param root 根。
     */
    private void recordUsage(Route route, JsonNode root) {
        try {
            JsonNode usage = root.path("usage");
            int prompt = usage.path("prompt_tokens").asInt(0);
            int completion = usage.path("completion_tokens").asInt(0);
            int total = usage.path("total_tokens").asInt(0);
            if (total > 0 && tokenUsageRepo != null) {
                com.openjiuwen.gateway.config.TokenUsageEntity u = new com.openjiuwen.gateway.config.TokenUsageEntity();
                u.setAgentId("lead-intent");
                u.setModel(route.model());
                u.setRouteKey(ModelRoutes.INTENT);
                u.setProvider(route.provider());
                u.setPromptTokens(prompt);
                u.setCompletionTokens(completion);
                u.setTotalTokens(total);
                u.setStatus("success");
                tokenUsageRepo.save(u);
            }
        } catch (DataAccessException ex) {
            // 边界兜底：token 记账落库（DAO），失败不阻断主流程
            log.debug("recordUsage(lead-intent) failed: {}", ex.getMessage());
        }
    }

    /**
     * 失败记账（route_key=intent，errorType 沿用 lead 分类器）。 
     *
     * @param route 路由。
     * @param e 异常。
     */
    private void recordIntentFailure(Route route, Exception e) {
        if (tokenUsageRepo == null) {
            return;
        }
        try {
            com.openjiuwen.gateway.config.TokenUsageEntity u = new com.openjiuwen.gateway.config.TokenUsageEntity();
            u.setAgentId("lead-intent");
            u.setModel(route.model());
            u.setRouteKey(ModelRoutes.INTENT);
            u.setProvider(route.provider());
            u.setPromptTokens(0);
            u.setCompletionTokens(0);
            u.setTotalTokens(0);
            u.setStatus("failed");
            String errorType = com.openjiuwen.lead.admin.tokenusage.LlmErrorClassifier.classify(e);
            u.setErrorType(errorType);
            String errorMessage = com.openjiuwen.lead.admin.tokenusage.LlmErrorClassifier
                    .truncate(e.getMessage(), 500).orElse(null);
            u.setErrorMessage(errorMessage);
            tokenUsageRepo.save(u);
        } catch (DataAccessException ex) {
            // 边界兜底：失败记账落库（DAO），失败不阻断主流程
            log.debug("recordUsage(lead-intent failed) failed: {}", ex.getMessage());
        }
    }
}
