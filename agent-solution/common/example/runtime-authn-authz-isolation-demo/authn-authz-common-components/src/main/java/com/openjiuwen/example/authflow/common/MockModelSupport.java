/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.common;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.modelclients.BaseModelClient;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Wires the scripted model into agent-core's static model factory.
 *
 * <p>{@code Model.registerFactory} is JVM-global, and the self-verify runner hosts both
 * runtimes in one JVM, so each runtime registers under its own provider name
 * (e.g. {@code authflow-mock-a}) and points its backend config at it. Registration is
 * idempotent per provider name.</p>
 *
 * @since 2026-10-21
 */
public final class MockModelSupport {
    private static final Map<String, Boolean> REGISTERED = new ConcurrentHashMap<>();

    private MockModelSupport() {
    }

    /**
     * Registers the scripted client factory for one provider name, at most once.
     *
     * @param providerName unique provider name, e.g. {@code authflow-mock-a}
     * @param behavior script the created clients follow
     */
    public static void registerFactoryOnce(String providerName, MockAuthflowModelClient.Behavior behavior) {
        REGISTERED.computeIfAbsent(providerName, name -> {
            Model.registerFactory(new Model.ModelClientFactory() {
                @Override
                public String providerName() {
                    return name;
                }

                @Override
                public BaseModelClient create(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
                    return new MockAuthflowModelClient(modelConfig, clientConfig, behavior);
                }
            });
            return Boolean.TRUE;
        });
    }

    /**
     * Builds the backend config map pointing at the registered mock provider.
     *
     * @param providerName provider registered through {@link #registerFactoryOnce}
     * @return backend config map for {@code DeepAgentConfig.builder().backend(...)}
     */
    public static Map<String, Object> backendConfig(String providerName) {
        Map<String, Object> backend = new LinkedHashMap<>();
        backend.put("provider", providerName);
        backend.put("api_key", "demo-key");
        backend.put("api_base", "mirror://authflow");
        backend.put("verify_ssl", true);
        backend.put("timeout", 60);
        return backend;
    }

    /**
     * Builds the model config map naming the scripted model.
     *
     * @param modelName display model name
     * @return model config map for {@code DeepAgentConfig.builder().model(...)}
     */
    public static Map<String, Object> modelConfig(String modelName) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("model", modelName);
        model.put("temperature", 0.0);
        model.put("top_p", 0.8);
        return model;
    }
}
