/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.web;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.swarm.common.ModelConfiguration.ModelProfile;

import java.util.List;
import java.util.Map;

/** Agent-core implementation of the model connectivity probe. */
final class AgentCoreModelProbe implements ModelProbe {
    private static final float PROBE_TIMEOUT_SECONDS = 25.0F;

    @Override
    public void validate(ModelProfile profile) throws Exception {
        DefaultModelClientFactories.ensureRegistered();
        ModelClientConfig clientConfig = ModelClientConfig.builder()
                .clientId("jiuwenswarm-config-probe")
                .clientProvider(profile.provider())
                .apiKey(profile.apiKey())
                .apiBase(profile.apiBase())
                .timeout(PROBE_TIMEOUT_SECONDS)
                .maxRetries(0)
                .verifySsl(profile.verifySsl())
                .build();
        ModelRequestConfig requestConfig = ModelRequestConfig.builder()
                .modelName(profile.modelName())
                .temperature(profile.temperature())
                .topP(profile.topP())
                .maxTokens(3)
                .build();
        Model model = new Model(clientConfig, requestConfig);
        AssistantMessage response = invoke(model, 3);
        if (!hasOutput(response)) {
            response = invoke(model, 16);
        }
        if (!hasOutput(response)) {
            throw new IllegalStateException("Model returned an empty response");
        }
    }

    private static AssistantMessage invoke(Model model, int maxTokens) throws Exception {
        return model.invoke(List.of(new UserMessage("Hi")), null,
                null, null, maxTokens, null, null, null, PROBE_TIMEOUT_SECONDS, Map.of());
    }

    private static boolean hasOutput(AssistantMessage response) {
        if (response == null) {
            return false;
        }
        if (response.getContent() != null && !String.valueOf(response.getContent()).isBlank()) {
            return true;
        }
        if (response.getReasoningContent() != null && !response.getReasoningContent().isBlank()) {
            return true;
        }
        return response.getUsageMetadata() != null && response.getUsageMetadata().getOutputTokens() > 0;
    }
}
