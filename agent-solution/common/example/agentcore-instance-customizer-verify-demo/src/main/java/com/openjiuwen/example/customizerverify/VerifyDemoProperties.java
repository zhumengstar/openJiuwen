/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.customizerverify;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Model and workspace configuration shared by the two hosted verification agents.
 *
 * @since 0.1.2
 */
@ConfigurationProperties(prefix = "openjiuwen.demo.verify")
public class VerifyDemoProperties {
    private String provider = "OpenAI";
    private String apiKey = "";
    private String apiBase = "http://127.0.0.1:9";
    private String modelName = "dummy";
    private boolean sslVerify = false;
    private int maxIterations = 4;
    private String workspacePath = "target/verify-workspaces";
    private boolean factoryDestroyThrows;

    /** 按任务工厂产出的对象类型：deepagent（默认）或 plain（非 BaseAgent/DeepAgent 的对象）。 */
    private String factoryAgentType = "deepagent";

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

    public String getWorkspacePath() {
        return workspacePath;
    }

    public void setWorkspacePath(String workspacePath) {
        this.workspacePath = workspacePath;
    }

    public boolean isFactoryDestroyThrows() {
        return factoryDestroyThrows;
    }

    public void setFactoryDestroyThrows(boolean factoryDestroyThrows) {
        this.factoryDestroyThrows = factoryDestroyThrows;
    }

    public String getFactoryAgentType() {
        return factoryAgentType;
    }

    public void setFactoryAgentType(String factoryAgentType) {
        this.factoryAgentType = factoryAgentType;
    }

    /**
     * Validates that the model configuration is present.
     */
    public void requireConfigured() {
        requireText(apiKey, "openjiuwen.demo.verify.api-key");
        requireText(apiBase, "openjiuwen.demo.verify.api-base");
        requireText(modelName, "openjiuwen.demo.verify.model-name");
    }

    private static void requireText(String value, String key) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(key + " is required");
        }
    }
}
