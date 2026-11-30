/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.concurrency.runtime;

import com.openjiuwen.example.concurrency.agent.ConcurrencyAgentRuntimeOptions;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shared external-model and throttle settings for the DFX-002 concurrency demo runtime.
 *
 * <p>Per the project convention, Spring {@code @ConfigurationProperties} lives in the
 * runtime layer under a distinguishing name ({@code *RuntimeProperties}); the semantic
 * {@code agent/} layer only sees the Spring-free {@link ConcurrencyAgentRuntimeOptions}
 * projection produced by {@link #toRuntimeOptions()}.</p>
 *
 * <p>Note: the DFX-002 {@code max-concurrent-tasks} admission configuration belongs to the
 * not-yet-merged {@code openjiuwen.service.concurrency.*} properties; this class only carries
 * the demo-local model and slow-task settings.</p>
 *
 * @since 0.1.0
 */
@ConfigurationProperties(prefix = "demo.throttle")
public class ConcurrencyRuntimeProperties {
    private final Llm llm = new Llm();
    private long slowTaskMillis = 3000L;

    /**
     * Returns the chat model properties.
     *
     * @return chat model properties
     */
    public Llm getLlm() {
        return llm;
    }

    /**
     * Returns the default slow-task sleep duration.
     *
     * @return slow-task millis
     */
    public long getSlowTaskMillis() {
        return slowTaskMillis;
    }

    public void setSlowTaskMillis(long slowTaskMillis) {
        this.slowTaskMillis = slowTaskMillis;
    }

    /**
     * Validates that required chat model properties are configured.
     */
    public void requireLlm() {
        llm.requireConfigured();
    }

    /**
     * Builds the Spring-free options handed to the semantic-layer DeepAgent factory.
     *
     * @return runtime options
     */
    public ConcurrencyAgentRuntimeOptions toRuntimeOptions() {
        return new ConcurrencyAgentRuntimeOptions(llm.maxIterations, (double) llm.completionTimeout.toSeconds(),
                modelConfig(), backendConfig(), slowTaskMillis);
    }

    /**
     * Creates the DeepAgent model configuration.
     *
     * @return model configuration
     */
    public Map<String, Object> modelConfig() {
        requireLlm();
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("model", llm.modelName);
        model.put("temperature", llm.temperature);
        model.put("top_p", llm.topP);
        return model;
    }

    /**
     * Creates the DeepAgent backend configuration.
     *
     * @return backend configuration
     */
    public Map<String, Object> backendConfig() {
        requireLlm();
        Map<String, Object> backend = new LinkedHashMap<>();
        backend.put("provider", llm.provider);
        backend.put("api_key", llm.apiKey);
        backend.put("api_base", llm.apiBase);
        backend.put("verify_ssl", llm.sslVerify);
        backend.put("timeout", llm.timeout.toSeconds());
        return backend;
    }

    /**
     * Chat model settings.
     *
     * @since 0.1.0
     */
    public static class Llm {
        private String provider = "OpenAI";
        private String apiKey = "";
        private String apiBase = "";
        private String modelName = "";
        private boolean sslVerify = true;
        private double temperature;
        private double topP = 0.8D;
        private Duration timeout = Duration.ofSeconds(120);
        private Duration completionTimeout = Duration.ofSeconds(600);
        private int maxIterations = 12;

        void requireConfigured() {
            requireText(provider, "demo.throttle.llm.provider");
            requireText(apiKey, "demo.throttle.llm.api-key");
            requireText(apiBase, "demo.throttle.llm.api-base");
            requireText(modelName, "demo.throttle.llm.model-name");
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

        public double getTemperature() {
            return temperature;
        }

        public void setTemperature(double temperature) {
            this.temperature = temperature;
        }

        public double getTopP() {
            return topP;
        }

        public void setTopP(double topP) {
            this.topP = topP;
        }

        public Duration getTimeout() {
            return timeout;
        }

        public void setTimeout(Duration timeout) {
            this.timeout = timeout;
        }

        public Duration getCompletionTimeout() {
            return completionTimeout;
        }

        public void setCompletionTimeout(Duration completionTimeout) {
            this.completionTimeout = completionTimeout;
        }

        public int getMaxIterations() {
            return maxIterations;
        }

        public void setMaxIterations(int maxIterations) {
            this.maxIterations = maxIterations;
        }
    }

    private static void requireText(String value, String property) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(property + " is required");
        }
    }
}
