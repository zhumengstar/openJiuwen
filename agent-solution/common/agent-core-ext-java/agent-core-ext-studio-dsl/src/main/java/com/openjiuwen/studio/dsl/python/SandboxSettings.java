/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.sysop.config.ContainerScope;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Sandbox connection settings for Studio DSL code nodes (Python {@code SECURITY_SANDBOX_*} analogue).
 *
 * <p>Environment variables win over same-named system properties; both are resolved once by
 * {@link #fromEnvironment()}. The server may be blank, which means sandbox auto-installation is
 * disabled and code nodes keep the existing fail-closed behavior.</p>
 *
 * @since 2026-10-30
 */
public final class SandboxSettings {
    /** Default sandbox provider type (Python {@code SECURITY_SANDBOX_TYPE} default). */
    public static final String DEFAULT_SANDBOX_TYPE = "aio";

    /** Default launcher type. */
    public static final String DEFAULT_LAUNCHER_TYPE = "pre_deploy";

    /** Default isolation prefix. */
    public static final String DEFAULT_PREFIX = "studio_dsl";

    /** Default gateway/execution timeout in seconds. */
    public static final int DEFAULT_TIMEOUT_SECONDS = 300;

    /** Default idle container TTL in seconds. */
    public static final int DEFAULT_IDLE_TTL_SECONDS = 600;

    private static final String ENV_SERVER = "SECURITY_SANDBOX_SERVER";
    private static final String ENV_TYPE = "SECURITY_SANDBOX_TYPE";
    private static final String ENV_SCOPE = "SECURITY_SANDBOX_SCOPE";
    private static final String ENV_TIMEOUT = "SECURITY_SANDBOX_TIMEOUT";
    private static final String ENV_IDLE_TTL = "SECURITY_SANDBOX_IDLE_TTL";
    private static final String ENV_PREFIX = "STUDIO_DSL_SANDBOX_PREFIX";
    private static final String ENV_CUSTOM_ID = "STUDIO_DSL_SANDBOX_CUSTOM_ID";
    private static final String ENV_LAUNCHER = "STUDIO_DSL_SANDBOX_LAUNCHER_TYPE";
    private static final String ENV_EXTRA_PARAMS = "STUDIO_DSL_SANDBOX_EXTRA_PARAMS";
    private static final String ENV_AUTH_HEADERS = "STUDIO_DSL_SANDBOX_AUTH_HEADERS";
    private static final String ENV_AUTO = "STUDIO_DSL_SANDBOX_AUTO";

    private static final String PROP_SERVER = "studio.dsl.sandbox.server";
    private static final String PROP_TYPE = "studio.dsl.sandbox.type";
    private static final String PROP_SCOPE = "studio.dsl.sandbox.scope";
    private static final String PROP_TIMEOUT = "studio.dsl.sandbox.timeout-seconds";
    private static final String PROP_IDLE_TTL = "studio.dsl.sandbox.idle-ttl-seconds";
    private static final String PROP_PREFIX = "studio.dsl.sandbox.prefix";
    private static final String PROP_CUSTOM_ID = "studio.dsl.sandbox.custom-id";
    private static final String PROP_LAUNCHER = "studio.dsl.sandbox.launcher-type";
    private static final String PROP_EXTRA_PARAMS = "studio.dsl.sandbox.extra-params";
    private static final String PROP_AUTH_HEADERS = "studio.dsl.sandbox.auth-headers";
    private static final String PROP_AUTO = "studio.dsl.sandbox.auto";

    private static final Pattern SERVER_SCHEME = Pattern.compile("(?i)^(https?|wss?)://.+$");
    private static final int ERROR_DETAIL_LIMIT = 120;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> OBJECT_MAP = new TypeReference<>() { };
    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() { };

    private final String server;
    private final String sandboxType;
    private final String launcherType;
    private final ContainerScope containerScope;
    private final String customId;
    private final String prefix;
    private final int timeoutSeconds;
    private final int idleTtlSeconds;
    private final Map<String, Object> extraParams;
    private final Map<String, String> authHeaders;
    private final boolean autoInstall;

    private SandboxSettings(Builder builder) {
        this.server = normalizeServer(builder.server);
        this.sandboxType = blankToDefault(builder.sandboxType, DEFAULT_SANDBOX_TYPE);
        this.launcherType = blankToDefault(builder.launcherType, DEFAULT_LAUNCHER_TYPE);
        this.containerScope = supportedScope(builder.containerScope);
        this.customId = builder.customId == null ? "" : builder.customId.trim();
        this.prefix = blankToDefault(builder.prefix, DEFAULT_PREFIX);
        this.timeoutSeconds = positive(builder.timeoutSeconds, "timeoutSeconds");
        this.idleTtlSeconds = positive(builder.idleTtlSeconds, "idleTtlSeconds");
        this.extraParams = Map.copyOf(builder.extraParams);
        this.authHeaders = Map.copyOf(builder.authHeaders);
        this.autoInstall = builder.autoInstall;
    }

    /**
     * builder.
     *
     * @return new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Reads settings from {@code SECURITY_SANDBOX_*} environment variables and
     * {@code studio.dsl.sandbox.*} system properties (environment wins).
     *
     * @return settings; {@link #server()} is blank when sandbox is not configured
     */
    public static SandboxSettings fromEnvironment() {
        return from(key -> value(System.getenv(key)), key -> value(System.getProperty(key)));
    }

    static SandboxSettings from(Function<String, String> env, Function<String, String> property) {
        Objects.requireNonNull(env, "env");
        Objects.requireNonNull(property, "property");
        return builder()
                .server(resolve(env, property, ENV_SERVER, PROP_SERVER))
                .sandboxType(resolve(env, property, ENV_TYPE, PROP_TYPE))
                .launcherType(resolve(env, property, ENV_LAUNCHER, PROP_LAUNCHER))
                .containerScope(parseScope(resolve(env, property, ENV_SCOPE, PROP_SCOPE)))
                .customId(resolve(env, property, ENV_CUSTOM_ID, PROP_CUSTOM_ID))
                .prefix(resolve(env, property, ENV_PREFIX, PROP_PREFIX))
                .timeoutSeconds(parseInt(resolve(env, property, ENV_TIMEOUT, PROP_TIMEOUT),
                        DEFAULT_TIMEOUT_SECONDS, ENV_TIMEOUT))
                .idleTtlSeconds(parseInt(resolve(env, property, ENV_IDLE_TTL, PROP_IDLE_TTL),
                        DEFAULT_IDLE_TTL_SECONDS, ENV_IDLE_TTL))
                .extraParams(parseObject(resolve(env, property, ENV_EXTRA_PARAMS, PROP_EXTRA_PARAMS),
                        ENV_EXTRA_PARAMS))
                .authHeaders(parseStringMap(resolve(env, property, ENV_AUTH_HEADERS, PROP_AUTH_HEADERS),
                        ENV_AUTH_HEADERS))
                .autoInstall(parseBoolean(resolve(env, property, ENV_AUTO, PROP_AUTO), ENV_AUTO))
                .build();
    }

    /**
     * server.
     *
     * @return sandbox base URL (blank when not configured)
     */
    public String server() {
        return server;
    }

    /**
     * sandboxType.
     *
     * @return sandbox provider type
     */
    public String sandboxType() {
        return sandboxType;
    }

    /**
     * launcherType.
     *
     * @return launcher type
     */
    public String launcherType() {
        return launcherType;
    }

    /**
     * containerScope.
     *
     * @return isolation scope
     */
    public ContainerScope containerScope() {
        return containerScope;
    }

    /**
     * customId.
     *
     * @return fixed custom id (blank means derive from tenant)
     */
    public String customId() {
        return customId;
    }

    /**
     * prefix.
     *
     * @return isolation prefix
     */
    public String prefix() {
        return prefix;
    }

    /**
     * timeoutSeconds.
     *
     * @return gateway/execution timeout
     */
    public int timeoutSeconds() {
        return timeoutSeconds;
    }

    /**
     * idleTtlSeconds.
     *
     * @return idle container TTL
     */
    public int idleTtlSeconds() {
        return idleTtlSeconds;
    }

    /**
     * extraParams.
     *
     * @return immutable launcher extra parameters
     */
    public Map<String, Object> extraParams() {
        return extraParams;
    }

    /**
     * authHeaders.
     *
     * @return immutable gateway auth headers
     */
    public Map<String, String> authHeaders() {
        return authHeaders;
    }

    /**
     * autoInstall.
     *
     * @return true when implicit installation is allowed
     */
    public boolean autoInstall() {
        return autoInstall;
    }

    private static String resolve(
            Function<String, String> env, Function<String, String> property, String envKey, String propKey) {
        String value = value(env.apply(envKey));
        if (value.isBlank()) {
            value = value(property.apply(propKey));
        }
        return value.trim();
    }

    private static String value(String raw) {
        return raw == null ? "" : raw;
    }

    private static String normalizeServer(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (!value.isBlank() && !SERVER_SCHEME.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    "sandbox server must start with http://, https://, ws:// or wss://: " + value);
        }
        return value;
    }

    private static String blankToDefault(String raw, String defaultValue) {
        return raw == null || raw.isBlank() ? defaultValue : raw.trim();
    }

    private static ContainerScope supportedScope(ContainerScope scope) {
        ContainerScope resolved = scope == null ? ContainerScope.CUSTOM : scope;
        if (resolved == ContainerScope.SESSION) {
            throw new IllegalArgumentException(
                    "sandbox container scope session is not supported; use system or custom");
        }
        return resolved;
    }

    private static ContainerScope parseScope(String raw) {
        if (raw == null || raw.isBlank()) {
            return ContainerScope.CUSTOM;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "system" -> ContainerScope.SYSTEM;
            case "custom" -> ContainerScope.CUSTOM;
            case "session" -> throw new IllegalArgumentException(
                    "sandbox container scope session is not supported; use system or custom");
            default -> throw new IllegalArgumentException("unknown SECURITY_SANDBOX_SCOPE: " + raw);
        };
    }

    private static int parseInt(String raw, int defaultValue, String key) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException(key + " must be an integer: " + raw, exception);
        }
    }

    private static int positive(int value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive: " + value);
        }
        return value;
    }

    private static boolean parseBoolean(String raw, String key) {
        if (raw == null || raw.isBlank()) {
            return true;
        }
        String value = raw.trim();
        if ("true".equalsIgnoreCase(value) || "1".equals(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value) || "0".equals(value)) {
            return false;
        }
        throw new IllegalArgumentException(key + " must be true or false: " + raw);
    }

    private static Map<String, Object> parseObject(String raw, String key) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            return new LinkedHashMap<>(MAPPER.readValue(raw, OBJECT_MAP));
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException(key + " must be a JSON object: " + truncate(raw), exception);
        }
    }

    private static Map<String, String> parseStringMap(String raw, String key) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            return new LinkedHashMap<>(MAPPER.readValue(raw, STRING_MAP));
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException(key + " must be a JSON object: " + truncate(raw), exception);
        }
    }

    private static String truncate(String raw) {
        return raw.length() <= ERROR_DETAIL_LIMIT ? raw : raw.substring(0, ERROR_DETAIL_LIMIT) + "...";
    }

    /**
     * Builder for {@link SandboxSettings}.
     *
     * @since 2026-10-30
     */
    public static final class Builder {
        private String server = "";
        private String sandboxType = DEFAULT_SANDBOX_TYPE;
        private String launcherType = DEFAULT_LAUNCHER_TYPE;
        private ContainerScope containerScope = ContainerScope.CUSTOM;
        private String customId = "";
        private String prefix = DEFAULT_PREFIX;
        private int timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
        private int idleTtlSeconds = DEFAULT_IDLE_TTL_SECONDS;
        private Map<String, Object> extraParams = new LinkedHashMap<>();
        private Map<String, String> authHeaders = new LinkedHashMap<>();
        private boolean autoInstall = true;

        private Builder() {
        }

        /**
         * server.
         *
         * @param value sandbox base URL
         * @return this builder
         */
        public Builder server(String value) {
            this.server = value;
            return this;
        }

        /**
         * sandboxType.
         *
         * @param value provider type
         * @return this builder
         */
        public Builder sandboxType(String value) {
            this.sandboxType = value;
            return this;
        }

        /**
         * launcherType.
         *
         * @param value launcher type
         * @return this builder
         */
        public Builder launcherType(String value) {
            this.launcherType = value;
            return this;
        }

        /**
         * containerScope.
         *
         * @param value isolation scope
         * @return this builder
         */
        public Builder containerScope(ContainerScope value) {
            this.containerScope = value;
            return this;
        }

        /**
         * customId.
         *
         * @param value fixed custom id
         * @return this builder
         */
        public Builder customId(String value) {
            this.customId = value;
            return this;
        }

        /**
         * prefix.
         *
         * @param value isolation prefix
         * @return this builder
         */
        public Builder prefix(String value) {
            this.prefix = value;
            return this;
        }

        /**
         * timeoutSeconds.
         *
         * @param value timeout in seconds
         * @return this builder
         */
        public Builder timeoutSeconds(int value) {
            this.timeoutSeconds = value;
            return this;
        }

        /**
         * idleTtlSeconds.
         *
         * @param value idle TTL in seconds
         * @return this builder
         */
        public Builder idleTtlSeconds(int value) {
            this.idleTtlSeconds = value;
            return this;
        }

        /**
         * extraParams.
         *
         * @param value launcher extra parameters
         * @return this builder
         */
        public Builder extraParams(Map<String, Object> value) {
            this.extraParams = value == null ? new LinkedHashMap<>() : new LinkedHashMap<>(value);
            return this;
        }

        /**
         * authHeaders.
         *
         * @param value gateway auth headers
         * @return this builder
         */
        public Builder authHeaders(Map<String, String> value) {
            this.authHeaders = value == null ? new LinkedHashMap<>() : new LinkedHashMap<>(value);
            return this;
        }

        /**
         * autoInstall.
         *
         * @param value whether implicit installation is allowed
         * @return this builder
         */
        public Builder autoInstall(boolean value) {
            this.autoInstall = value;
            return this;
        }

        /**
         * build.
         *
         * @return immutable settings
         */
        public SandboxSettings build() {
            return new SandboxSettings(this);
        }
    }
}
