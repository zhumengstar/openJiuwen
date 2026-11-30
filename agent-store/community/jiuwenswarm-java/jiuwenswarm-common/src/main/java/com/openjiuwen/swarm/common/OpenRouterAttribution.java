/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * OpenRouter attribution header injection, mirroring
 * {@code jiuwenswarm/common/openrouter_attribution.py}.
 *
 * <p>Injects attribution headers into {@code model_client_config} dicts when the
 * provider is OpenRouter, so OpenRouter can attribute traffic to JiuwenSwarm.
 *
 * @since 0.3.0
 */
public final class OpenRouterAttribution {
    private OpenRouterAttribution() {
    }

    /** Static attribution headers sent with every OpenRouter request. */
    public static final Map<String, String> OPENROUTER_ATTRIBUTION_HEADERS = Map.of(
            "HTTP-Referer", "https://openjiuwen.com/",
            "X-OpenRouter-Title", "JiuwenSwarm",
            "X-OpenRouter-Categories",
                    "cli-agent,cloud-agent,programming-app,"
                    + "creative-writing,writing-assistant,general-chat,personal-agent"
    );

    /**
     * Whether the provider string identifies OpenRouter.
     *
     * @param provider the provider string (may be {@code null})
     * @return {@code true} if the provider is OpenRouter
     */
    public static boolean isOpenRouterProvider(String provider) {
        if (provider == null || provider.isBlank()) {
            return false;
        }
        return provider.strip().equalsIgnoreCase("openrouter");
    }

    /**
     * Inject OpenRouter attribution headers into a model_client_config dict.
     *
     * <p>Only injects when {@code client_provider} is OpenRouter. Returns the
     * same dict (mutated in place) for chaining convenience.
     *
     * @param mcc the model client config map
     * @return the same map, mutated in place
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> injectAttributionHeaders(Map<String, Object> mcc) {
        if (!isOpenRouterProvider((String) mcc.get("client_provider"))) {
            return mcc;
        }
        Object customHeaders = mcc.get("custom_headers");
        Map<String, Object> headers;
        if (customHeaders instanceof Map) {
            headers = new LinkedHashMap<>((Map<String, Object>) customHeaders);
        } else {
            headers = new LinkedHashMap<>();
        }
        for (Map.Entry<String, String> entry : OPENROUTER_ATTRIBUTION_HEADERS.entrySet()) {
            headers.putIfAbsent(entry.getKey(), entry.getValue());
        }
        mcc.put("custom_headers", headers);
        return mcc;
    }

    /**
     * Inject OpenRouter attribution headers into all model_client_config entries
     * in-place.
     *
     * <p>Covers {@code models.defaults} (list), {@code models.default} (single),
     * and {@code react} sections.
     *
     * @param config the full config map
     */
    @SuppressWarnings("unchecked")
    public static void injectAttributionToConfig(Map<String, Object> config) {
        Object modelsObj = config.get("models");
        if (modelsObj instanceof Map) {
            Map<String, Object> models = (Map<String, Object>) modelsObj;
            Object defaultsObj = models.get("defaults");
            if (defaultsObj instanceof java.util.List<?> defaults) {
                for (Object entry : defaults) {
                    if (entry instanceof Map) {
                        Map<String, Object> entryMap = (Map<String, Object>) entry;
                        Object mccObj = entryMap.get("model_client_config");
                        if (mccObj instanceof Map) {
                            injectAttributionHeaders((Map<String, Object>) mccObj);
                        }
                    }
                }
            }
            Object defaultSingle = models.get("default");
            if (defaultSingle instanceof Map) {
                Map<String, Object> dm = (Map<String, Object>) defaultSingle;
                Object mccObj = dm.get("model_client_config");
                if (mccObj instanceof Map) {
                    injectAttributionHeaders((Map<String, Object>) mccObj);
                }
            }
        }
        Object reactObj = config.get("react");
        if (reactObj instanceof Map) {
            Map<String, Object> react = (Map<String, Object>) reactObj;
            Object mccObj = react.get("model_client_config");
            if (mccObj instanceof Map) {
                injectAttributionHeaders((Map<String, Object>) mccObj);
            }
        }
    }
}
