/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.memory.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Configuration for the acceptance-only living assistant DeepAgent.
 *
 * @since 0.1.2
 */
@ConfigurationProperties(prefix = "openjiuwen.demo.memory-deepagent")
public class MemoryDeepAgentProperties {
    private String provider = "OpenAI";
    private String apiKey = "";
    private String apiBase = "";
    private String modelName = "deepseek-v4-pro";
    private boolean sslVerify;
    private String workspacePath = "target/memory-deepagent-workspace";
    private int maxIterations = 6;
    private double completionTimeout = 180.0;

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
    public String getWorkspacePath() {
        return workspacePath;
    }
    public void setWorkspacePath(String workspacePath) {
        this.workspacePath = workspacePath;
    }
    public int getMaxIterations() {
        return maxIterations;
    }
    public void setMaxIterations(int maxIterations) {
        this.maxIterations = maxIterations;
    }
    public double getCompletionTimeout() {
        return completionTimeout;
    }
    public void setCompletionTimeout(double completionTimeout) {
        this.completionTimeout = completionTimeout;
    }

    /**
     * Build model registration settings.
     *
     * @return model settings
     */
    public Map<String, Object> model() {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("model", modelName);
        model.put("temperature", 0.1);
        model.put("top_p", 0.8);
        return model;
    }

    /**
     * Build backend registration settings.
     *
     * @return backend settings
     */
    public Map<String, Object> backend() {
        Map<String, Object> backend = new LinkedHashMap<>();
        backend.put("provider", provider);
        backend.put("api_key", apiKey);
        backend.put("api_base", apiBase);
        backend.put("verify_ssl", sslVerify);
        backend.put("timeout", completionTimeout);
        return backend;
    }
}
