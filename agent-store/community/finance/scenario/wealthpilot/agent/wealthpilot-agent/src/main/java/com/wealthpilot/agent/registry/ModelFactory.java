/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.registry;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.model_clients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.common.json.JsonUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Model 构建工厂（移植 Python backend/app/agent/llm_patch.py 的 build_model，
 * 协议从 Anthropic 子类补丁改为 SDK OpenAI 兼容协议 + extraFields 模板注入）。
 *
 * <p>LLM 一律走 SDK 的 OpenAI 兼容协议（clientProvider="OpenAI"，
 * apiKey 即 Bearer token——OpenAIModelClient 以 Authorization: Bearer {apiKey} 发请求，
 * 与 Python GLMGatewayClient 的 custom_headers Bearer 注入等效）。</p>
 *
 * <p>thinking 开关不再靠 Python 的 AnthropicModelClient 子类覆写，而是把
 * WealthpilotProperties.Llm 的 extraFields JSON 模板（{budget} 占位符替换后）merge 进
 * ModelRequestConfig.extraFields——SDK BaseModelClient 会把该 Map 平铺进请求体顶层
 * （javap 实证），键名与网关协议解耦，网关换协议只改配置模板不改代码。</p>
 *
 * @since 0.1.0
 */
@Slf4j
@Component
public class ModelFactory {
    /**
     * thinking 模板占位符（Phase 0 约定：单花括号，避免被 Spring ${} 占位符提前解析）
     */
    static final String BUDGET_PLACEHOLDER = "{budget}";

    /**
     * 网关尾部 Anthropic 协议路由段（见 normalizeBaseUrl 的 spike 结论注释）
     */
    private static final String COMPATIBLE_SEGMENT = "/compatible";

    private static final AtomicBoolean FACTORIES_REGISTERED = new AtomicBoolean(false);

    private final WealthpilotProperties properties;

    /**
     * ModelFactory.
     *
     * @param properties properties
     */
    public ModelFactory(WealthpilotProperties properties) {
        this.properties = properties;
    }

    /**
     * 构建一个可直接交给 DeepAgent / 一次性 invoke 的 {@link Model}。
     *
     * @param baseUrl        网关 base url（允许带 /compatible 后缀，见 normalizeBaseUrl）
     * @param token          Bearer token（作为 OpenAI 协议 apiKey）
     * @param modelName      模型名（如 glm-5.3 / deepseek-v4-flash）
     * @param thinkingBudget thinking 预算（替换模板 {budget}）
     * @param maxTokens      正文最大 token（thinking 开启时按守卫抬升）
     * @param thinking       true=开 thinking（主对话）；false=低思考档（初印象/ping）
     */
    public Model build(String baseUrl, String token, String modelName,
                       int thinkingBudget, int maxTokens, boolean thinking) {
        ensureFactoriesRegistered();
        WealthpilotProperties.Llm llm = properties.getLlm();

        // 余量守卫（对齐 Python llm_patch.GLMGatewayClient._build_anthropic_params：
        // thinking 开启时协议要求 max_tokens > budget_tokens，留足正文空间，不足自动抬升）
        int effectiveMaxTokens = thinking ? Math.max(maxTokens, thinkingBudget + 2048) : maxTokens;

        ModelClientConfig clientConfig = ModelClientConfig.builder()
                .clientProvider("OpenAI")
                .apiKey(token == null ? "" : token)
                .apiBase(normalizeBaseUrl(baseUrl))
                .timeout(llm.getTimeoutSeconds())
                .maxRetries(llm.getMaxRetries())

                // 对齐 Python llm_patch.build_model 的 verify_ssl=False（开发环境网关直连）
                .verifySsl(false)
                .build();

        ModelRequestConfig.ModelRequestConfigBuilder requestBuilder = ModelRequestConfig.builder()
                .modelName(modelName)
                .maxTokens(effectiveMaxTokens);
        parseExtraFields(
                thinking ? llm.getThinkingExtraFields() : llm.getNoThinkingExtraFields(), thinkingBudget)
                .filter(m -> !m.isEmpty())
                .ifPresent(requestBuilder::extraFields);
        return new Model(clientConfig, requestBuilder.build());
    }

    /**
     * 注册 SDK 内建 model client 工厂（幂等：SDK 自身 synchronized+volatile 双保险，
     * 这里再加静态 AtomicBoolean 只跑一次，避免每次 build 都进 SDK 同步块）。
     * Model 构造器会按 clientProvider 立即解析工厂并创建 client，必须先注册。
     */
    public static void ensureFactoriesRegistered() {
        if (FACTORIES_REGISTERED.compareAndSet(false, true)) {
            DefaultModelClientFactories.ensureRegistered();
        }
    }

    /**
     * 模板 {budget} 占位符替换为 thinkingBudget 数值后解析 JSON 为 Map。
     * 模板 JSON 非法 → 告警 + 返回 Optional.empty()（调用方忽略 extraFields，不崩——计划风险 f 约定）。
     * budget_tokens 在默认模板里带引号（替换后为 JSON 字符串）：spike 实证网关
     * 数值/字符串形态均接受（2026-09-07，budget_tokens:"1024" → 200）。
     */
    public static Optional<Map<String, Object>> parseExtraFields(String template, int thinkingBudget) {
        if (template == null || template.isBlank()) {
            return Optional.empty();
        }
        String json = template.replace(BUDGET_PLACEHOLDER, String.valueOf(thinkingBudget));
        try {
            return Optional.of(JsonUtils.toMap(json));
        } catch (RuntimeException e) {
            log.warn("LLM extraFields 模板非法 JSON，已忽略 extraFields（模板不含 token，可安全打印）: {} -> {}",
                    template, e.toString());
            return Optional.empty();
        }
    }

    /**
     * 网关 base url 归一化：剥掉尾部 {@code /compatible} 段。
     *
     * <p>网关协议 spike 实证（2026-09-07，volceapi apigateway）：同一 host 双协议——
     * {root}/compatible/* 路由返回 Anthropic 报文（content[]/stop_reason，无 choices，
     * SDK OpenAIModelClient.parseResponse 对无 choices 直接抛 IllegalArgumentException）；
     * {root}/chat/completions 返回 OpenAI 报文（choices/message/reasoning_content）。
     * Python 端（Anthropic 协议）的 .env WEALTHPILOT_LLM_BASE_URL 带 /compatible 后缀，
     * Java 端为 drop-in 共用同一 env，在此剥掉后缀命中 OpenAI 协议路由；
     * 其他 baseUrl（不以 /compatible 结尾）原样返回。</p>
     *
     * @param baseUrl baseUrl
     * @return result
     */
    public static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null) {
            return "";
        }
        String url = baseUrl.strip();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        if (url.endsWith(COMPATIBLE_SEGMENT)) {
            url = url.substring(0, url.length() - COMPATIBLE_SEGMENT.length());
        }
        return url;
    }
}
