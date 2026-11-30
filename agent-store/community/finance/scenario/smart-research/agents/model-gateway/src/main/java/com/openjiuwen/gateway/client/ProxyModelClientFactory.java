/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.model_clients.BaseModelClient;
import com.openjiuwen.core.foundation.llm.output_parsers.BaseOutputParser;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.UsageMetadata;
import com.openjiuwen.core.foundation.llm.schema.VideoGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.AudioGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.ImageGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 下发模式可选组件（M2，设计 §3.7）——A2A 子智能体声明 {@code llm-from-lead: true} 开启后，
 * agent-core {@code Model} 的 LLM 调用经 lead 代理（/api/llm/chat）转发，凭证零落地、
 * lead 侧改配置透明生效；不开启的子智能体维持自带配置直连，网关零介入。
 * 
 * <p>用法（子智能体 bootstrap 内显式开启，即"声明开启才生效"）：
 * <pre>{@code
 * ProxyModelClientFactory.register("http://example.internal:__YOUR_PORT__", agentId, role, llmModelId);
 * }</pre>
 * 注册后 def/env 里 provider 填 {@link #PROVIDER}（"proxy"）的 Model 走本工厂。
 * 
 * <p>记账在 lead 侧完成（agentId+role+routeKey=proxy+provider），客户端不重复记。
 * 同步 invoke 全量支持；stream 以"整段单 chunk"形态提供（代理通道服务端逐 token 透传给
 * 需要 SSE 的调用方，agent-core 迭代器场景按整段返回即可）；多模态生成不支持。
 *
 * @since v1.0.0
 */
public class ProxyModelClientFactory implements Model.ModelClientFactory {
    /** 下发模式 provider 名——def/env 配 provider: proxy 即走本工厂。 */
    public static final String PROVIDER = "proxy";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String leadBaseUrl;
    private final String agentId;
    private final String role;
    private final String modelId;

    public ProxyModelClientFactory(String leadBaseUrl, String agentId, String role, String modelId) {
        this.leadBaseUrl = leadBaseUrl == null ? "" : leadBaseUrl.replaceAll("/+$", "");
        this.agentId = agentId;
        this.role = role;
        this.modelId = (modelId == null || modelId.isBlank()) ? null : modelId;
    }

    /**
     * 子智能体声明开启后调用：注册下发模式（幂等——同 provider 覆盖旧注册，agent-core 语义）。 
     *
     * @param leadBaseUrl 主导基础URL。
     * @param agentId 智能体ID。
     * @param role 岗位。
     * @param modelId 模型ID。
     */
    public static void register(String leadBaseUrl, String agentId, String role, String modelId) {
        Model.registerFactory(new ProxyModelClientFactory(leadBaseUrl, agentId, role, modelId));
    }

    @Override
    public String providerName() {
        return PROVIDER;
    }

    @Override
    public BaseModelClient create(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
        return new ProxyModelClient(modelConfig, clientConfig);
    }

    /** 经 lead 代理调 LLM 的 ModelClient。apiKey/apiBase 为占位（真凭证在 lead 侧，代理内网信任）。 */
    public class ProxyModelClient extends BaseModelClient {
        private final String chatUrl;

        ProxyModelClient(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
            // 占位凭证：BaseModelClient.validateConfig 要求非空，代理模式真实凭证不下发
            super(modelConfig, withProxyPlaceholders(clientConfig, leadBaseUrl));
            this.chatUrl = leadBaseUrl + "/api/llm/chat";
        }

        private static ModelClientConfig withProxyPlaceholders(ModelClientConfig origin, String base) {
            String provider = origin.getClientProvider();
            return ModelClientConfig.builder()
                    .clientProvider(provider == null || provider.isBlank() ? PROVIDER : provider)
                    .clientId(origin.getClientId())
                    .apiKey("proxy-no-key")
                    .apiBase(base)
                    .timeout(origin.getTimeout())
                    .build();
        }

        @Override
        public AssistantMessage invoke(Object messages, Object tools, Float temperature, Float topP, String model,
                                       Integer maxTokens, String stop, BaseOutputParser outputParser, Float timeout,
                                       Map<String, Object> kwargs) throws Exception {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("agentId", agentId);
            if (role != null && !role.isBlank()) {
                payload.put("role", role);
            }
            if (modelId != null) {
                payload.put("modelId", modelId);
            }
            payload.put("temperature", temperature != null ? temperature
                    : (modelConfig != null && modelConfig.getTemperature() != null ? modelConfig.getTemperature()
                            : 0.0));
            payload.put("messages", toOpenAiMessages(messages));

            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(chatUrl))
                    .header("Content-Type", "application/json")
                    // 调用方（lead 代理）同步超时 180s，客户端 200s 留余量——lead 先断返回错误
                    .timeout(Duration.ofSeconds(200))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(payload),
                            StandardCharsets.UTF_8))
                    .build();
            java.net.http.HttpResponse<String> resp = java.net.http.HttpClient.newBuilder()
                    .version(java.net.http.HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(10)).build()
                    .send(req, java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("LLM 代理 HTTP " + resp.statusCode() + ": " + resp.body());
            }
            com.fasterxml.jackson.databind.JsonNode root = MAPPER.readTree(resp.body());
            if (root.has("error") && !root.get("error").isNull()) {
                throw new IllegalStateException("LLM 代理返回错误: " + root.get("error").asText());
            }
            String content = root.path("content").asText("");
            Object parsed = outputParser != null ? outputParser.parse(content) : content;

            AssistantMessage result = new AssistantMessage(parsed == null ? "" : parsed.toString());
            readUsage(root).ifPresent(result::setUsageMetadata);
            return result;
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(Object messages, Object tools, Float temperature, Float topP,
                                                      String model, Integer maxTokens, String stop,
                                                      BaseOutputParser outputParser, Float timeout,
                                                      Map<String, Object> kwargs) throws Exception {
            // 代理通道：整段返回（服务端逐 token 透传能力由需要 SSE 的调用方直接走 /api/llm/chat/stream）
            AssistantMessage full = invoke(messages, tools, temperature, topP, model, maxTokens, stop, null, timeout,
                    kwargs);
            AssistantMessageChunk chunk = AssistantMessageChunk.builder()
                    .role(full.getRole()).content(full.getContent()).build();
            if (full.getUsageMetadata() != null) {
                chunk.setUsageMetadata(full.getUsageMetadata());
            }
            return List.of(chunk).iterator();
        }

        @Override
        public ImageGenerationResponse generateImage(List<UserMessage> messages, String model, String size,
                                                     String negativePrompt, int n, boolean shouldPromptExtend,
                                                     boolean shouldWatermark, int seed, Map<String, Object> kwargs) {
            throw new UnsupportedOperationException("proxy 模式不支持多模态生成（走自带模式直连）");
        }

        @Override
        public AudioGenerationResponse generateSpeech(List<UserMessage> messages, String model, String voice,
                                                      String languageType, Map<String, Object> kwargs) {
            throw new UnsupportedOperationException("proxy 模式不支持多模态生成（走自带模式直连）");
        }

        @Override
        public VideoGenerationResponse generateVideo(List<UserMessage> messages, String imgUrl, String audioUrl,
                                                     String model, String size, String resolution, int duration,
                                                     boolean shouldPromptExtend, boolean shouldWatermark,
                                                     String negativePrompt,
                                                     Integer seed, Map<String, Object> kwargs) {
            throw new UnsupportedOperationException("proxy 模式不支持多模态生成（走自带模式直连）");
        }

        /**
         * messages 归一为 OpenAI 格式：Map 条目透传（多模态留口子）、schema 消息取 role/content、String 包 user。 
         *
         * @param messages 消息。
         * @return 返回处理结果。
         */
        private static Object toOpenAiMessages(Object messages) {
            if (messages instanceof String s) {
                return List.of(Map.of("role", "user", "content", s));
            }
            if (messages instanceof List<?> list) {
                List<Object> out = new ArrayList<>(list.size());
                for (Object m : list) {
                    if (m instanceof Map<?, ?> map) {
                        out.add(map);  // 已是 OpenAI 格式（文本/多模态数组），透传
                    } else if (m instanceof BaseMessage bm) {
                        Map<String, Object> one = new LinkedHashMap<>();
                        one.put("role", bm.getRole());
                        one.put("content", bm.getContent());
                        out.add(one);
                    } else {
                        out.add(MAPPER.convertValue(m, Map.class));
                    }
                }
                return out;
            }
            return messages;
        }

        /**
         * 读代理响应 usage（prompt/completion/total），全 0 视为无 usage 返回 {@link Optional#empty()}。 
         *
         * @param root 根。
         * @return 读取到的用量；无有效用量返回空 Optional。
         */
        private static Optional<UsageMetadata> readUsage(com.fasterxml.jackson.databind.JsonNode root) {
            com.fasterxml.jackson.databind.JsonNode u = root.path("usage");
            int total = u.path("total").asInt(0);
            if (total <= 0) {
                return Optional.empty();
            }
            UsageMetadata usage = new UsageMetadata();
            usage.setInputTokens(u.path("prompt").asInt(0));
            usage.setOutputTokens(u.path("completion").asInt(0));
            usage.setTotalTokens(total);
            return Optional.of(usage);
        }
    }
}
