/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session.kvcache;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.KvCacheAffinityConfig;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JiuwenSwarm configuration bridge for the shared KVC runtime.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/session/kv_cache/kv_cache_model_provider.py}.
 * The cold-session fallback is deliberately strict: a default model is built
 * only when it declares affinity capability AND it is the single affinity
 * model in the defaults list. Ambiguity waits for the live binding instead of
 * prefetching an ownerless cache to a possibly wrong endpoint.</p>
 *
 * @since 0.2.5
 */
public final class KvCacheModelProvider {
    private KvCacheModelProvider() {
    }

    /**
     * Whether the application-level affinity switch is on.
     *
     * @return true when enabled
     */
    public static boolean isKvCacheAffinityEnabled() {
        return isKvCacheAffinityEnabled(null);
    }

    /**
     * Whether the application-level affinity switch is on for one config.
     *
     * @param config raw config map, {@code null} loads current config
     * @return true when enabled
     */
    public static boolean isKvCacheAffinityEnabled(Map<String, Object> config) {
        Map<String, Object> effective = config == null ? Config.getConfig() : config;
        return KvCacheAffinityConfig.isAffinityEnabled(effective);
    }

    /**
     * Build the cold-session fallback model under strict uniqueness rules.
     *
     * <p>Mirrors Python's {@code create_default_kv_cache_model}.</p>
     *
     * @return a model supporting affinity, or {@code null} when ambiguous
     */
    public static Model createDefaultKvCacheModel() {
        Map<String, Object> config = Config.getConfig();
        List<Map<String, Object>> defaults = Config.getDefaultModels(config);
        Map<String, Object> entry = KvCacheAffinityConfig.selectDefaultModelEntry(defaults);
        Map<String, Object> client;
        Map<String, Object> request;
        if (entry != null) {
            client = asMutableMap(entry.get("model_client_config"));
            request = asMutableMap(entry.get("model_config_obj"));
            // No persisted binding identifies a cold Session's original model.
            // A default flag alone is not evidence that this Session used it.
            int affinityModelCount = 0;
            for (Map<String, Object> candidate : defaults) {
                if (candidate != null
                        && KvCacheAffinityConfig.hasKvCacheAffinityCapability(
                        asMutableMap(candidate.get("model_client_config")))) {
                    affinityModelCount++;
                }
            }
            if (!KvCacheAffinityConfig.hasKvCacheAffinityCapability(client) || affinityModelCount != 1) {
                return null;
            }
        } else {
            Map<String, Object> models = asMutableMap(config.get("models"));
            Map<String, Object> defaultModel = asMutableMap(models.get("default"));
            Map<String, Object> react = asMutableMap(config.get("react"));
            client = defaultModel.containsKey("model_client_config")
                    ? asMutableMap(defaultModel.get("model_client_config"))
                    : asMutableMap(react.get("model_client_config"));
            request = defaultModel.containsKey("model_config_obj")
                    ? asMutableMap(defaultModel.get("model_config_obj"))
                    : asMutableMap(react.get("model_config_obj"));
        }
        if (client.isEmpty()) {
            return null;
        }
        return buildModel(client, request);
    }

    private static Model buildModel(Map<String, Object> client, Map<String, Object> request) {
        Map<String, Object> clientCopy = new LinkedHashMap<>(client);
        Object modelNameValue = clientCopy.remove("model_name");
        String modelName = modelNameValue == null ? "" : String.valueOf(modelNameValue).strip();
        clientCopy.putIfAbsent("client_provider", "OpenAI");
        ModelClientConfig modelClientConfig = new ModelClientConfig();
        modelClientConfig.setClientProvider(text(clientCopy.get("client_provider")));
        modelClientConfig.setApiKey(text(clientCopy.get("api_key")));
        modelClientConfig.setApiBase(text(clientCopy.get("api_base")));
        applyAffinityCapability(modelClientConfig, clientCopy);
        ModelRequestConfig modelRequestConfig = new ModelRequestConfig();
        modelRequestConfig.setModelName(modelName);
        return new Model(modelClientConfig, modelRequestConfig);
    }

    /**
     * Declare the affinity capability on the wire client (mirrors the Python
     * AscendAffinity endpoint profile): a persisted {@code extensions} block
     * passes through, and the legacy {@code AscendAffinity} provider alias
     * synthesizes the canonical declaration. Agent-core's model client gates
     * {@code agent_hint} encoding and the KVC management actions on it.
     *
     * @param modelClientConfig wire client config (modified in place)
     * @param client persisted model_client_config map
     */
    private static void applyAffinityCapability(ModelClientConfig modelClientConfig, Map<String, Object> client) {
        Object extensions = client.get("extensions");
        if (extensions instanceof Map<?, ?> extensionsMap) {
            modelClientConfig.getExtraFields().put("extensions", extensionsMap);
            return;
        }
        if (KvCacheAffinityConfig.isAscendAffinityProvider(
                KvCacheAffinityConfig.normalizeProvider(client.get("client_provider")))) {
            modelClientConfig.getExtraFields().put("extensions",
                    Map.of("kv_cache", Map.of("mode", "affinity")));
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static Map<String, Object> asMutableMap(Object value) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }
}
