/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

/**
 * Python {@code MODEL_CONFIG_STRATEGY=env} parity: the runtime-level model configuration
 * ({@code agent_runtime/ir_config/model_config.py:EnvVarModelConfigProvider}).
 *
 * <p>Under {@code env} strategy every IR LLM node ignores its deployment asset id for the
 * outbound request: the HTTP body {@code model} is {@code IR_LLM_MODEL_NAME} and the client
 * credentials come from {@code MODEL_ROUTER_API}/{@code IR_LLM_API_BASE} +
 * {@code IR_LLM_API_KEY}. Without this, Java sends the asset UUID as the model name (the
 * {@code model_map} row carries no {@code model_name}) and the gateway rejects it — the
 * intent-identification workflow then fails on its first LLM call.
 *
 * <p>Environment first, then the same-named system property (module convention, lets tests
 * drive the contract without mutating the process environment).</p>
 *
 * @since 0.1.3
 */
public final class ModelEnvOverrides {
    /** Python settings switch selecting the model configuration provider. */
    public static final String ENV_STRATEGY = "MODEL_CONFIG_STRATEGY";

    /** outbound model name under {@code env} strategy. */
    public static final String ENV_MODEL_NAME = "IR_LLM_MODEL_NAME";

    /** outbound API key under {@code env} strategy. */
    public static final String ENV_API_KEY = "IR_LLM_API_KEY";

    /** outbound OpenAI-compatible endpoint (studio-2.0 naming). */
    public static final String ENV_ROUTER_API = "MODEL_ROUTER_API";

    /** outbound OpenAI-compatible endpoint (studio-1.x naming). */
    public static final String ENV_API_BASE = "IR_LLM_API_BASE";

    /** client provider override; Python's env provider hardcodes {@code openai}. */
    public static final String ENV_PROVIDER = "IR_LLM_PROVIDER";

    /** system-property alternatives (env wins). */
    public static final String PROP_STRATEGY = "studio.dsl.model-config-strategy";

    /** system-property alternative for the model name. */
    public static final String PROP_MODEL_NAME = "studio.dsl.ir-llm-model-name";

    /** system-property alternative for the API key. */
    public static final String PROP_API_KEY = "studio.dsl.ir-llm-api-key";

    /** system-property alternative for the endpoint. */
    public static final String PROP_API_BASE = "studio.dsl.ir-llm-api-base";

    /** system-property alternative for the provider. */
    public static final String PROP_PROVIDER = "studio.dsl.ir-llm-provider";

    /** default provider when the env strategy is active (Python env provider). */
    private static final String DEFAULT_PROVIDER = "OpenAI";

    private ModelEnvOverrides() {
    }

    /**
     * Whether the runtime selects the environment model configuration provider.
     *
     * @return true when {@code MODEL_CONFIG_STRATEGY=env}
     */
    public static boolean isEnvStrategy() {
        return "env".equalsIgnoreCase(read(ENV_STRATEGY, PROP_STRATEGY).strip());
    }

    /**
     * Outbound model name under {@code env} strategy.
     *
     * @return configured model name (empty when unset)
     */
    public static String modelName() {
        return read(ENV_MODEL_NAME, PROP_MODEL_NAME).strip();
    }

    /**
     * Outbound API key under {@code env} strategy.
     *
     * @return configured API key (empty when unset)
     */
    public static String apiKey() {
        return read(ENV_API_KEY, PROP_API_KEY).strip();
    }

    /**
     * Outbound OpenAI-compatible endpoint under {@code env} strategy.
     *
     * @return configured endpoint (empty when unset)
     */
    public static String apiBase() {
        String router = read(ENV_ROUTER_API, PROP_API_BASE).strip();
        return router.isEmpty() ? read(ENV_API_BASE, PROP_API_BASE).strip() : router;
    }

    /**
     * Client provider under {@code env} strategy.
     *
     * @return configured provider, else {@code OpenAI}
     */
    public static String provider() {
        String provider = read(ENV_PROVIDER, PROP_PROVIDER).strip();
        return provider.isEmpty() ? DEFAULT_PROVIDER : provider;
    }

    private static String read(String envKey, String propertyKey) {
        String value = System.getenv(envKey);
        if (value == null || value.isBlank()) {
            value = System.getProperty(propertyKey);
        }
        return value == null ? "" : value;
    }
}
