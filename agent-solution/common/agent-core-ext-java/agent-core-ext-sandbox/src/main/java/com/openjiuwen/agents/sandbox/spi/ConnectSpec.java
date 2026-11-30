/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.spi;

import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The only configuration view a connector sees, decoupled from core configuration classes.
 *
 * @param sandboxType registered sandbox type
 * @param sandboxId identifier of the already-running sandbox
 * @param baseUrl endpoint resolved by the launcher, may be empty
 * @param extraParams connector specific parameters ({@code launcher_config.extra_params}), never {@code null}
 * @param authHeaders gateway level authentication headers, never {@code null}
 * @param timeoutSeconds HTTP call timeout in seconds, always positive
 * @since 0.1.3
 */
public record ConnectSpec(String sandboxType, String sandboxId, String baseUrl, Map<String, Object> extraParams,
        Map<String, String> authHeaders, int timeoutSeconds) {
    /** Parameter key holding the identifier of the sandbox to connect to. */
    public static final String SANDBOX_ID = "sandbox_id";

    private static final int DEFAULT_TIMEOUT_SECONDS = 30;

    /**
     * Normalizes optional values and copies the maps.
     *
     * @param sandboxType registered sandbox type
     * @param sandboxId sandbox identifier
     * @param baseUrl resolved endpoint or {@code null}
     * @param extraParams connector parameters or {@code null}
     * @param authHeaders authentication headers or {@code null}
     * @param timeoutSeconds HTTP timeout, non-positive values select the default
     */
    public ConnectSpec {
        baseUrl = baseUrl == null ? "" : baseUrl;
        extraParams = extraParams == null ? Map.of() : copyWithoutNullValues(extraParams);
        authHeaders = authHeaders == null ? Map.of() : Map.copyOf(authHeaders);
        timeoutSeconds = timeoutSeconds > 0 ? timeoutSeconds : DEFAULT_TIMEOUT_SECONDS;
    }

    /**
     * Builds the view used by providers from the endpoint returned by the launcher.
     *
     * @param endpoint endpoint returned by the connect launcher
     * @param config gateway configuration of the sandbox card
     * @return connector configuration view
     */
    public static ConnectSpec from(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
        SandboxLauncherConfig launcher = config == null ? null : config.getLauncherConfig();
        Map<String, Object> extra = launcher == null ? Map.of() : launcher.getExtraParams();
        String configuredId = stringValue(extra == null ? null : extra.get(SANDBOX_ID));
        String sandboxId = configuredId.isBlank() && endpoint != null ? endpoint.sandboxId() : configuredId;
        return new ConnectSpec(launcher == null ? "" : launcher.getSandboxType(), sandboxId,
                endpoint == null ? "" : endpoint.baseUrl(), extra, config == null ? null : config.getAuthHeaders(),
                config == null ? 0 : config.getTimeoutSeconds());
    }

    /**
     * Builds the view used by the launcher, before any endpoint is known.
     *
     * @param launcher launcher configuration of the sandbox card
     * @param timeoutSeconds launch timeout in seconds
     * @return connector configuration view
     */
    public static ConnectSpec fromLauncher(SandboxLauncherConfig launcher, int timeoutSeconds) {
        Map<String, Object> extra = launcher.getExtraParams();
        return new ConnectSpec(launcher.getSandboxType(), stringValue(extra == null ? null : extra.get(SANDBOX_ID)),
                launcher.getBaseUrl(), extra, Map.of(), timeoutSeconds);
    }

    /**
     * Returns a non-blank string parameter.
     *
     * @param key parameter key
     * @return parameter value
     * @throws SandboxConnectorException with {@link SandboxConnectorException.Kind#BAD_REQUEST} when missing
     */
    public String requireString(String key) {
        return optString(key, null).orElseThrow(() -> new SandboxConnectorException(
                SandboxConnectorException.Kind.BAD_REQUEST, "extra_params." + key + " is required"));
    }

    /**
     * Returns a string parameter, falling back to an environment variable.
     *
     * @param key parameter key
     * @param envFallback environment variable consulted when the parameter is blank, may be {@code null}
     * @return parameter value when present and non-blank
     */
    public Optional<String> optString(String key, String envFallback) {
        String value = stringValue(extraParams.get(key));
        if (value.isBlank() && envFallback != null) {
            value = stringValue(System.getenv(envFallback));
        }
        return value.isBlank() ? Optional.empty() : Optional.of(value);
    }

    /**
     * Returns an integer parameter.
     *
     * @param key parameter key
     * @param defaultValue value used when the parameter is absent
     * @return parameter value
     * @throws SandboxConnectorException with {@link SandboxConnectorException.Kind#BAD_REQUEST} when not a number
     */
    public int optInt(String key, int defaultValue) {
        Object value = extraParams.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        String text = stringValue(value);
        if (text.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException ex) {
            throw new SandboxConnectorException(SandboxConnectorException.Kind.BAD_REQUEST,
                    "extra_params." + key + " must be an integer: " + text, ex);
        }
    }

    /**
     * Returns a boolean parameter.
     *
     * @param key parameter key
     * @param defaultValue value used when the parameter is absent
     * @return parameter value
     */
    public boolean optBoolean(String key, boolean defaultValue) {
        Object value = extraParams.get(key);
        if (value instanceof Boolean bool) {
            return bool;
        }
        String text = stringValue(value);
        return text.isBlank() ? defaultValue : Boolean.parseBoolean(text.trim());
    }

    /**
     * Returns a string-to-string map parameter.
     *
     * @param key parameter key
     * @return parameter value, empty when absent or not a map
     */
    public Map<String, String> optStringMap(String key) {
        if (!(extraParams.get(key) instanceof Map<?, ?> raw)) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        raw.forEach((name, value) -> {
            if (name != null && value != null) {
                result.put(String.valueOf(name), String.valueOf(value));
            }
        });
        return Map.copyOf(result);
    }

    private static Map<String, Object> copyWithoutNullValues(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> {
            if (key != null && value != null) {
                copy.put(key, value);
            }
        });
        return Map.copyOf(copy);
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
