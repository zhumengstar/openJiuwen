/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.orchestration;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.service.app.config.llm.LlmConfigResolver;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * MOA 运行时公共模型配置工具。Agent 装配统一由 MoaRuntimeAutoConfiguration 负责。
 *
 * @since 0.1.0
 */
public final class MoaModelFactory {
    private static final Logger LOGGER = LoggerFactory.getLogger(MoaModelFactory.class);

    private MoaModelFactory() {
    }

    /**
     * 模型鉴权配置解析（对齐《模型Header鉴权配置_修改方案》约定形态）：
     * 网关用 userId/token 自定义头鉴权时，apiKey 填 token 同值（或任意非空占位）——
     * SDK 0.1.15 原生 OpenAI 客户端强制 api_key 非空（validateConfig 拒 null/空串），
     * 出网为 {@code Authorization: Bearer <apiKey>} + 自定义头双发，网关容忍多余 Bearer
     * （用户 2026-09-03 确认）。api-key/api-base/model-name 均必填（fail-fast）。
     *
     * @param resolver resolver
     * @param properties properties
     * @return ResolvedLlmConfig
     */
    public static ResolvedLlmConfig resolveLlmConfig(LlmConfigResolver resolver, MoaProperties properties) {
        ResolvedLlmConfig config = resolver.resolve();
        Map<String, String> headers = properties.effectiveLlmHeaders();
        requireText(config.getApiKey(), "openjiuwen.service.llm.api-key");
        requireText(config.getApiBase(), "openjiuwen.service.llm.api-base");
        requireText(config.getModelName(), "openjiuwen.service.llm.model-name");
        if (!headers.isEmpty()) {
            // 仅打印 key 集合，不打印 value（token 敏感，与 apiKey 同一脱敏口径）
            LOGGER.info("[MOA-LLM-CONFIG] custom model headers enabled, keys={}", headers.keySet());
        }
        return config;
    }

    /**
     * 构建模型客户端配置（包内可见供单测钉 headers/apiKey 传递形态）。
     *
     * @param config 已解析的模型连接与请求配置
     * @param headers 部署提供的模型请求头
     * @return 配置了部署请求头与鉴权信息的模型实例
     */
    public static Model buildModel(ResolvedLlmConfig config, Map<String, String> headers) {
        return buildModel(config, headers, null);
    }

    /**
     * 构建带专用 thinking 请求参数的模型实例。该参数只用于路由分类、仲裁或条件判断等专用模型，
     * 不改变主 Agent 的模型配置；具体 provider 需支持 {@code enable_thinking} 请求字段。
     *
     * @param config 已解析的模型连接与请求配置
     * @param headers 部署提供的模型请求头
     * @param thinkingEnabled 是否启用模型 thinking
     * @return 配置了部署请求头及 thinking 请求参数的模型实例
     */
    public static Model buildModel(ResolvedLlmConfig config, Map<String, String> headers,
            Boolean thinkingEnabled) {
        DefaultModelClientFactories.ensureRegistered();
        ModelClientConfig.Builder clientConfig = ModelClientConfig.builder()
                .clientProvider(config.getProvider())
                .apiKey(config.getApiKey())
                .apiBase(config.getApiBase())
                .timeout(config.getTimeout().toMillis() / 1000.0D)
                .verifySsl(config.isSslVerify());
        if (!headers.isEmpty()) {
            clientConfig.headers(headers);
        }
        ModelRequestConfig requestConfig = ModelRequestConfig.builder()
                .modelName(config.getModelName())
                .temperature(config.getTemperature())
                .topP(config.getTopP())
                .build();
        if (thinkingEnabled != null) {
            requestConfig.setExtraField("enable_thinking", thinkingEnabled);
        }
        return new Model(clientConfig.build(), requestConfig);
    }

    private static void requireText(String value, String name) {
        if (!hasText(value)) {
            throw new IllegalStateException(name + " must not be blank");
        }
    }

    private static boolean hasText(String text) {
        return text != null && !text.isBlank();
    }
}
