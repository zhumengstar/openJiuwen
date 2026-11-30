/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent;

import com.openjiuwen.core.foundation.llm.modelclients.OpenAiCompatibleModelClient;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * OpenAI-wire client adjustments required by the JiuwenSwarm Python 0.2.5 model path.
 *
 * <p><b>Legacy fallback path.</b> The plugin JAR
 * ({@code jiuwenswarm-plugin-model-openai}) carries the primary copy of this
 * behaviour; this host-side class is only exercised when the Cordis plugin
 * host failed to start or the bundled plugin slot is absent (plan §4.6).
 * Its constructor logs at WARN so a request served by this copy instead of
 * the plugin copy is visible.
 */
public class SwarmOpenAiCompatibleModelClient extends OpenAiCompatibleModelClient {
    private static final Logger LOG = LoggerFactory.getLogger(SwarmOpenAiCompatibleModelClient.class);

    /** Provider name used only inside AgentServer; browser configuration remains {@code OpenAI}. */
    public static final String PROVIDER_NAME = "JiuwenSwarmOpenAI";

    public SwarmOpenAiCompatibleModelClient(ModelRequestConfig modelConfig, ModelClientConfig modelClientConfig) {
        super(modelConfig, modelClientConfig);
        LOG.warn("LEGACY fallback model client instantiated (plugin JAR did NOT serve this "
                + "request path): class={}, model={}", getClass().getName(), modelConfig.getModelName());
    }

    @Override
    protected Map<String, Object> buildRequestParams(Object messages, Object tools, Number temperature, Number topP,
            String model, String stop, Integer maxTokens, boolean stream, Map<String, Object> extraKwargs) {
        Map<String, Object> params = super.buildRequestParams(messages, tools, temperature, topP, model, stop,
                maxTokens, stream, extraKwargs);

        // Python's product path leaves sampling to the provider. The upstream Java client currently fills
        // 0.95/0.1 defaults, so remove both fields from the actual wire request.
        params.remove("temperature");
        params.remove("top_p");

        String resolvedModel = String.valueOf(params.getOrDefault("model", ""));
        if (resolvedModel.startsWith("MiniMax-M")) {
            // Python's OpenAI SDK merges extra_body into the HTTP JSON object. Agent Core's
            // Java client serializes this map directly, so this vendor extension must already
            // be a top-level field instead of a literal "extra_body" object.
            params.put("reasoning_split", true);
        }
        return params;
    }
}
