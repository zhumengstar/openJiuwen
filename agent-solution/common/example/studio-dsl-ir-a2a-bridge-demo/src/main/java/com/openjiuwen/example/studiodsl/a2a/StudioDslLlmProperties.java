/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.a2a;

/**
 * LLM credentials nested under {@link StudioDslDemoProperties} (env / YAML only).
 *
 * @since 0.1.1
 */
public class StudioDslLlmProperties {
    private String provider = "OpenAI";
    private String apiKey = "";
    private String apiBase = "";
    private String modelName = "";

    /**
     * Validates required LLM settings are present.
     *
     * @throws IllegalStateException if api key / base / model is missing
     */
    void requireConfigured() {
        if (apiKey == null || apiKey.isBlank() || "your-api-key-here".equals(apiKey)) {
            throw new IllegalStateException(
                    "Missing LLM_API_KEY / openjiuwen.demo.studio-dsl.llm.api-key"
                            + " (do not write secrets into source or committed files).");
        }
        if (apiBase == null || apiBase.isBlank()) {
            throw new IllegalStateException("openjiuwen.demo.studio-dsl.llm.api-base is required");
        }
        if (modelName == null || modelName.isBlank()) {
            throw new IllegalStateException("openjiuwen.demo.studio-dsl.llm.model-name is required");
        }
    }

    /**
     * Model provider type (OpenAI-compatible).
     *
     * @return provider name
     */
    public String getProvider() {
        return provider;
    }

    /**
     * Sets model provider type.
     *
     * @param provider provider name
     */
    public void setProvider(String provider) {
        this.provider = provider;
    }

    /**
     * API key (never commit real values).
     *
     * @return api key
     */
    public String getApiKey() {
        return apiKey;
    }

    /**
     * Sets API key.
     *
     * @param apiKey api key
     */
    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    /**
     * OpenAI-compatible API base URL.
     *
     * @return api base
     */
    public String getApiBase() {
        return apiBase;
    }

    /**
     * Sets API base URL.
     *
     * @param apiBase api base
     */
    public void setApiBase(String apiBase) {
        this.apiBase = apiBase;
    }

    /**
     * Model name passed into IR extension.
     *
     * @return model name
     */
    public String getModelName() {
        return modelName;
    }

    /**
     * Sets model name.
     *
     * @param modelName model name
     */
    public void setModelName(String modelName) {
        this.modelName = modelName;
    }
}
