/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns the typed configuration into the shape agent-core's permission engine reads.
 *
 * <p>The author-facing shape is built for writing (scalar fallback, paths as map keys, no execute
 * axis); the engine's shape is built for judging (regular structure, every axis present). The
 * conversion lives here and only here — a host that re-derived it would be re-deriving the engine's
 * key names, and a typo there fails silently.</p>
 *
 * @since 0.1.2
 */
public final class EngineConfigTranslator {
    /** Engine schema identifier for the tiered policy. */
    public static final String SCHEMA_TIERED_POLICY = "tiered_policy";

    /** Engine permission mode; fixed to normal, strict is not exposed to configuration authors. */
    public static final String PERMISSION_MODE_NORMAL = "normal";

    /** Snapshot key holding the allowed tool names. */
    public static final String ALLOWED_TOOLS_KEY = "allowed_tools";

    /** Default path match semantics. */
    private static final String DEFAULT_MATCH = "prefix";

    private EngineConfigTranslator() {
    }

    /**
     * Translates the configuration into an immutable engine snapshot.
     *
     * @param config typed configuration
     * @return engine-shaped snapshot including the allowed tools list
     * @since 0.1.2
     */
    public static Map<String, Object> toSnapshot(ToolGuardrailConfig config) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("schema", SCHEMA_TIERED_POLICY);
        // Written explicitly: the engine defaults it to true, but installation refuses a config that
        // does not declare it, so leaving it out would mean a silently inactive guardrail.
        snapshot.put("enabled", config.enabled());
        snapshot.put("permission_mode", PERMISSION_MODE_NORMAL);
        snapshot.put("defaults", translateDefaults(config.defaults()));
        if (!config.tools().isEmpty()) {
            snapshot.put("tools", new LinkedHashMap<String, Object>(config.tools()));
        }
        snapshot.put("rules", translateRules(config.rules()));
        // Persisted "always allow" is currently closed; a fixed empty list keeps host leftovers out.
        snapshot.put("approval_overrides", List.of());
        Map<String, Object> fileGuard = translateFileGuard(config.fileGuard());
        if (!fileGuard.isEmpty()) {
            snapshot.put("file_guard", fileGuard);
        }
        snapshot.put(ALLOWED_TOOLS_KEY, List.copyOf(config.allowedTools()));
        return Collections.unmodifiableMap(snapshot);
    }

    private static Map<String, Object> translateDefaults(String defaults) {
        Map<String, Object> engineDefaults = new LinkedHashMap<>();
        if (defaults != null) {
            engineDefaults.put("*", defaults);
        }
        return engineDefaults;
    }

    private static List<Map<String, Object>> translateRules(List<RuleConfig> rules) {
        List<Map<String, Object>> engineRules = new ArrayList<>(rules.size());
        for (RuleConfig rule : rules) {
            Map<String, Object> engineRule = new LinkedHashMap<>();
            engineRule.put("id", rule.id());
            engineRule.put("pattern", rule.pattern());
            engineRule.put("action", rule.action());
            engineRule.put("tools", rule.tools());
            engineRules.add(engineRule);
        }
        return engineRules;
    }

    private static Map<String, Object> translateFileGuard(List<FileGuardConfig> fileGuard) {
        if (fileGuard.isEmpty()) {
            return Map.of();
        }
        List<Map<String, Object>> paths = new ArrayList<>(fileGuard.size());
        fileGuard.forEach(entry -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", entry.path());
            if (entry.read() != null) {
                item.put("read", entry.read());
            }
            if (entry.write() != null) {
                item.put("write", entry.write());
            }
            item.put("match", DEFAULT_MATCH);
            paths.add(item);
        });
        Map<String, Object> engineFileGuard = new LinkedHashMap<>();
        engineFileGuard.put("enabled", Boolean.TRUE);
        // Engine default semantics: reads and writes allowed, execution asks. The author-facing shape
        // does not expose the execute axis, so this is where it gets its value.
        engineFileGuard.put("defaults", Map.of("read", GuardrailLevels.ALLOW, "write", GuardrailLevels.ALLOW,
                "exec", GuardrailLevels.ASK));
        engineFileGuard.put("paths", paths);
        return engineFileGuard;
    }
}
