/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.model.openai;

import com.openjiuwen.core.foundation.llm.Model.ModelClientFactory;
import com.openjiuwen.core.foundation.llm.modelclients.BaseModelClient;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;

/**
 * Named {@link ModelClientFactory} for the {@code JiuwenSwarmOpenAI}
 * provider. Promoted from the historical anonymous class inside
 * {@code SwarmAgentFactory.buildModel} into a stable plugin entry type
 * (plan §3.2, §4.3).
 */
public final class SwarmOpenAiModelClientFactory implements ModelClientFactory {

    @Override
    public String providerName() {
        return JiuwenSwarmOpenAiCompatibleModelClient.PROVIDER_NAME;
    }

    @Override
    public BaseModelClient create(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
        return new JiuwenSwarmOpenAiCompatibleModelClient(modelConfig, clientConfig);
    }
}
