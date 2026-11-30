/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.model.openai;

import com.openjiuwen.core.foundation.llm.modelclients.OpenAiCompatibleModelClient;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * OpenAI-wire client adjustments required by the JiuwenSwarm Python 0.2.5 model path.
 *
 * <p>Migrated byte-for-byte from
 * {@code jiuwenswarm-server/.../agent/SwarmOpenAiCompatibleModelClient.java}
 * into the Cordis plugin JAR (plan §3.2 + §4.3). Behaviour is
 * intentionally identical so the existing compatibility tests covering
 * the wire format continue to back this implementation.
 */
public class JiuwenSwarmOpenAiCompatibleModelClient extends OpenAiCompatibleModelClient {

    private static final Logger LOG =
            LoggerFactory.getLogger(JiuwenSwarmOpenAiCompatibleModelClient.class);

    /** Provider name used by the plugin; mirrors the historical Swarm server value. */
    public static final String PROVIDER_NAME = "JiuwenSwarmOpenAI";

    public JiuwenSwarmOpenAiCompatibleModelClient(ModelRequestConfig modelConfig,
                                                  ModelClientConfig modelClientConfig) {
        super(modelConfig, modelClientConfig);
        // One INFO line per client instantiation. The classloader identity is the hard
        // proof: the plugin JAR's client is loaded by a PluginClassLoader, while the
        // host legacy copy would show the application classloader.
        LOG.info("Cordis: model client instantiated: class={}, classLoader={}, pluginApi={}",
                getClass().getName(), getClass().getClassLoader().getClass().getName(),
                getClass().getClassLoader() instanceof
                        com.openjiuwen.swarm.plugin.loader.PluginClassLoader ? "PLUGIN-JAR" : "HOST");
    }

    @Override
    protected Map<String, Object> buildRequestParams(Object messages, Object tools, Number temperature,
                                                     Number topP, String model, String stop, Integer maxTokens,
                                                     boolean stream, Map<String, Object> extraKwargs) {
        Map<String, Object> params = super.buildRequestParams(messages, tools, temperature, topP, model, stop,
                maxTokens, stream, extraKwargs);

        // Python's product path leaves sampling to the provider. The upstream Java client
        // currently fills 0.95/0.1 defaults, so remove both fields from the actual wire
        // request.
        params.remove("temperature");
        params.remove("top_p");

        String resolvedModel = String.valueOf(params.getOrDefault("model", ""));
        if (resolvedModel.startsWith("MiniMax-M")) {
            // Python's OpenAI SDK merges extra_body into the HTTP JSON object. Agent Core's
            // Java client serializes this map directly, so this vendor extension must already
            // be a top-level field instead of a literal "extra_body" object.
            params.put("reasoning_split", true);
        }
        LOG.debug("Cordis: plugin client built request params: model={}, samplingParamsStripped={}, "
                        + "reasoningSplit={}", resolvedModel,
                !params.containsKey("temperature") && !params.containsKey("top_p"),
                params.containsKey("reasoning_split"));
        return params;
    }
}
