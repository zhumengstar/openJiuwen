/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.memory.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for the acceptance-only living assistant WorkflowAgent.
 *
 * @since 0.1.2
 */
@ConfigurationProperties(prefix = "openjiuwen.demo.memory-workflowagent")
public class MemoryWorkflowAgentProperties {
    private String provider = "OpenAI";
    private String apiKey = "";
    private String apiBase = "";
    private String modelName = "deepseek-v4-pro";
    private boolean sslVerify;
    private double temperature = 0.1;
    private int maxTokens = 4096;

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
    public double getTemperature() {
        return temperature;
    }
    public void setTemperature(double temperature) {
        this.temperature = temperature;
    }
    public int getMaxTokens() {
        return maxTokens;
    }
    public void setMaxTokens(int maxTokens) {
        this.maxTokens = maxTokens;
    }
}
