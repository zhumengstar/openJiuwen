/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.client;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.gateway.format.ApiFormatRegistry;
import com.openjiuwen.gateway.format.ApiFormatSpec;
import com.openjiuwen.gateway.format.PayloadTranslator;
import com.openjiuwen.gateway.route.LlmParams;
import com.openjiuwen.gateway.route.Route;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 连接工厂（v2：agent-core Model 构造收编）——Route → 连接/请求配置一处装配，
 * 直连调用点不再各自拼 ModelClientConfig/ModelRequestConfig。
 * 
 * <p>clientId 语义不变：agent-core ModelClientConfig.clientId 经 TokenRecordingModelClient
 * 落 token_usage.agentId（如 ReAct 写手 agentId、collector-{chapter}、def.agentId）。
 * 
 * <p><b>clientProvider ≠ Route.provider（接口格式）</b>（批1 网关参数方案 2026-09-09）：
 * model_config.provider 收口为「接口格式」枚举（glm/deepseek/qwen/openai/doubao/generic/
 * anthropic），供代理通道 PayloadTranslator 按格式翻译思考参数；但 agent-core
 * {@code Model.createModelClient} 的 clientProvider 是另一套语义——选哪个 ModelClient 实现发
 * HTTP，值域 [OpenAI, OpenRouter, SiliconFlow, DashScope, InferenceAffinity]，不含 glm 等。
 * 网关所有格式协议层一致 OpenAI 兼容（chat/completions+Bearer+messages+SSE delta，设计 §四），
 * 故 agent-core 直连路径（DeepAgent 协调层/Collector/ReAct 写手）一律走 OpenAI 兼容客户端，按
 * apiBase 路由各家端点——绝不把格式枚举当 clientProvider 传（"glm" 不在值域 → "unavailable
 * model provider" 致全链路写作 Agent 崩，灰度 2026-09-09 实证）。格式相关的参数翻译是代理通道
 * LlmGatewayClient 的职责，agent-core 直连路径仅发 model/temperature/maxTokens 基础请求（见
 * {@link #requestConfig}），各家 OpenAI 兼容端点均接受。
 *
 * @since v1.0.0
 */
public final class ModelFactory {
    private static final Logger LOG = LoggerFactory.getLogger(ModelFactory.class);

    /** agent-core OpenAI 兼容 ModelClient——网关全格式协议层 OpenAI 兼容，按 apiBase 路由各家端点。 */
    private static final String AGENT_CORE_PROVIDER = "OpenAI";

    private ModelFactory() { }

    /**
     * 连接配置（provider/key/base/timeout + clientId 记账维度）。 
     *
     * @param route 路由。
     * @param clientId 客户端ID。
     * @return 返回客户端配置的结果。
     */
    public static ModelClientConfig clientConfig(Route route, String clientId) {
        return ModelClientConfig.builder()
            .clientProvider(AGENT_CORE_PROVIDER)
            .clientId(clientId)
            .apiKey(route.apiKey())
            .apiBase(route.apiBase())
            .timeout(route.timeout())
            .build();
    }

    /**
     * 请求配置（model 名 + 采样参数）。
     *  <p>批3 step2（2026-09-10）：接上直连路径此前丢弃的参数——用户配置 thinking=off 写作链仍思考
     *  （线上实证）：①思考方言经 {@link PayloadTranslator#translateThinking} 翻译后注入
     *  {@link ModelRequestConfig#setExtraField}（BaseModelClient.buildRequestParams 合并 extraFields
     *  进请求体根级，qwen=enable_thinking / glm·deepseek=thinking{type}）；②topP 走原生槽位
     *  （字段一直存在但从未装配）；③用户 extra 自定义参数透传（extraFields，不覆盖思考字段）。
     *  auto/未配置 → translateThinking 不发思考字段（对话链默认语义保持）。
     *  格式按 {@link ApiFormatRegistry#forModelConfig} 推导（provider=协议层 openai 时按 apiBase+模型名）。 
     *
     * @param route 路由。
     * @return 返回请求配置的结果。
     */
    public static ModelRequestConfig requestConfig(Route route) {
        ApiFormatSpec spec = ApiFormatRegistry.forModelConfig(route.provider(), route.apiBase(), route.model());
        java.util.OptionalInt clampedMaxTokens = spec.clampMaxTokens(route.maxTokens());
        ModelRequestConfig cfg = ModelRequestConfig.builder()
            .modelName(route.model())
            .temperature(route.temperature())
            .maxTokens(clampedMaxTokens.isPresent() ? clampedMaxTokens.getAsInt() : null)
            .build();
        LlmParams p = route.samplingParams();
        if (p.topP() != null) {
            cfg.setTopP(spec.clampTopP(p.topP()));
        }
        java.util.Map<String, Object> root = new java.util.LinkedHashMap<>();
        java.util.List<String> warnings = new java.util.ArrayList<>();
        PayloadTranslator.translateThinking(root, p, spec, route.model(), warnings);
        for (String w : warnings) {
            LOG.warn("[ModelFactory] thinking param warning (model={}): {}", route.model(), w);
        }
        if (p.extra() != null) {   // 用户 extra 透传（不覆盖思考字段）
            for (java.util.Map.Entry<String, Object> e : p.extra().entrySet()) {
                if (e.getKey() != null && !root.containsKey(e.getKey())) {
                    root.put(e.getKey(), e.getValue());
                }
            }
        }
        for (java.util.Map.Entry<String, Object> e : root.entrySet()) {
            cfg.setExtraField(e.getKey(), e.getValue());
        }
        return cfg;
    }

    /**
     * 完整 Model（DeepAgent/直连 LlmClient 用）。 
     *
     * @param route 路由。
     * @param clientId 客户端ID。
     * @return 返回模型的结果。
     */
    public static Model model(Route route, String clientId) {
        return new Model(clientConfig(route, clientId), requestConfig(route));
    }
}
