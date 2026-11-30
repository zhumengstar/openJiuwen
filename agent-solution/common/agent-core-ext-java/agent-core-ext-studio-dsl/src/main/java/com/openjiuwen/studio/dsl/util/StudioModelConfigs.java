/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Shared ModelClient / ModelRequest builders aligned with Python IR model provider + Extractor.
 *
 * @since 2026-08-28
 */
public final class StudioModelConfigs {
    /** IR provider default temperature ({@code IR_LLM_TEMPERATURE}). */
    public static final double PROVIDER_DEFAULT_TEMPERATURE = 0.5;

    /** IR provider default top_p ({@code IR_LLM_TOP_P}). */
    public static final double PROVIDER_DEFAULT_TOP_P = 0.5;

    /** Extractor local Model default temperature ({@code flow_extractor._create_model}). */
    public static final double EXTRACTOR_DEFAULT_TEMPERATURE = 0.1;

    /** Extractor local Model default top_p ({@code flow_extractor._create_model}). */
    public static final double EXTRACTOR_DEFAULT_TOP_P = 0.15;

    private StudioModelConfigs() {}

    /**
     * Resolve client from extension and/or model_map (Python Extractor / provider semantics).
     *
     * @param modelName model name key
     * @param modelType client provider when using extension
     * @param extension extension map (api_key / api_base / verify_ssl)
     * @param modelMap optional model_map
     * @param onConfigError maps error message → exception to throw
     * @return client config
     */
    public static ModelClientConfig resolveClient(
            String modelName,
            String modelType,
            Map<String, Object> extension,
            Map<String, Object> modelMap,
            Function<String, RuntimeException> onConfigError) {
        // Python MODEL_CONFIG_STRATEGY=env (EnvVarModelConfigProvider): every IR LLM node uses
        // the runtime gateway credentials, ignoring the asset-level extension/model_map.
        if (ModelEnvOverrides.isEnvStrategy()) {
            String envKey = ModelEnvOverrides.apiKey();
            String envBase = ModelEnvOverrides.apiBase();
            if (!envKey.isBlank() && !envBase.isBlank()) {
                return ModelClientConfig.builder()
                        .clientProvider(ModelEnvOverrides.provider())
                        .apiKey(envKey)
                        .apiBase(envBase)
                        .build();
            }
        }
        Map<String, Object> ext = extension == null ? Map.of() : extension;
        String apiKey = str(ext.get("api_key"));
        String apiBase = str(ext.get("api_base"));
        boolean verifySsl = !Boolean.FALSE.equals(ext.get("verify_ssl"));
        if (!apiKey.isBlank() && !apiBase.isBlank()) {
            // Python ModelClientConfig does not set client_id → UUID default
            ModelClientConfig.Builder b =
                    ModelClientConfig.builder()
                            .clientProvider(modelType)
                            .apiKey(apiKey)
                            .apiBase(apiBase)
                            .verifySsl(verifySsl);
            applyCustomHeaders(b, ext);
            return b.build();
        }
        if (modelMap != null && !modelMap.isEmpty()) {
            return resolveFromModelMap(modelName, modelType, modelMap, onConfigError);
        }
        throw onConfigError.apply(
                "Either extension config (api_key, api_base) or model_map is required");
    }

    /**
     * Resolve client from a model_map entry, falling back to node {@code modelType} for provider.
     *
     * @param modelName model name key
     * @param modelType node model type used when mapping omits provider
     * @param modelMap model map
     * @param onConfigError maps error message to exception
     * @return client config
     */
    private static ModelClientConfig resolveFromModelMap(
            String modelName,
            String modelType,
            Map<String, Object> modelMap,
            Function<String, RuntimeException> onConfigError) {
        Object entry = modelMap.get(modelName);
        if (entry instanceof Map<?, ?> m && !m.isEmpty()) {
            Map<String, Object> dict = new LinkedHashMap<>();
            m.forEach((k, v) -> dict.put(String.valueOf(k), v));
            String mappedKey =
                    firstNonBlank(str(dict.get("api_key")), str(dict.get("apiKey")));
            String mappedBase =
                    firstNonBlank(
                            str(dict.get("api_base")),
                            str(dict.get("apiBase")),
                            str(dict.get("endpoint")));
            String provider =
                    firstNonBlank(
                            str(dict.getOrDefault("client_provider", dict.get("clientProvider"))),
                            str(modelType));
            ModelClientConfig.Builder b =
                    ModelClientConfig.builder()
                            .clientProvider(provider)
                            .apiKey(mappedKey)
                            .apiBase(mappedBase);
            if (dict.containsKey("verify_ssl")) {
                b.verifySsl(!Boolean.FALSE.equals(dict.get("verify_ssl")));
            }
            String clientId = str(dict.getOrDefault("client_id", dict.get("clientId")));
            if (!clientId.isBlank()) {
                b.clientId(clientId);
            }
            applyCustomHeaders(b, dict);
            if (mappedKey.isBlank() || mappedBase.isBlank()) {
                throw onConfigError.apply(
                        "model_name '"
                                + modelName
                                + "' mapping incomplete (need endpoint/api_base and apiKey/api_key)");
            }
            return b.build();
        }
        throw onConfigError.apply(
                "model_name '"
                        + modelName
                        + "' not found in model_map and no extension config provided");
    }

