/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.contextcompression;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;

/**
 * Startup configuration following core's FullCompactProcessorConfig conventions.
 * Token counts are estimates; the summary input cap is not a model capacity declaration.
 *
 * @since 2026-10-15
 */
public class StructuredCompactProcessorConfig {
    private static final ObjectMapper JSON = new ObjectMapper();

    @JsonProperty("trigger_total_tokens")
    private int triggerTotalTokens = 180000;
    @JsonProperty("compression_call_max_tokens")
    private int compressionCallMaxTokens = 200000;
    @JsonProperty("messages_to_keep")
    private int messagesToKeep = 10;
    private ModelRequestConfig model;
    @JsonProperty("model_client")
    private ModelClientConfig modelClient;
    @JsonProperty("identifier_limit")
    private int identifierLimit = 300;
    @JsonProperty("min_middle_retention_ratio")
    private double minMiddleRetentionRatio = 0.10;

    /**
     * Returns the estimated token threshold for triggering compression.
     *
     * @return absolute trigger threshold; compression starts strictly above it
     */
    public int getTriggerTotalTokens() {
        return triggerTotalTokens;
    }

    /**
     * Sets the estimated token threshold for triggering compression.
     *
     * @param value positive trigger threshold
     * @throws IllegalArgumentException if the threshold is not positive
     */
    public void setTriggerTotalTokens(int value) {
        requirePositive(value, "triggerTotalTokens");
        triggerTotalTokens = value;
    }

    /**
     * Returns the input token limit for each summary model request.
     *
     * @return maximum estimated input tokens in one summary request, excluding its output
     */
    public int getCompressionCallMaxTokens() {
        return compressionCallMaxTokens;
    }

    /**
     * Sets the input token limit for each summary model request.
     *
     * @param value positive summary input cap; choose to fit the summary model with its output reserve
     * @throws IllegalArgumentException if the input limit is not positive
     */
    public void setCompressionCallMaxTokens(int value) {
        requirePositive(value, "compressionCallMaxTokens");
        compressionCallMaxTokens = value;
    }

    /**
     * Returns the target number of recent messages to preserve without compression.
     *
     * @return recent message target; whole API rounds and incomplete suffixes may increase it
     */
    public int getMessagesToKeep() {
        return messagesToKeep;
    }

    /**
     * Sets the target number of recent messages to preserve without compression.
     *
     * @param value nonnegative recent message target; zero still protects incomplete suffixes
     * @throws IllegalArgumentException if the message target is negative
     */
    public void setMessagesToKeep(int value) {
        if (value < 0) {
            throw new IllegalArgumentException("messagesToKeep must be nonnegative");
        }
        messagesToKeep = value;
    }

    /**
     * Returns the summary model request configuration.
     *
     * @return core summary request configuration; the rail may supply agent defaults
     */
    public ModelRequestConfig getModel() {
        return model;
    }

    /**
     * Sets the summary model request configuration.
     *
     * @param value core summary request configuration
     */
    public void setModel(ModelRequestConfig value) {
        model = value;
    }

    /**
     * Returns the summary model client configuration.
     *
     * @return core summary client configuration; the rail may supply agent defaults
     */
    public ModelClientConfig getModelClient() {
        return modelClient;
    }

    /**
     * Sets the summary model client configuration.
     *
     * @param value core summary client configuration
     */
    public void setModelClient(ModelClientConfig value) {
        modelClient = value;
    }

    /**
     * Returns the limit on identifiers selected for protection.
     *
     * @return maximum size of the complete selected identifier protection set
     */
    public int getIdentifierLimit() {
        return identifierLimit;
    }

    /**
     * Sets the limit on identifiers selected for protection.
     *
     * @param value positive maximum selected identifiers
     * @throws IllegalArgumentException if the identifier limit is not positive
     */
    public void setIdentifierLimit(int value) {
        requirePositive(value, "identifierLimit");
        identifierLimit = value;
    }

    /**
     * Returns the minimum retained token fraction required to accept a model summary.
     *
     * @return minimum ratio of final summary tokens to original middle tokens
     */
    public double getMinMiddleRetentionRatio() {
        return minMiddleRetentionRatio;
    }

    /**
     * Sets the minimum retained token fraction required to accept a model summary.
     *
     * @param value finite minimum retention fraction in (0, 1)
     * @throws IllegalArgumentException if the fraction is not finite or outside (0, 1)
     */
    public void setMinMiddleRetentionRatio(double value) {
        if (!Double.isFinite(value) || value <= 0 || value >= 1) {
            throw new IllegalArgumentException("minMiddleRetentionRatio must be finite and in (0, 1)");
        }
        minMiddleRetentionRatio = value;
    }

    /**
     * Validate effective values before installing the processor.
     */
    public void validate() {
        requirePositive(triggerTotalTokens, "triggerTotalTokens");
        requirePositive(compressionCallMaxTokens, "compressionCallMaxTokens");
        requirePositive(identifierLimit, "identifierLimit");
        setMessagesToKeep(messagesToKeep);
        setMinMiddleRetentionRatio(minMiddleRetentionRatio);
        if ((model == null) != (modelClient == null)) {
            throw new IllegalArgumentException("model and modelClient must both be configured, or both omitted");
        }
        if (model != null && (model.getModelName() == null || model.getModelName().isBlank()
                || (model.getMaxTokens() != null && model.getMaxTokens() <= 0))) {
            throw new IllegalArgumentException("model requires a name and positive maxTokens when specified");
        }
        if (modelClient != null && (!Double.isFinite(modelClient.getTimeout()) || modelClient.getTimeout() <= 0
                || modelClient.getTimeout() > Long.MAX_VALUE / 3e9)) {
            throw new IllegalArgumentException("modelClient timeout must be finite, positive and representable");
        }
    }

    StructuredCompactProcessorConfig snapshot() {
        validate();
        // Copy mutable core configurations too; never serialize them into logs or exceptions.
        StructuredCompactProcessorConfig copy = new StructuredCompactProcessorConfig();
        copy.triggerTotalTokens = triggerTotalTokens;
        copy.compressionCallMaxTokens = compressionCallMaxTokens;
        copy.messagesToKeep = messagesToKeep;
        copy.identifierLimit = identifierLimit;
        copy.minMiddleRetentionRatio = minMiddleRetentionRatio;
        try {
            copy.model = model == null ? null : JSON.convertValue(model, ModelRequestConfig.class);
            copy.modelClient = modelClient == null ? null : JSON.convertValue(modelClient, ModelClientConfig.class);
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("cannot snapshot model configuration");
        }
        return copy;
    }

    private static void requirePositive(int value, String field) {
        if (value <= 0) {
            throw new IllegalArgumentException(field + " must be positive");
        }
    }
}
