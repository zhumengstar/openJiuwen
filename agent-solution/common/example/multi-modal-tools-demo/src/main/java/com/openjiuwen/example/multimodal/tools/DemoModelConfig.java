/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multimodal.tools;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;

import java.util.Map;
import java.util.function.Function;

/**
 * 视觉模型配置，只从环境变量读取，API Key 不落盘。
 *
 * <p>同一个视觉模型既驱动 ReActAgent 主循环，也供 {@code document_extract} 与 {@code vote_answer} 工具直接调用；
 * 三者只在采样温度上不同：主循环与提取用主循环温度（默认 0，结果稳定），
 * 投票默认 0.7（采样之间要有差异，多数投票才有意义）。</p>
 *
 * @param provider          模型客户端提供方，缺省 OpenAI（OpenAI 兼容接口）
 * @param apiKey            API Key，缺失时为 null
 * @param apiBase           OpenAI 兼容端点
 * @param modelName         视觉模型名
 * @param isSslVerify       是否校验证书
 * @param agentTemperature  主循环采样温度
 * @param voteTemperature   投票采样温度
 * @param maxTokens         单次回复最大 token 数
 * @since 2026-10-22
 */
public record DemoModelConfig(String provider, String apiKey, String apiBase, String modelName, boolean isSslVerify,
        double agentTemperature, double voteTemperature, int maxTokens) {
    private static final String DEFAULT_PROVIDER = "OpenAI";
    private static final String DEFAULT_MODEL = "qwen3-vl-plus";
    private static final double DEFAULT_AGENT_TEMPERATURE = 0.0;
    private static final double DEFAULT_VOTE_TEMPERATURE = 0.7;
    private static final int DEFAULT_MAX_TOKENS = 4096;
    private static final int MAX_RETRIES = 3;

    /**
     * 从进程环境变量读取配置。
     *
     * @return 配置
     */
    public static DemoModelConfig fromEnv() {
        return from(System.getenv());
    }

    /**
     * 从给定的环境变量表读取配置，便于测试。
     *
     * @param env 环境变量表
     * @return 配置
     */
    static DemoModelConfig from(Map<String, String> env) {
        Function<String, String> get = key -> {
            String value = env.get(key);
            return value == null || value.isBlank() ? null : value.trim();
        };
        return new DemoModelConfig(orDefault(get.apply("VISION_PROVIDER"), DEFAULT_PROVIDER),
                get.apply("VISION_API_KEY"), orDefault(get.apply("VISION_BASE_URL"), ""),
                orDefault(get.apply("VISION_MODEL"), DEFAULT_MODEL),
                !"false".equalsIgnoreCase(get.apply("VISION_SSL_VERIFY")),
                parseDouble(get.apply("VISION_TEMPERATURE"), DEFAULT_AGENT_TEMPERATURE),
                parseDouble(get.apply("VOTE_TEMPERATURE"), DEFAULT_VOTE_TEMPERATURE),
                parseInt(get.apply("VISION_MAX_TOKENS"), DEFAULT_MAX_TOKENS));
    }

    /**
     * 是否已配置 API Key。
     *
     * @return 有 key 时为 true
     */
    public boolean hasApiKey() {
        return apiKey != null;
    }

    /**
     * 构建供 {@code vote_answer} 直接调用的视觉模型。
     *
     * @return 视觉模型
     * @throws IllegalStateException 未配置 API Key 时抛出
     */
    public Model buildVoteModel() {
        return buildModel(voteTemperature);
    }

    /**
     * 构建供 {@code document_extract} 直接调用的视觉模型，采样温度与主循环一致。
     *
     * @return 视觉模型
     * @throws IllegalStateException 未配置 API Key 时抛出
     */
    public Model buildExtractModel() {
        return buildModel(agentTemperature);
    }

    /**
     * 按给定采样温度构建视觉模型。
     *
     * @param temperature 采样温度
     * @return 视觉模型
     * @throws IllegalStateException 未配置 API Key 时抛出
     */
    private Model buildModel(double temperature) {
        requireApiKey();
        ModelClientConfig clientConfig = ModelClientConfig.builder()
                .clientProvider(provider)
                .apiKey(apiKey)
                .apiBase(apiBase)
                .maxRetries(MAX_RETRIES)
                .verifySsl(isSslVerify)
                .build();
        ModelRequestConfig requestConfig = ModelRequestConfig.builder()
                .modelName(modelName)
                .temperature(temperature)
                .maxTokens(maxTokens)
                .build();
        return new Model(clientConfig, requestConfig);
    }

    /**
     * 未配置 API Key 时快速失败。
     *
     * @throws IllegalStateException 未配置 API Key 时抛出
     */
    public void requireApiKey() {
        if (!hasApiKey()) {
            throw new IllegalStateException("VISION_API_KEY is not set");
        }
    }

    /**
     * 返回非空值或缺省值。
     *
     * @param value        原值
     * @param defaultValue 缺省值
     * @return 结果
     */
    private static String orDefault(String value, String defaultValue) {
        return value == null ? defaultValue : value;
    }

    /**
     * 解析浮点数，非法或缺失时取缺省值。
     *
     * @param value        原值
     * @param defaultValue 缺省值
     * @return 结果
     */
    private static double parseDouble(String value, double defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * 解析正整数，非法、非正或缺失时取缺省值。
     *
     * @param value        原值
     * @param defaultValue 缺省值
     * @return 结果
     */
    private static int parseInt(String value, int defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value);
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * 打印用的配置摘要，不含 API Key。
     *
     * @return 摘要
     */
    @Override
    public String toString() {
        return "DemoModelConfig[provider=" + provider + ", apiBase=" + apiBase + ", model=" + modelName
                + ", apiKey=" + (hasApiKey() ? "***" : "<unset>") + ", agentTemperature=" + agentTemperature
                + ", voteTemperature=" + voteTemperature + ", maxTokens=" + maxTokens + "]";
    }
}
