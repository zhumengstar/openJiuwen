/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reasoning parameter injection into model configs, mirroring
 * {@code jiuwenswarm/common/reasoning_injector.py}.
 *
 * <p>Given a model_client_config (provider info) and a model_config_obj (model
 * parameters), injects the reasoning parameters appropriate for the detected
 * provider kind (DeepSeek official or DashScope Bailian).
 *
 * @since 0.3.0
 */
public final class ReasoningInjector {
    private ReasoningInjector() {
    }

    /**
     * Convert a model config object to a dict. Accepts Map or objects with a
     * {@code modelDump} method (Pydantic-style).
     *
     * @param modelConfigObj the config object
     * @return a mutable map copy, never {@code null}
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> modelConfigToDict(Object modelConfigObj) {
        if (modelConfigObj == null) {
            return new LinkedHashMap<>();
        }
        if (modelConfigObj instanceof Map) {
            return new LinkedHashMap<>((Map<String, Object>) modelConfigObj);
        }
        // Best-effort: objects with modelDump() or model_dump()
        try {
            var method = modelConfigObj.getClass().getMethod("modelDump");
            Object dumped = method.invoke(modelConfigObj);
            if (dumped instanceof Map) {
                return new LinkedHashMap<>((Map<String, Object>) dumped);
            }
        } catch (NoSuchMethodException ignored) {
            // fall through
        } catch (Exception e) {
            // fall through
        }
        return new LinkedHashMap<>();
    }

    /**
     * Resolve the model name from an explicit name or the config's
     * {@code model}/{@code model_name} field.
     */
    private static String resolveModelName(String modelName, Object modelConfigObj) {
        if (modelName != null && !modelName.strip().isEmpty()) {
            return modelName.strip();
        }
        if (modelConfigObj instanceof Map<?, ?> mco) {
            Object configuredName = mco.get("model");
            if (configuredName == null) {
                configuredName = mco.get("model_name");
            }
            return configuredName == null ? "" : String.valueOf(configuredName).strip();
        }
        return "";
    }

    /** Copy the extra_body dict (or return empty). */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> copyExtraBody(Object value) {
        if (value instanceof Map) {
            return new LinkedHashMap<>((Map<String, Object>) value);
        }
        return new LinkedHashMap<>();
    }

    /**
     * Build a runtime copy of the model config, stripping the internal
     * {@code reasoning_level} key.
     */
    private static Map<String, Object> runtimeConfigCopy(Map<String, Object> modelConfigDict) {
        Map<String, Object> copy = new LinkedHashMap<>(modelConfigDict);
        copy.remove("reasoning_level");
        return copy;
    }

    /**
     * Inject DeepSeek official payload: {@code thinking} in extra_body and
     * {@code reasoning_effort} when level is {@code high}.
     */
    static void injectDeepseekOfficialPayload(Map<String, Object> modelConfigObj, String mappedLevel) {
        modelConfigObj.remove("reasoning_effort");
        Map<String, Object> extraBody = copyExtraBody(modelConfigObj.get("extra_body"));
        Map<String, Object> thinking = new LinkedHashMap<>();
        thinking.put("type", "off".equals(mappedLevel) ? "disabled" : "enabled");
        extraBody.put("thinking", thinking);
        modelConfigObj.put("extra_body", extraBody);
        if ("high".equals(mappedLevel)) {
            modelConfigObj.put("reasoning_effort", mappedLevel);
        }
    }

    /**
     * Inject DashScope Bailian payload: {@code enable_thinking} in extra_body
     * and {@code reasoning_effort} when level is {@code high}.
     */
    static void injectDashscopeBailianPayload(Map<String, Object> modelConfigObj, String mappedLevel) {
        modelConfigObj.remove("reasoning_effort");
        Map<String, Object> extraBody = copyExtraBody(modelConfigObj.get("extra_body"));
        extraBody.put("enable_thinking", !"off".equals(mappedLevel));
        modelConfigObj.put("extra_body", extraBody);
        if ("high".equals(mappedLevel)) {
            modelConfigObj.put("reasoning_effort", mappedLevel);
        }
    }

    /**
     * Inject reasoning params into the model config dict.
     *
     * @param modelClientConfig the provider config (client_provider, api_base, model_name)
     * @param modelConfigObj    the model config (may be Map or Pydantic-like)
     * @return a runtime copy of the model config with reasoning params injected
     */
    public static Map<String, Object> injectReasoningParams(
            Map<String, Object> modelClientConfig, Object modelConfigObj) {
        Map<String, Object> modelConfigDict = modelConfigToDict(modelConfigObj);
        String level = ReasoningConfig.normalizeReasoningLevel(modelConfigDict.get("reasoning_level"));
        Map<String, Object> runtimeModelConfig = runtimeConfigCopy(modelConfigDict);
        if (level == null) {
            return runtimeModelConfig;
        }

        String apiBase = stringOrAlt(modelClientConfig.get("api_base"), modelClientConfig.get("base_url"));
        String[] target = ReasoningConfig.resolveReasoningTarget(
                modelClientConfig.get("client_provider"),
                apiBase,
                stringOrNull(modelClientConfig.get("model_name")));
        if (target == null) {
            return runtimeModelConfig;
        }
        String providerKind = target[0];
        String mappedLevel = ReasoningConfig.LEVEL_MAPPING.getOrDefault(level, level);

        if (ReasoningConfig.PROVIDER_DEEPSEEK_OFFICIAL.equals(providerKind)) {
            injectDeepseekOfficialPayload(runtimeModelConfig, mappedLevel);
        } else if (ReasoningConfig.PROVIDER_DASHSCOPE_BAILIAN.equals(providerKind)) {
            injectDashscopeBailianPayload(runtimeModelConfig, mappedLevel);
        }
        return runtimeModelConfig;
    }

    /**
     * Build the final model request kwargs, stripping internal keys and
     * resolving the model name.
     */
    public static Map<String, Object> buildModelRequestKwargs(String modelName, Object modelConfigObj) {
        Map<String, Object> requestKwargs = modelConfigToDict(modelConfigObj);
        requestKwargs.remove("model");
        requestKwargs.remove("model_name");
        requestKwargs.remove("reasoning_level");

        boolean isAgentos = "agentos".equals(requestKwargs.get("_source"));
        requestKwargs.remove("_source");
        if (isAgentos) {
            requestKwargs.remove("max_tokens");
        }
        String effectiveName = resolveModelName(modelName, modelConfigObj);
        requestKwargs.put("model", effectiveName);
        return requestKwargs;
    }

    /**
     * Full reasoning model request builder: resolves the model name, injects
     * reasoning params, then builds the request kwargs.
     */
    public static Map<String, Object> buildReasoningModelRequestKwargs(
            Map<String, Object> modelClientConfig, Object modelConfigObj, String modelName) {
        String effectiveModelName = resolveModelName(modelName, modelConfigObj);
        Map<String, Object> reasoningClientConfig = new LinkedHashMap<>(
                modelClientConfig == null ? Map.of() : modelClientConfig);
        if (!effectiveModelName.isEmpty()) {
            reasoningClientConfig.put("model_name", effectiveModelName);
        }
        Map<String, Object> runtimeModelConfig = injectReasoningParams(reasoningClientConfig, modelConfigObj);
        return buildModelRequestKwargs(effectiveModelName, runtimeModelConfig);
    }

    private static String stringOrNull(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String stringOrAlt(Object primary, Object fallback) {
        if (primary != null) {
            String s = String.valueOf(primary);
            if (!s.isBlank()) {
                return s;
            }
        }
        return fallback == null ? null : String.valueOf(fallback);
    }
}