    /**
     * Build request config from hyper-parameters (no model_map remap).
     *
     * @param modelName model name
     * @param hyper hyperParameters
     * @param defaultTemp default temperature when unset
     * @param defaultTopP default top_p when unset
     * @return request config
     */
    public static ModelRequestConfig buildRequest(
            final String modelName,
            final Map<String, Object> hyper,
            final double defaultTemp,
            final double defaultTopP) {
        return buildRequest(
                modelName, hyper, defaultTemp, defaultTopP, null);
    }

    /**
     * Build request config; when {@code modelMap} has a row for
     * {@code modelName} with Studio {@code model_name}, use that as the
     * outbound HTTP {@code model} (Python {@code conn.model_name} parity).
     * Lookup key stays the asset id.
     *
     * @param modelName IR / asset model id used as model_map key
     * @param hyper hyperParameters
     * @param defaultTemp default temperature when unset
     * @param defaultTopP default top_p when unset
     * @param modelMap optional session model_map (may be null)
     * @return request config
     */
    public static ModelRequestConfig buildRequest(
            final String modelName,
            final Map<String, Object> hyper,
            final double defaultTemp,
            final double defaultTopP,
            final Map<String, Object> modelMap) {
        final Map<String, Object> h = hyper == null ? Map.of() : hyper;
        final String requestModel =
                resolveRequestModelName(modelName, modelMap);
        final ModelRequestConfig.ModelRequestConfigBuilder b =
                ModelRequestConfig.builder()
                        .modelName(requestModel)
                        .temperature(
                                numberOr(h.get("temperature"), defaultTemp))
                        .topP(
                                numberOr(
                                        first(h, "top_p", "topP"),
                                        defaultTopP));
        final Object maxTokens = first(h, "max_tokens", "maxTokens");
        if (maxTokens instanceof Number n) {
            b.maxTokens(n.intValue());
        }
        final ModelRequestConfig cfg = b.build();
        // L1#11: frequency_penalty via extra allow-list.
        final Object frequencyPenalty =
                first(h, "frequency_penalty", "frequencyPenalty");
        if (frequencyPenalty != null) {
            cfg.setExtraField("frequency_penalty", frequencyPenalty);
        }
        final Object thinking = h.get("thinking");
        if (thinking != null) {
            cfg.setExtraField("thinking", thinking);
        }
        return cfg;
    }

    /**
     * Prefer gateway {@code model_name} from the map row; else lookup key.
     * Aligns with Python {@code conn.model_name}.
     *
     * @param lookupKey IR {@code modelName} / model_map key (asset id)
     * @param modelMap session model_map (may be null)
     * @return value for outbound request body {@code model}
     */
    public static String resolveRequestModelName(
            final String lookupKey, final Map<String, Object> modelMap) {
        // Python EnvVarModelConfigProvider: the outbound model is IR_LLM_MODEL_NAME, never the
        // deployment asset id embedded in the IR (gateways reject unknown asset UUIDs).
        if (ModelEnvOverrides.isEnvStrategy()) {
            final String envModel = ModelEnvOverrides.modelName();
            if (!envModel.isBlank()) {
                return envModel;
            }
        }
        final String key = lookupKey == null ? "" : lookupKey;
        if (modelMap == null || key.isBlank()) {
            return key;
        }
        final Object entry = modelMap.get(key);
        if (!(entry instanceof Map<?, ?> raw)) {
            return key;
        }
        final Map<String, Object> row = new LinkedHashMap<>();
        raw.forEach((k, v) -> row.put(String.valueOf(k), v));
        final String upstream =
                firstNonBlank(
                        str(row.get("model_name")),
                        str(row.get("request_model")),
                        str(row.get("requestModel")),
                        str(row.get("upstream_model_name")));
        return upstream.isBlank() ? key : upstream;
    }

    static double numberOr(Object raw, double def) {
        if (raw instanceof Number n) {
            return n.doubleValue();
        }
        if (raw instanceof Boolean bool) {
            // Python bool ⊂ int — True/False accepted as 1.0/0.0
            return bool ? 1.0 : 0.0;
        }
        if (raw != null) {
            try {
                return Double.parseDouble(String.valueOf(raw).trim());
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        return def;
    }

    /**
     * Apply {@code custom_headers} ({@code {header: value}}) from {@code extension} / {@code model_map}
     * entry onto the client config, so the LLM client attaches them on outbound requests.
     *
     * <p>Same semantics as Python {@code ModelClientConfig(custom_headers={header: value})}
     * (Studio {@code CUSTOM_APIKEY}: {@code auth_info} map goes out as request headers).
     * Blank names/values are skipped.
     *
     * @param b client builder
     * @param src extension or model_map entry
     */
    private static void applyCustomHeaders(ModelClientConfig.Builder b, Map<String, Object> src) {
        Object raw = src.get("custom_headers");
        if (!(raw instanceof Map<?, ?> headers)) {
            return;
        }
        java.util.Map<String, Object> collected = new java.util.LinkedHashMap<>();
        headers.forEach((k, v) -> {
            String name = String.valueOf(k);
            String value = v == null ? "" : String.valueOf(v);
            if (!name.isBlank() && !value.isBlank()) {
                collected.put(name, value);
            }
        });
        b.customHeaders(collected);
    }

    private static Object first(Map<String, Object> m, String a, String b) {
        Object v = m.get(a);
        return v != null ? v : m.get(b);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return "";
    }
}
