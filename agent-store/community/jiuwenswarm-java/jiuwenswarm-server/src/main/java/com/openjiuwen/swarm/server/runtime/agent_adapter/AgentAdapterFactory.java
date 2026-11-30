/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * SDK choice resolution and adapter factory.
 *
 * <p>Mirrors the bottom half of Python's {@code agent_adapters.py}:
 * {@code resolve_sdk_choice} + {@code create_adapter}. The adapter
 * implementation classes (e.g. {@code JiuWenSwarmDeepAdapter},
 * {@code JiuwenSwarmCodeAdapter}) live in {@code interface_deep.py} and
 * {@code interface_code.py} respectively.
 *
 * @since 0.2.5
 */
public final class AgentAdapterFactory {

    private static final Logger LOG = LoggerFactory.getLogger(AgentAdapterFactory.class);

    /** Environment variable that overrides the SDK choice. */
    public static final String SDK_ENV_VAR = "JIUWENSWARM_AGENT_SDK";

    /** Currently supported SDKs. */
    public static final String SDK_HARNESS = "harness";
    public static final String SDK_PI = "pi";

    /** Default SDK when the env var is unset or unknown. */
    public static final String DEFAULT_SDK = SDK_HARNESS;

    /** Adapter instance modes. */
    public static final String MODE_AGENT = "agent";
    public static final String MODE_CODE = "code";

    private AgentAdapterFactory() {
    }

    /**
     * Resolve SDK choice from the {@link #SDK_ENV_VAR} environment variable.
     *
     * @return one of {@link #SDK_HARNESS} or {@link #SDK_PI}; defaults to
     *         {@link #DEFAULT_SDK} for unset/empty/unknown values
     */
    public static String resolveSdkChoice() {
        String raw = System.getenv(SDK_ENV_VAR);
        if (raw == null) {
            raw = "";
        }
        raw = raw.trim().toLowerCase();
        if (raw.isEmpty()) {
            LOG.debug("[SDK] {} not set, using default: {}", SDK_ENV_VAR, DEFAULT_SDK);
            return DEFAULT_SDK;
        }
        if (SDK_HARNESS.equals(raw) || SDK_PI.equals(raw)) {
            LOG.info("[SDK] Resolved SDK: {}", raw);
            return raw;
        }
        LOG.warn("[SDK] Unknown SDK value '{}', fallback to {}", raw, DEFAULT_SDK);
        return DEFAULT_SDK;
    }

    /**
     * Build the SDK adapter instance.
     *
     * <p>The {@code harness} adapter maps to
     * {@code JiuWenSwarmDeepAdapter} (mode = {@code agent}) or
     * {@code JiuwenSwarmCodeAdapter} (mode = {@code code}). Both
     * implementations use the public Agent Runtime Java service API.
     *
     * @param sdk  SDK name, or {@code null} to resolve from env
     * @param mode instance mode: {@code agent} (default) or {@code code}
     * @return an {@link AgentAdapter} instance
     * @throws UnsupportedOperationException when {@code sdk == pi}
     * @throws IllegalStateException for unknown SDK names
     */
    public static AgentAdapter createAdapter(String sdk, String mode) {
        String sdkName = (sdk == null || sdk.isEmpty()) ? resolveSdkChoice() : sdk;
        String chosenMode = (mode == null || mode.isEmpty()) ? MODE_AGENT : mode;

        if (SDK_HARNESS.equals(sdkName)) {
            return MODE_CODE.equals(chosenMode)
                    ? new JiuwenSwarmCodeAdapter() : new JiuWenSwarmDeepAdapter();
        }
        if (SDK_PI.equals(sdkName)) {
            throw new UnsupportedOperationException(
                    "SDK '" + sdkName + "' is not yet implemented. Currently supported: " + SDK_HARNESS);
        }
        throw new IllegalStateException(
                "Unknown SDK '" + sdkName + "'. Supported: " + SDK_HARNESS + ", " + SDK_PI + " (reserved)");
    }

    /**
     * Default-mode convenience overload.
     */
    public static AgentAdapter createAdapter(String sdk) {
        return createAdapter(sdk, MODE_AGENT);
    }

    /**
     * Default-argument convenience overload.
     */
    public static AgentAdapter createAdapter() {
        return createAdapter(null, MODE_AGENT);
    }
}
