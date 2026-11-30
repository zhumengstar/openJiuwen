/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.service.app.config.llm.LlmConfigResolver;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * 模型 header 鉴权配置（对齐《模型Header鉴权配置_修改方案》约定形态）：
 * headers 透传进 ModelClientConfig、空值剔除；apiKey 填 token 同值无条件必填
 * （SDK 原生客户端 validateConfig 拒空/ null，出网 Bearer + 自定义头双发）。
 *
 * @since 0.1.0
 */
class MoaLlmHeaderAuthConfigTest {
    private static ResolvedLlmConfig resolvedConfig(String apiKey) {
        return ResolvedLlmConfig.builder()
                .provider("OpenAI")
                .apiKey(apiKey)
                .apiBase("https://model-gateway.example.com")
                .modelName("test-model")
                .sslVerify(false)
                .systemPrompt("sp")
                .temperature(0.0)
                .topP(0.8)
                .timeout(Duration.ofSeconds(60))
                .contextWindowLimit(32000)
                .maxIterations(12)
                .build();
    }

    /**
     * resolver 是 final 类，resolve() 用 Mockito 桩（inline mock-maker 支持final）。
     *
     * @param config 已解析的模型连接与请求配置
     * @return 返回指定解析配置的模型配置解析器桩
     */
    private static LlmConfigResolver resolverReturning(ResolvedLlmConfig config) {
        LlmConfigResolver resolver = mock(LlmConfigResolver.class);
        when(resolver.resolve()).thenReturn(config);
        return resolver;
    }

    private static MoaProperties props(Map<String, String> headers) {
        return new MoaProperties(new MoaProperties.Llm(headers));
    }

    @Test
    void effectiveHeadersDropBlankValuesAndKeys() {
        // env 占位空串（LLM_HEADER_USERID 未配置）不得变成空值 header 发出
        Map<String, String> raw = new HashMap<>();
        raw.put("userId", "");
        raw.put("token", " t ");
        raw.put(" ", "x");
        raw.put(null, "y");

        assertThat(props(raw).effectiveLlmHeaders()).containsExactly(Map.entry("token", "t"));
    }

    @Test
    void nullSafeWhenLlmSectionUnbound() {
        assertThat(new MoaProperties(null).effectiveLlmHeaders()).isEmpty();
        assertThat(props(null).effectiveLlmHeaders()).isEmpty();
    }

    @Test
    void modelClientConfigCarriesCustomHeadersAndTokenValuedApiKey() {
        // 约定形态：apiKey 填 token 同值——SDK 原生客户端可构建，出网 Bearer + headers 双发
        Model model = MoaModelFactory.buildModel(resolvedConfig("tk1"),
                Map.of("userId", "u1", "token", "tk1"));

        ModelClientConfig clientConfig = model.getModelClientConfig();
        assertThat(clientConfig.getHeaders()).containsOnlyKeys("userId", "token");
        assertThat(clientConfig.getHeaders()).containsEntry("userId", "u1");
        assertThat(clientConfig.getHeaders()).containsEntry("token", "tk1");
        assertThat(clientConfig.getApiKey()).isEqualTo("tk1");
    }

    @Test
    void blankHeadersOmittedFromClientConfig() {
        Model model = MoaModelFactory.buildModel(resolvedConfig("sk-x"), Map.of());

        ModelClientConfig clientConfig = model.getModelClientConfig();
        assertThat(clientConfig.getHeaders()).isNotNull().isEmpty();
        assertThat(clientConfig.getApiKey()).isEqualTo("sk-x");
    }

    @Test
    void classifierThinkingSwitchPreservesBaseModel() {
        Model disabled = MoaModelFactory.buildModel(resolvedConfig("sk-x"), Map.of(), false);
        Model enabled = MoaModelFactory.buildModel(resolvedConfig("sk-x"), Map.of(), true);
        Model base = MoaModelFactory.buildModel(resolvedConfig("sk-x"), Map.of());

        assertThat(disabled.getModelConfig().getExtraFields()).containsEntry("enable_thinking", false);
        assertThat(enabled.getModelConfig().getExtraFields()).containsEntry("enable_thinking", true);
        assertThat(base.getModelConfig().getExtraFields()).isEmpty();
    }

    @Test
    void apiKeyStillRequiredEvenWithHeaders() {
        // SDK 原生客户端 validateConfig 拒空 api_key（启动即抛），配置面同步 fail-fast
        assertThatThrownBy(() -> MoaModelFactory.resolveLlmConfig(
                resolverReturning(resolvedConfig("")), props(Map.of("userId", "u1"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("openjiuwen.service.llm.api-key");
    }

    @Test
    void apiBaseAndModelNameRemainRequired() {
        ResolvedLlmConfig noBase = ResolvedLlmConfig.builder()
                .apiKey("tk1")
                .modelName("m")
                .timeout(Duration.ofSeconds(60))
                .temperature(0.0)
                .topP(0.8)
                .sslVerify(false)
                .build();

        assertThatThrownBy(() -> MoaModelFactory.resolveLlmConfig(
                resolverReturning(noBase), props(Map.of("userId", "u1"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("api-base");
    }
}
