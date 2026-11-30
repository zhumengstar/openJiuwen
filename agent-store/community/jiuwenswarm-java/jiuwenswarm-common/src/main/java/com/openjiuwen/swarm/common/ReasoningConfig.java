/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;
import java.util.Set;

/**
 * Reasoning configuration helpers, mirroring
 * {@code jiuwenswarm/common/reasoning_config.py}.
 *
 * <p>Resolves which reasoning provider kind (DeepSeek official vs. DashScope
 * Bailian) applies to a given API base URL, and normalizes reasoning level
 * strings.
 *
 * @since 0.3.0
 */
public final class ReasoningConfig {
    private ReasoningConfig() {
    }

    /** Provider kind for DeepSeek's official API. */
    public static final String PROVIDER_DEEPSEEK_OFFICIAL = "deepseek_official";

    /** Provider kind for DashScope Bailian compatible-mode API. */
    public static final String PROVIDER_DASHSCOPE_BAILIAN = "dashscope_bailian";

    /** Providers whose SDK supports the OpenAI reasoning parameters. */
    public static final Set<String> OPENAI_SDK_REASONING_PROVIDERS = Set.of(
            "openai", "deepseek", "dashscope");

    /** DeepSeek V4 model names that support reasoning. */
    public static final Set<String> SUPPORTED_DEEPSEEK_V4_MODELS = Set.of(
            "deepseek-v4-pro", "deepseek-v4-flash");

    /** Reasoning level → reasoning effort mapping. */
    public static final Map<String, String> LEVEL_MAPPING = Map.of(
            "off", "off",
            "low", "high",
            "medium", "high",
            "high", "high");

    /**
     * Parse an API base URL, adding a {@code https://} scheme when missing.
     *
     * @param apiBase the raw API base string
     * @return parsed URI, or {@code null} on failure
     */
    private static URI parseApiBase(String apiBase) {
        String value = (apiBase == null) ? "" : apiBase.strip();
        if (value.isEmpty()) {
            return null;
        }
        if (!value.contains("://")) {
            value = "https://" + value;
        }
        try {
            return new URI(value);
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /**
     * Resolve the reasoning provider kind from the API base URL.
     *
     * @param apiBase the API base URL
     * @return the provider kind, or {@code null} if not a recognized reasoning host
     */
    public static String resolveReasoningProviderKind(String apiBase) {
        URI parsed = parseApiBase(apiBase);
        if (parsed == null) {
            return null;
        }
        String host = parsed.getHost();
        if (host == null) {
            return null;
        }
        host = host.toLowerCase();
        String path = parsed.getPath();
        if (path == null) {
            path = "";
        }
        // Strip trailing slash
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if (host.equals("api.deepseek.com")) {
            return PROVIDER_DEEPSEEK_OFFICIAL;
        }
        if (host.equals("dashscope.aliyuncs.com") && path.startsWith("/compatible-mode")) {
            return PROVIDER_DASHSCOPE_BAILIAN;
        }
        return null;
    }

    /**
     * Normalize a reasoning level from arbitrary input.
     *
     * @param raw the raw value (string, enum, etc.)
     * @return a normalized level string ({@code off}, {@code low}, {@code medium},
     *         {@code high}), or {@code null} if input is {@code null}/empty/unknown
     */
    public static String normalizeReasoningLevel(Object raw) {
        if (raw == null) {
            return null;
        }
        String key;
        if (raw instanceof Enum<?> e) {
            key = e.name();
        } else {
            key = String.valueOf(raw);
        }
        key = key.strip().toLowerCase();
        if (key.isEmpty()) {
            return null;
        }
        switch (key) {
            case "off", "none", "false", "disable", "disabled":
                return "off";
            case "on", "true", "enable", "enabled", "low":
                return "low";
            case "medium", "med", "mid":
                return "medium";
            case "high":
                return "high";
            default:
                return null;
        }
    }

    /**
     * Normalize a provider value to a lowercase string. Enum values use their
     * wire value. {@code null} becomes an empty string. Mirrors Python
     * {@code _normalize_provider}.
     *
     * @param provider the raw provider (string, enum, etc.)
     * @return the normalized provider string, or empty string if {@code null}
     */
    public static String normalizeProvider(Object provider) {
        if (provider == null) {
            return "";
        }
        if (provider instanceof Enum<?> e) {
            return e.name().toLowerCase();
        }
        return String.valueOf(provider).strip().toLowerCase();
    }

    /**
     * Resolve the reasoning target for a given provider, API base, and model.
     *
     * @param clientProvider the client provider string
     * @param apiBase        the API base URL
     * @param modelName      the model name
     * @return a two-element array {@code [providerKind, modelName]}, or
     *         {@code null} if not a reasoning target
     */
    public static String[] resolveReasoningTarget(
            Object clientProvider, String apiBase, String modelName) {
        String provider = normalizeProvider(clientProvider);
        if (!OPENAI_SDK_REASONING_PROVIDERS.contains(provider)) {
            return null;
        }
        String providerKind = resolveReasoningProviderKind(apiBase);
        if (providerKind == null) {
            return null;
        }
        String model = (modelName == null) ? "" : modelName.strip().toLowerCase();
        if (!SUPPORTED_DEEPSEEK_V4_MODELS.contains(model)) {
            return null;
        }
        return new String[]{providerKind, model};
    }
}
