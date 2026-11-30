/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.hosted.research;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.io.Resource;

/**
 * Configuration for the two research roles and their shared model connection.
 *
 * @since 0.1.1
 */
@ConfigurationProperties(prefix = "openjiuwen.demo.research")
public class ResearchCollaborationProperties {
    private Llm llm = new Llm();
    private Agent agentA = new Agent();
    private Agent agentB = new Agent();
    private Resource knowledgeBase;

    public Llm getLlm() {
        return llm;
    }
    public void setLlm(Llm llm) {
        this.llm = llm;
    }
    public Agent getAgentA() {
        return agentA;
    }
    public void setAgentA(Agent agentA) {
        this.agentA = agentA;
    }
    public Agent getAgentB() {
        return agentB;
    }
    public void setAgentB(Agent agentB) {
        this.agentB = agentB;
    }
    public Resource getKnowledgeBase() {
        return knowledgeBase;
    }
    public void setKnowledgeBase(Resource knowledgeBase) {
        this.knowledgeBase = knowledgeBase;
    }

    /**
     * Validate required runtime configuration.
     *
     * @throws IllegalStateException when required configuration is missing
     */
    public void validate() {
        requireText(llm.apiKey, "LLM_API_KEY / openjiuwen.demo.research.llm.api-key");
        requireText(llm.apiBase, "openjiuwen.demo.research.llm.api-base");
        requireText(llm.modelName, "openjiuwen.demo.research.llm.model-name");
        requireText(llm.provider, "openjiuwen.demo.research.llm.provider");
        if (llm.timeoutSeconds <= 0 || llm.maxRetries < 0) {
            throw new IllegalStateException("LLM timeout must be positive and max-retries must be non-negative");
        }
        agentA.validate("agent-a");
        agentB.validate("agent-b");
        if (knowledgeBase == null) {
            throw new IllegalStateException("openjiuwen.demo.research.knowledge-base is required");
        }
    }

    private static void requireText(String value, String key) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(key + " is required");
        }
    }

    /**
     * Shared LLM connection settings.
     *
     * @since 0.1.1
     */
    public static class Llm {
        private String provider;
        private String apiKey;
        private String apiBase;
        private String modelName;
        private boolean sslVerify;
        private double timeoutSeconds = 120;
        private int maxRetries = 2;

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
        public double getTimeoutSeconds() {
            return timeoutSeconds;
        }
        public void setTimeoutSeconds(double timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
        }
        public int getMaxRetries() {
            return maxRetries;
        }
        public void setMaxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
        }
    }

    /**
     * Per-agent prompt and workspace settings.
     *
     * @since 0.1.1
     */
    public static class Agent {
        private Resource prompt;
        private String workspace;
        private int maxIterations = 8;
        private double completionTimeoutSeconds = 600;

        private void validate(String role) {
            requireText(workspace, "openjiuwen.demo.research." + role + ".workspace");
            if (prompt == null || maxIterations <= 0 || completionTimeoutSeconds <= 0) {
                throw new IllegalStateException(role + " requires a prompt, positive max-iterations and timeout");
            }
        }

        public Resource getPrompt() {
            return prompt;
        }
        public void setPrompt(Resource prompt) {
            this.prompt = prompt;
        }
        public String getWorkspace() {
            return workspace;
        }
        public void setWorkspace(String workspace) {
            this.workspace = workspace;
        }
        public int getMaxIterations() {
            return maxIterations;
        }
        public void setMaxIterations(int maxIterations) {
            this.maxIterations = maxIterations;
        }
        public double getCompletionTimeoutSeconds() {
            return completionTimeoutSeconds;
        }
        public void setCompletionTimeoutSeconds(double completionTimeoutSeconds) {
            this.completionTimeoutSeconds = completionTimeoutSeconds;
        }
    }
}
