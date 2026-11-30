/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.hosted.react;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration shared by the two hosted travel agents.
 *
 * @since 0.1.2
 */
@ConfigurationProperties(prefix = "openjiuwen.demo.hosted")
public class HostedReactTravelProperties {
    private String agentAId = "agent-a";
    private String agentBId = "agent-b";
    private String defaultAgent = "";
    private String provider = "OpenAI";
    private String apiKey = "";
    private String apiBase = "";
    private String modelName = "";
    private boolean sslVerify = true;
    private int maxIterations = 4;

    /**
     * Validates that the required model configuration is available.
     */
    public void requireConfigured() {
        requireText(apiKey, "openjiuwen.demo.hosted.api-key");
        requireText(apiBase, "openjiuwen.demo.hosted.api-base");
        requireText(modelName, "openjiuwen.demo.hosted.model-name");
    }

    private static void requireText(String value, String key) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(key + " is required");
        }
    }

    public String getAgentAId() {
        return agentAId;
    }

    public void setAgentAId(String agentAId) {
        this.agentAId = agentAId;
    }

    public String getAgentBId() {
        return agentBId;
    }

    public void setAgentBId(String agentBId) {
        this.agentBId = agentBId;
    }

    public String getDefaultAgent() {
        return defaultAgent;
    }

    public void setDefaultAgent(String defaultAgent) {
        this.defaultAgent = defaultAgent;
    }

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getApiBase() {
        return apiBase;
    }

    public void setApiBase(String apiBase) {
        this.apiBase = apiBase;
    }

    public String getModelName() {
        return modelName;
    }

    public void setModelName(String modelName) {
        this.modelName = modelName;
    }

    public boolean isSslVerify() {
        return sslVerify;
    }

    public void setSslVerify(boolean sslVerify) {
        this.sslVerify = sslVerify;
    }

    public int getMaxIterations() {
        return maxIterations;
    }

    public void setMaxIterations(int maxIterations) {
        this.maxIterations = maxIterations;
    }
}
