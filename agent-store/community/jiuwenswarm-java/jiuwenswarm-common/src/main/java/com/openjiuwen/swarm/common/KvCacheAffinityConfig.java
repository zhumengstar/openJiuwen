/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure configuration rules for Ascend KV cache affinity.
 *
 * <p>Mirrors {@code jiuwenswarm/common/kv_cache_affinity_config.py}.  Holds the
 * canonical provider constant, boolean parser, default-model-provider lookup,
 * and the affinity-invariant validator used by {@link Config#normalizeConfig}
 * to fail-closed an inconsistent persisted config.
 *
 * @since 0.2.5
 */
public final class KvCacheAffinityConfig {

    /** Canonical Ascend affinity provider identifier. */
    public static final String ASCEND_AFFINITY_PROVIDER = "AscendAffinity";

    /** Keys this module owns under {@code react.kv_cache_affinity_config}. */
    public static final Set<String> KVC_CONFIG_KEYS = new HashSet<>(Arrays.asList(
            "kv_cache_affinity_enabled",
            "kv_cache_release_enabled",
            "model_provider"
    ));

    private KvCacheAffinityConfig() {
    }

    /** Parse a YAML/runtime value into a boolean (mirrors {@code parse_bool}). */
    public static boolean parseBool(Object value) {
        if (value == null) {
            return false;
        }
        String text = String.valueOf(value).trim().toLowerCase();
        return "true".equals(text) || "1".equals(text) || "yes".equals(text);
    }

    /**
     * Select the default model entry: the first with {@code is_default: true},
     * else the first dict entry (mirrors {@code select_default_model_entry}).
     *
     * @param models list of model entry maps
     * @return the default entry or {@code null}
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> selectDefaultModelEntry(List<?> models) {
        if (models == null) {
            return null;
        }
        for (Object entryObj : models) {
            if (entryObj instanceof Map<?, ?> entry && Boolean.TRUE.equals(entry.get("is_default"))) {
                return (Map<String, Object>) entry;
            }
        }
        for (Object entryObj : models) {
            if (entryObj instanceof Map<?, ?>) {
                return (Map<String, Object>) entryObj;
            }
        }
        return null;
    }

    /**
     * Resolve the default provider from a list of model entries
     * (mirrors {@code default_model_provider_from_entries}).
     *
     * @param models list of model entry maps
     * @return provider string, or empty string when unknown
     */
    public static String defaultModelProviderFromEntries(List<?> models) {
        Map<String, Object> entry = selectDefaultModelEntry(models);
        if (entry == null) {
            return "";
        }
        Object mccObj = entry.get("model_client_config");
        Map<String, Object> mcc = mccObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        Object provider = mcc.get("client_provider");
        return provider == null ? "" : String.valueOf(provider).trim();
    }

    /**
     * Mutate the default entry's {@code client_provider}; returns {@code true}
     * when the value actually changed (mirrors
     * {@code set_default_model_provider_in_entries}).
     *
     * @param models   list of model entry maps (mutated in place)
     * @param provider target provider
     * @return {@code true} if a model entry was changed
     */
    @SuppressWarnings("unchecked")
    public static boolean setDefaultModelProviderInEntries(List<Object> models, String provider) {
        Map<String, Object> entry = selectDefaultModelEntry(models);
        if (entry == null) {
            return false;
        }
        Object mccObj = entry.get("model_client_config");
        Map<String, Object> mcc;
        if (mccObj instanceof Map<?, ?>) {
            mcc = (Map<String, Object>) (Map<String, ?>) mccObj;
        } else {
            mcc = new LinkedHashMap<>();
            entry.put("model_client_config", mcc);
        }
        Object current = mcc.get("client_provider");
        if (provider.equals(current == null ? "" : String.valueOf(current))) {
            return false;
        }
        mcc.put("client_provider", provider);
        return true;
    }

    /**
     * Return the effective default provider without constructing a Model
     * (mirrors {@code get_default_model_provider}).
     *
     * <p>Lookup order: {@code models.defaults[*].model_client_config.client_provider}
     * → {@code models.default.model_client_config.client_provider}
     * → {@code react.model_client_config.client_provider}
     * → {@code MODEL_PROVIDER} env var.
     *
     * @param config resolved config map, or {@code null}
     * @return provider string (empty when unknown)
     */
    public static String getDefaultModelProvider(Map<String, Object> config) {
        if (config == null) {
            config = new LinkedHashMap<>();
        }
        Object modelsObj = config.get("models");
        Map<String, Object> models = modelsObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();

        Object entriesObj = models.get("defaults");
        if (entriesObj instanceof List<?> entries && !entries.isEmpty()) {
            return defaultModelProviderFromEntries(entries);
        }

        Object defaultEntryObj = models.get("default");
        if (defaultEntryObj instanceof Map<?, ?> defaultEntry) {
            Object mccObj = defaultEntry.get("model_client_config");
            if (mccObj instanceof Map<?, ?> mcc) {
                Object provider = mcc.get("client_provider");
                return provider == null ? "" : String.valueOf(provider).trim();
            }
        }

        Object reactObj = config.get("react");
        Map<String, Object> react = reactObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        Object mccObj = react.get("model_client_config");
        if (mccObj instanceof Map<?, ?> mcc) {
            Object provider = mcc.get("client_provider");
            String providerStr = provider == null ? "" : String.valueOf(provider).trim();
            if (!providerStr.isEmpty()) {
                return providerStr;
            }
        }

        String env = System.getenv("MODEL_PROVIDER");
        return env == null ? "" : env.trim();
    }

    /**
     * Read the {@code react.kv_cache_affinity_config.enable_kv_cache_affinity}
     * switch (mirrors {@code is_affinity_enabled}).
     */
    public static boolean isAffinityEnabled(Map<String, Object> config) {
        if (config == null) {
            config = new LinkedHashMap<>();
        }
        Map<String, Object> kvConfig = applicationKvCacheAffinityConfig(config);
        Object enabled = kvConfig.get("enable_kv_cache_affinity");
        return enabled != null && Boolean.TRUE.equals(enabled);
    }

    /**
     * Read the application-level {@code kv_cache_affinity_config} section with
     * the legacy {@code react.kv_cache_affinity_config} fallback (mirrors
     * {@code get_kv_cache_affinity_application_config}).
     *
     * <p>Python reads the canonical top-level key first and falls back to the
     * legacy {@code react.*} location. The Java config keeps both paths too.</p>
     *
     * @param config resolved config map, or {@code null}
     * @return the affinity section, never {@code null}
     * @since 0.2.5
     */
    public static Map<String, Object> applicationKvCacheAffinityConfig(Map<String, Object> config) {
        if (config == null) {
            config = new LinkedHashMap<>();
        }
        Object canonical = config.get("kv_cache_affinity_config");
        if (canonical instanceof Map<?, ?> canonicalMap
                && canonicalMap.containsKey("enable_kv_cache_affinity")) {
            return castStringMap(canonicalMap);
        }
        Map<String, Object> react = section(config, "react");
        Object legacy = react.get("kv_cache_affinity_config");
        return legacy instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
    }

    /**
     * Read {@code extensions.kv_cache.mode} from one model_client_config shape
     * (dict or object), normalized lowercase (mirrors {@code _kv_cache_mode}).
     *
     * @param configLike model client config map, may be {@code null}
     * @return mode string, empty when absent
     * @since 0.2.5
     */
    public static String kvCacheMode(Map<String, Object> configLike) {
        if (configLike == null) {
            return "";
        }
        try {
            Object extensions = configLike.get("extensions");
            if (extensions instanceof Map<?, ?> extensionsMap) {
                Object kvCache = extensionsMap.get("kv_cache");
                if (kvCache instanceof Map<?, ?> kvCacheMap) {
                    Object mode = kvCacheMap.get("mode");
                    return mode == null ? "" : String.valueOf(mode).trim().toLowerCase();
                }
            }
            return "";
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    /**
     * Whether one endpoint declares affinity capability (mirrors
     * {@code has_kv_cache_affinity_capability}).
     *
     * <p>{@code extensions.kv_cache.mode == "affinity"} is the canonical
     * declaration; the legacy provider name {@code AscendAffinity} remains a
     * compatible alias.</p>
     *
     * @param modelClientConfig model client config map, may be {@code null}
     * @return true when affinity is declared
     * @since 0.2.5
     */
    public static boolean hasKvCacheAffinityCapability(Map<String, Object> modelClientConfig) {
        return "affinity".equals(kvCacheMode(modelClientConfig))
                || ASCEND_AFFINITY_PROVIDER.equals(normalizeProvider(
                modelClientConfig == null ? null : modelClientConfig.get("client_provider")));
    }

    /**
     * Normalize one provider enum/string into a stable name (mirrors
     * {@code normalize_provider}).
     *
     * @param provider provider value, may be {@code null}
     * @return normalized provider string, empty when absent
     * @since 0.2.5
     */
    public static String normalizeProvider(Object provider) {
        if (provider == null) {
            return "";
        }
        if (provider instanceof Enum<?> enumValue) {
            return enumValue.name().trim();
        }
        return String.valueOf(provider).trim();
    }

    /**
     * Whether one normalized provider name selects Ascend affinity (the
     * canonical {@link #ASCEND_AFFINITY_PROVIDER} or its case-insensitive
     * {@code ascend_affinity} alias).
     *
     * @param provider normalized provider name, may be {@code null}
     * @return true when the provider selects Ascend affinity
     * @since 0.2.5
     */
    public static boolean isAscendAffinityProvider(String provider) {
        return ASCEND_AFFINITY_PROVIDER.equals(provider) || "ascend_affinity".equalsIgnoreCase(provider);
    }

    private static Map<String, Object> section(Map<String, Object> config, String key) {
        Object value = config.get(key);
        return value instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
    }

    /**
     * Validate the persisted KVC invariant.
     *
     * <p>When affinity is enabled, release must be {@code false}. Model
     * capability is intentionally not checked here: the WebUI switch is the
     * master switch, and affinity actions are gated per model at request time
     * (provider/extension capability), so the toggle can be flipped freely
     * without affecting endpoints that do not support the protocol.</p>
     *
     * @return {@code [ok, failures]}
     */
    public static AffinityValidationResult validateAffinityInvariant(Map<String, Object> config) {
        if (config == null) {
            config = new LinkedHashMap<>();
        }
        Map<String, Object> kvConfig = applicationKvCacheAffinityConfig(config);
        Object enabledObj = kvConfig.get("enable_kv_cache_affinity");
        if (!Boolean.TRUE.equals(enabledObj)) {
            return new AffinityValidationResult(true, new ArrayList<>());
        }

        List<String> failures = new ArrayList<>();
        Object releaseObj = kvConfig.get("enable_kv_cache_release");
        if (Boolean.TRUE.equals(releaseObj)) {
            failures.add("enable_kv_cache_release must be false");
        }
        return new AffinityValidationResult(failures.isEmpty(), failures);
    }

    /**
     * Enforce switch/provider consistency on one mutable request payload
     * (mirrors {@code normalize_affinity_request}).
     *
     * @param params mutable request map (modified in place)
     */
    public static void normalizeAffinityRequest(Map<String, Object> params) {
        boolean releaseEnabled = parseBool(params.get("kv_cache_release_enabled"));
        boolean affinityEnabled = parseBool(params.get("kv_cache_affinity_enabled"));
        if (releaseEnabled && affinityEnabled) {
            throw new IllegalArgumentException(
                    "kv_cache_release_enabled and kv_cache_affinity_enabled cannot both be true");
        }

        Object requestedProviderObj = params.get("model_provider");
        String requestedProvider = requestedProviderObj == null
                ? "" : String.valueOf(requestedProviderObj).trim();
        if (affinityEnabled) {
            if (!requestedProvider.isEmpty() && !requestedProvider.equals(ASCEND_AFFINITY_PROVIDER)) {
                params.put("kv_cache_affinity_enabled", "false");
            } else {
                params.put("model_provider", ASCEND_AFFINITY_PROVIDER);
            }
        } else if (!requestedProvider.isEmpty() && !requestedProvider.equals(ASCEND_AFFINITY_PROVIDER)) {
            params.putIfAbsent("kv_cache_affinity_enabled", "false");
        }
    }

    /** Validation result record. */
    public record AffinityValidationResult(boolean ok, List<String> failures) {
    }

    // ---------- helpers ----------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castStringMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }
}
