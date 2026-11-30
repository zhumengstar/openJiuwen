/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.hooks;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.swarm.common.ModelConfiguration;
import com.openjiuwen.swarm.common.ModelConfiguration.ModelProfile;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Prompt-hook model adapter backed by agent-core-java and the active JiuwenSwarm model profile.
 *
 * @since 0.2.5
 */
public final class AgentCorePromptHookClient implements PromptHookClient {
    private static final int MAX_TOKENS = 1024;
    private final PromptCompletion completion;

    /** Create an adapter backed by a real Agent Core model. */
    public AgentCorePromptHookClient() {
        this(AgentCorePromptHookClient::invokeModel);
    }

    AgentCorePromptHookClient(PromptCompletion completion) {
        this.completion = completion;
    }

    @Override
    public String complete(String prompt, String modelName, long timeoutSeconds) throws Exception {
        ModelProfile profile = ModelConfiguration.active()
                .orElseThrow(() -> new IllegalStateException("prompt hook model is not configured"));
        String selectedModel = modelName == null || modelName.isBlank() ? profile.modelName() : modelName;
        return completion.complete(profile, prompt, selectedModel, timeoutSeconds);
    }

    static String invokeModel(ModelProfile profile, String prompt, String selectedModel,
            long timeoutSeconds) throws Exception {
        DefaultModelClientFactories.ensureRegistered();
        Model model = new Model(clientConfig(profile, timeoutSeconds), requestConfig(selectedModel));
        AssistantMessage response = model.invoke(List.of(new UserMessage(prompt)), null,
                0.0F, null, MAX_TOKENS, null, selectedModel, null, (float) timeoutSeconds, Map.of());
        return extractText(response == null ? null : response.getContent());
    }

    static ModelClientConfig clientConfig(ModelProfile profile, long timeoutSeconds) {
        return ModelClientConfig.builder()
                .clientId("jiuwenswarm-user-hook")
                .clientProvider(profile.provider())
                .apiKey(profile.apiKey())
                .apiBase(profile.apiBase())
                .timeout((double) timeoutSeconds)
                .maxRetries(0)
                .verifySsl(profile.verifySsl())
                .build();
    }

    static ModelRequestConfig requestConfig(String selectedModel) {
        return ModelRequestConfig.builder()
                .modelName(selectedModel)
                .temperature(0.0D)
                .maxTokens(MAX_TOKENS)
                .build();
    }

    static String extractText(Object content) {
        if (content == null) {
            return "";
        }
        if (content instanceof String text) {
            return text;
        }
        if (content instanceof List<?> blocks) {
            List<String> parts = new ArrayList<>();
            for (Object block : blocks) {
                if (block instanceof String text) {
                    parts.add(text);
                } else if (block instanceof Map<?, ?> map && map.get("text") != null) {
                    parts.add(String.valueOf(map.get("text")));
                }
            }
            return String.join("\n", parts);
        }
        return String.valueOf(content);
    }

    @FunctionalInterface
    interface PromptCompletion {
        String complete(ModelProfile profile, String prompt, String selectedModel,
                long timeoutSeconds) throws Exception;
    }
}
