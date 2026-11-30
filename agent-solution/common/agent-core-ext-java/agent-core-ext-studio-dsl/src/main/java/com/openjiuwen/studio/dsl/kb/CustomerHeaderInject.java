/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.kb;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * KB outbound customer header rename (Python {@code customer_header_inject.inject_customer_headers_to_kb}
 * over {@code common_utils.customer_header}).
 *
 * <p>Disabled by default: nothing is renamed and no captured header is forwarded unless
 * {@value #ENV_ENABLED} is {@code true} and {@value #ENV_MAPPINGS} declares the rename pairs.
 * {@code x-auth-token} is not forwarded unless it is explicitly declared in
 * {@value #ENV_MAPPINGS} — the user token otherwise only reaches LakeSearch series connections
 * through {@link ObsKnowledgeBaseConfigProvider#mergeAuthHeaders} as an {@code Authorization}
 * fallback.
 *
 * <p>Both env vars fall back to the system properties {@code studio.dsl.customer-header.enabled}
 * / {@code studio.dsl.customer-header.mappings} (module convention, lets tests drive the contract).
 *
 * @since 2026-08-27
 */
public final class CustomerHeaderInject {
    /**
     * Enable switch env, {@code true}/{@code false} (Python {@code CUSTOMER_HEADER_ENABLED}, default false).
     */
    static final String ENV_ENABLED = "STUDIO_DSL_CUSTOMER_HEADER_ENABLED";

    /**
     * Rename map env, {@code "cust-userid=userId,cust-token=token"} (Python {@code CUSTOMER_HEADER_MAPPINGS}).
     */
    static final String ENV_MAPPINGS = "STUDIO_DSL_CUSTOMER_HEADER_MAPPINGS";

    private static final String PROP_ENABLED = "studio.dsl.customer-header.enabled";

    private static final String PROP_MAPPINGS = "studio.dsl.customer-header.mappings";

    private static volatile Config config = loadFromEnv();

    private CustomerHeaderInject() {}

    /**
     * Host may toggle rename at runtime (tests).
     *
     * @param on on
     * @since 0.1.0
     */
    public static void setEnabled(boolean on) {
        config = new Config(on, config.mappings());
    }

    /**
     * Re-read the configuration from env (tests).
     *
     * @since 2026-09-29
     */
    public static void reset() {
        config = loadFromEnv();
    }

    /**
     * Project captured customer headers onto KB HTTP headers.
     *
     * @param headers mutable outbound headers
     */
    public static void applyToKb(Map<String, String> headers) {
        Config cfg = config;
        if (!cfg.enabled() || cfg.mappings().isEmpty() || headers == null || headers.isEmpty()) {
            return;
        }
        Map<String, String> captured = KnowledgeRequestContext.headers();
        if (captured.isEmpty()) {
            return;
        }
        Map<String, String> projected = project(captured);
        if (projected.isEmpty()) {
            return;
        }
        try {
            headers.putAll(projected);
        } catch (UnsupportedOperationException e) {
            // H15: Map.of headers are immutable; adapters must use LinkedHashMap (oracle uses dict).
            throw new IllegalStateException(
                    "KB outbound headers must be a mutable Map (e.g. LinkedHashMap)", e);
        }
    }

    static Map<String, String> project(Map<String, String> captured) {
        Config cfg = config;
        if (!cfg.enabled() || cfg.mappings().isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> mapping : cfg.mappings().entrySet()) {
            String value = lookupIgnoreCase(captured, mapping.getKey());
            if (value != null && !value.isBlank()) {
                out.put(mapping.getValue(), value);
            }
        }
        return out;
    }

    private static Config loadFromEnv() {
        boolean enabled = Boolean.parseBoolean(envOrProperty(ENV_ENABLED, PROP_ENABLED).trim());
        return new Config(enabled, parseMappings(envOrProperty(ENV_MAPPINGS, PROP_MAPPINGS)));
    }

    private static String envOrProperty(String envKey, String propKey) {
        String env = System.getenv(envKey);
        if (env != null && !env.isBlank()) {
            return env;
        }
        String prop = System.getProperty(propKey);
        return prop == null ? "" : prop;
    }

    private static Map<String, String> parseMappings(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String pair : raw.split(",")) {
            String trimmed = pair.trim();
            int separator = separatorIndex(trimmed);
            if (separator <= 0) {
                continue;
            }
            String from = trimmed.substring(0, separator).trim();
            String to = trimmed.substring(separator + 1).trim();
            if (!from.isEmpty() && !to.isEmpty()) {
                out.put(from, to);
            }
        }
        return out;
    }

    private static int separatorIndex(String pair) {
        int equals = pair.indexOf('=');
        return equals >= 0 ? equals : pair.indexOf(':');
    }

    private static String lookupIgnoreCase(Map<String, String> map, String key) {
        if (map.containsKey(key)) {
            return map.get(key);
        }
        String lower = key.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().toLowerCase(Locale.ROOT).equals(lower)) {
                return e.getValue();
            }
        }
        return "";
    }

    /**
     * Customer header rename config (Python {@code CustomerHeaderConfig}).
     *
     * @param enabled whether rename is on
     * @param mappings captured header name → outbound header name
     * @since 2026-09-29
     */
    record Config(boolean enabled, Map<String, String> mappings) {
    }
}
