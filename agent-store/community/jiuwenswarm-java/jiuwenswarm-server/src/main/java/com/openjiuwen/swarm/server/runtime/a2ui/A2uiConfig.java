/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;

import com.openjiuwen.swarm.common.Config;

/**
 * Configuration helpers for the A2UI feature.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/a2ui/config.py}. The Java port
 * translates {@code A2UIConfig} (as a record), the
 * {@code SUPPORTED_A2UI_PROTOCOL_VERSIONS} set, the
 * {@code get_a2ui_config} builder, the two
 * {@code is_a2ui_*_enabled} helpers, and the boolean
 * normaliser {@code _to_bool}. The active-runtime helper
 * {@code get_current_a2ui_config} reads the active JiuwenSwarm config.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@code A2UIConfig} (Java record): migrated with
 *       {@code generationEnabled} as a derived property
 *       (alias for {@code enabled}, matches Python's
 *       {@code @property generation_enabled}).</li>
 *   <li>Builder + env-var override: real body.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class A2uiConfig {

    private static final Logger LOG = LoggerFactory.getLogger(A2uiConfig.class);

    /** Supported A2UI protocol versions. Mirrors Python's
     * {@code SUPPORTED_A2UI_PROTOCOL_VERSIONS}. */
    public static final Set<String> SUPPORTED_PROTOCOL_VERSIONS = Set.of("0.8");

    /**
     * Runtime switches controlling the optional A2UI feature.
     * Mirrors Python's {@code A2UIConfig} dataclass.
     */
    public record A2UIConfig(
            boolean enabled,
            boolean renderingEnabled,
            String protocolVersion,
            boolean streamValidationEnabled,
            boolean nonWebFallbackEnabled,
            boolean devSmokeToolsEnabled) {

        /**
         * Whether A2UI generation and response processing are
         * enabled. Alias for {@link #enabled}, matches Python's
         * {@code @property generation_enabled}.
         */
        public boolean generationEnabled() {
            return enabled;
        }
    }

    private A2uiConfig() {
    }

    /** Parse config and environment boolean values with a stable
     * default. Mirrors Python's {@code _to_bool}. */
    public static boolean toBool(Object value, boolean defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        String text = String.valueOf(value).strip().toLowerCase();
        if (text.equals("1") || text.equals("true") || text.equals("yes") || text.equals("on")) {
            return true;
        }
        if (text.equals("0") || text.equals("false") || text.equals("no") || text.equals("off")) {
            return false;
        }
        return defaultValue;
    }

    /**
     * Build the A2UI config from a config dictionary + environment
     * overrides. Mirrors Python's {@code get_a2ui_config}.
     */
    public static A2UIConfig getA2uiConfig(Map<String, Object> config) {
        Map<String, Object> raw = config == null ? Map.of() : config;
        Object sectionObj = raw.get("a2ui");
        @SuppressWarnings("unchecked")
        Map<String, Object> section = sectionObj instanceof Map
                ? (Map<String, Object>) sectionObj
                : Map.of();

        boolean legacyEnabled = toBool(section.get("enabled"), false);
        boolean generationEnabled = toBool(section.get("generation_enabled"), legacyEnabled);
        boolean renderingEnabled = toBool(section.get("rendering_enabled"), legacyEnabled);

        String legacyEnvEnabled = System.getenv("JIUWENSWARM_A2UI_ENABLED");
        String envGenerationEnabled = System.getenv("JIUWENSWARM_A2UI_GENERATION_ENABLED");
        String envRenderingEnabled = System.getenv("JIUWENSWARM_A2UI_RENDERING_ENABLED");
        if (envGenerationEnabled != null) {
            generationEnabled = toBool(envGenerationEnabled, generationEnabled);
        } else if (legacyEnvEnabled != null) {
            generationEnabled = toBool(legacyEnvEnabled, generationEnabled);
        }
        if (envRenderingEnabled != null) {
            renderingEnabled = toBool(envRenderingEnabled, renderingEnabled);
        } else if (legacyEnvEnabled != null) {
            renderingEnabled = toBool(legacyEnvEnabled, renderingEnabled);
        }

        String protocolVersion = (System.getenv("JIUWENSWARM_A2UI_PROTOCOL_VERSION") != null
                ? System.getenv("JIUWENSWARM_A2UI_PROTOCOL_VERSION")
                : String.valueOf(section.getOrDefault("protocol_version", "0.8")))
                .trim();
        if (!SUPPORTED_PROTOCOL_VERSIONS.contains(protocolVersion)) {
            throw new IllegalArgumentException(
                    "Unsupported A2UI protocol version: " + protocolVersion);
        }

        boolean devSmokeTools = toBool(section.get("dev_smoke_tools_enabled"), false);
        String envSmoke = System.getenv("JIUWENSWARM_A2UI_SMOKE_TOOLS");
        if (envSmoke != null) {
            devSmokeTools = toBool(envSmoke, devSmokeTools);
        }

        return new A2UIConfig(
                generationEnabled,
                renderingEnabled,
                protocolVersion,
                toBool(section.get("stream_validation_enabled"), true),
                toBool(section.get("non_web_fallback_enabled"), false),
                devSmokeTools);
    }

    /** Read the A2UI config from the active JiuwenSwarm runtime config. */
    public static A2UIConfig getCurrentA2uiConfig() {
        try {
            return getA2uiConfig(Config.getConfig());
        } catch (RuntimeException error) {
            LOG.debug("A2UI config lookup failed; disabling A2UI for this request", error);
            return new A2UIConfig(false, false, "0.8", true, false, false);
        }
    }

    /** Whether A2UI generation is enabled. */
    public static boolean isA2uiGenerationEnabled(Map<String, Object> config) {
        return getA2uiConfig(config).generationEnabled();
    }

    /** Whether A2UI is enabled (legacy alias). */
    public static boolean isA2uiEnabled(Map<String, Object> config) {
        return isA2uiGenerationEnabled(config);
    }
}
