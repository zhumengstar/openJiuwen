/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.memory;

import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Memory configuration for JiuWenSwarm.
 *
 * <p>Corresponds to Python {@code memory/config.py}. Configuration is loaded from
 * {@code config/config.yaml}; embedding API settings are in the {@code embed} section.
 */
public final class MemoryConfig {

    private static final Logger LOG = LoggerFactory.getLogger(MemoryConfig.class);

    private MemoryConfig() {
    }

    public static final String DEFAULT_CONFIG_PATH = Paths.getConfigFile().toString();
    public static final String DEFAULT_WORKSPACE_DIR = Paths.getAgentWorkspaceDir().toString();

    private static volatile Map<String, Object> configCache = null;

    /** Recursively resolve environment variables in config values. */
    public static Object resolveEnvVars(Object value) {
        return Config.resolveEnvVars(value);
    }

    /** Clear config cache so next loadConfig() re-reads config.yaml. */
    public static void clearConfigCache() {
        configCache = null;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> loadConfig() {
        Map<String, Object> cached = configCache;
        if (cached != null) {
            return cached;
        }
        Path configPath = Paths.getConfigFile();
        if (!Files.exists(configPath)) {
            LOG.warn("Config file not found: {}", configPath);
            configCache = new HashMap<>();
            return configCache;
        }
        try {
            String yamlText = Files.readString(configPath);
            Yaml yaml = new Yaml();
            Object loaded = yaml.load(yamlText);
            if (loaded == null) {
                loaded = new HashMap<>();
            }
            Map<String, Object> config = (Map<String, Object>) loaded;
            config = (Map<String, Object>) resolveEnvVars(config);
            configCache = config;
            return config;
        } catch (IOException e) {
            LOG.warn("Failed to load config: {}", e.getMessage());
            configCache = new HashMap<>();
            return configCache;
        }
    }

    /** Get embedding configuration from config file. */
    public static Map<String, String> getEmbedConfig() {
        Map<String, Object> config = loadConfig();
        Map<String, Object> embedConfig = asMap(config.get("embed"));
        Map<String, String> result = new HashMap<>();
        result.put("api_key", (String) embedConfig.get("embed_api_key"));
        result.put("base_url", (String) embedConfig.get("embed_base_url"));
        result.put("model", (String) embedConfig.get("embed_model"));
        return result;
    }

    /**
     * Memory configuration settings.
     *
     * <p>Corresponds to Python {@code @dataclass MemorySettings}.
     */
    public static final class MemorySettings {
        public String provider = "openai_compatible";
        public String model = "text-embedding-v3";
        public String fallback = "mock";
        public List<String> sources = new ArrayList<>(List.of("memory", "sessions"));
        public List<String> extraPaths = new ArrayList<>();
        public Map<String, Object> chunking = new HashMap<>(Map.of("tokens", 256, "overlap", 32));
        public Map<String, Object> query = new HashMap<>(Map.of(
                "maxResults", 10,
                "minScore", 0.3,
                "hybrid", Map.of(
                        "enabled", true,
                        "vectorWeight", 0.7,
                        "textWeight", 0.3,
                        "candidateMultiplier", 2.0)));
        public Map<String, Object> store = new HashMap<>(Map.of(
                "path", "memory.db",
                "vector", Map.of("enabled", true),
                "fts", Map.of("enabled", true)));
        public Map<String, Object> sync = new HashMap<>(Map.of(
                "watch", true,
                "watchDebounceMs", 2000,
                "onSearch", true,
                "onSessionStart", true,
                "intervalMinutes", 0));
        public Map<String, Object> cache = new HashMap<>(Map.of(
                "enabled", true,
                "maxEntries", 10000));
    }

    /** Create MemorySettings instance with config overrides. */
    public static MemorySettings createMemorySettings(String workspaceDir, Map<String, Object> overrides) {
        Map<String, Object> config = loadConfig();
        Map<String, String> embedConfig = getEmbedConfig();
        Map<String, Object> memoryConfig = asMap(config.get("memory"));

        MemorySettings settings = new MemorySettings();
        settings.model = Optional.ofNullable(embedConfig.get("model")).orElse(settings.model);

        if (!memoryConfig.isEmpty()) {
            if (memoryConfig.containsKey("provider")) {
                settings.provider = (String) memoryConfig.get("provider");
            }
            if (memoryConfig.containsKey("fallback")) {
                settings.fallback = (String) memoryConfig.get("fallback");
            }
            if (memoryConfig.containsKey("sources")) {
                settings.sources = asList(memoryConfig.get("sources"));
            }
            if (memoryConfig.containsKey("extraPaths")) {
                settings.extraPaths = asList(memoryConfig.get("extraPaths"));
            }
            if (memoryConfig.containsKey("chunking")) {
                settings.chunking = asMap(memoryConfig.get("chunking"));
            }
            if (memoryConfig.containsKey("query")) {
                settings.query = asMap(memoryConfig.get("query"));
            }
            if (memoryConfig.containsKey("sync")) {
                settings.sync = asMap(memoryConfig.get("sync"));
            }
            if (memoryConfig.containsKey("cache")) {
                settings.cache = asMap(memoryConfig.get("cache"));
            }
        }

        Map<String, Object> effectiveOverrides = overrides != null ? new HashMap<>(overrides) : new HashMap<>();
        if (!effectiveOverrides.containsKey("store")) {
            Map<String, Object> storeConfig = asMap(memoryConfig.get("store"));
            Map<String, Object> storeOverride = new HashMap<>();
            storeOverride.put("path", storeConfig.getOrDefault("path", "memory.db"));
            storeOverride.put("vector", storeConfig.getOrDefault("vector", Map.of("enabled", true)));
            storeOverride.put("fts", storeConfig.getOrDefault("fts", Map.of("enabled", true)));
            effectiveOverrides.put("store", storeOverride);
        }

        for (Map.Entry<String, Object> entry : effectiveOverrides.entrySet()) {
            switch (entry.getKey()) {
                case "provider" -> settings.provider = (String) entry.getValue();
                case "model" -> settings.model = (String) entry.getValue();
                case "fallback" -> settings.fallback = (String) entry.getValue();
                case "sources" -> settings.sources = asList(entry.getValue());
                case "extraPaths" -> settings.extraPaths = asList(entry.getValue());
                case "chunking" -> settings.chunking = asMap(entry.getValue());
                case "query" -> settings.query = asMap(entry.getValue());
                case "store" -> settings.store = asMap(entry.getValue());
                case "sync" -> settings.sync = asMap(entry.getValue());
                case "cache" -> settings.cache = asMap(entry.getValue());
                default -> { }
            }
        }
        return settings;
    }

    public static MemorySettings createMemorySettings() {
        return createMemorySettings(DEFAULT_WORKSPACE_DIR, null);
    }

    public static boolean isAgentMode(String mode) {
        String normalized = mode != null ? mode.strip() : "";
        return normalized.equals("agent") || normalized.equals("agent.plan")
                || normalized.equals("agent.fast") || normalized.equals("plan")
                || normalized.equals("fast");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> resolveModeMemory(String mode, Map<String, Object> config) {
        Map<String, Object> modesCfg = config != null && config.get("modes") instanceof Map<?, ?> mc
                ? (Map<String, Object>) mc : Map.of();
        String normalizedMode = mode != null ? mode.strip() : "";

        Map<String, Object> node;
        if (isAgentMode(normalizedMode)) {
            node = asMap(modesCfg.get("agent"));
        } else if (normalizedMode.equals("code") || normalizedMode.startsWith("code.")) {
            node = asMap(modesCfg.get("code"));
        } else {
            return Map.of();
        }
        Object mem = node.get("memory");
        return mem instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    /** Check if built-in memory is enabled for the given mode. */
    public static boolean isMemoryEnabled(String mode, Map<String, Object> config) {
        try {
            Map<String, Object> memCfg = resolveModeMemory(mode, config);
            String normalizedMode = mode != null ? mode.strip() : "";
            boolean isCode = normalizedMode.equals("code") || normalizedMode.startsWith("code.");
            boolean defaultValue = isCode;
            Object enabled = memCfg.get("enabled");
            if (enabled instanceof Boolean b) {
                return b;
            }
            if (enabled instanceof String s) {
                return Boolean.parseBoolean(s);
            }
            return defaultValue;
        } catch (Exception e) {
            LOG.warn("Invalid memory config, disable memory, error: {}", e.getMessage());
            return false;
        }
    }

    public static boolean isMemoryEnabled(String mode) {
        return isMemoryEnabled(mode, loadConfig());
    }

    /** Check if proactive memory is enabled for the given mode. */
    public static boolean isProactiveMemory(String mode, Map<String, Object> config) {
        try {
            if (isAgentMode(mode)) {
                return false;
            }
            Object proactive = resolveModeMemory(mode, config).get("is_proactive");
            if (proactive instanceof Boolean b) {
                return b;
            }
            return false;
        } catch (Exception e) {
            LOG.warn("Invalid proactive memory config, disable proactive memory, error: {}", e.getMessage());
            return false;
        }
    }

    public static boolean isProactiveMemory(String mode) {
        return isProactiveMemory(mode, loadConfig());
    }

    /** Check if auto-memory (post-conversation extraction) is enabled. */
    public static boolean isAutoMemoryEnabled(String mode, Map<String, Object> config) {
        String token = mode != null ? mode.strip() : "";
        if (token.startsWith("code")) {
            try {
                Object val = resolveModeMemory(mode, config).get("auto_coding_memory");
                if (val instanceof Boolean b) {
                    return b;
                }
                return false;
            } catch (Exception e) {
                LOG.warn("Invalid auto_coding_memory config, disabled. error: {}", e.getMessage());
                return false;
            }
        }
        try {
            Map<String, Object> cfg = config;
            if (cfg == null) {
                cfg = Config.getConfig();
            }
            Object val = cfg.get("auto_memory_enabled");
            if (val instanceof Boolean b) {
                return b;
            }
            return true;
        } catch (Exception e) {
            return true;
        }
    }

    public static boolean isAutoMemoryEnabled(String mode) {
        return isAutoMemoryEnabled(mode, loadConfig());
    }

    /** Read memory.mode: "cloud" or "local" (default). */
    public static String getMemoryMode(Map<String, Object> config) {
        Map<String, Object> memoryCfg = config != null ? asMap(config.get("memory")) : Map.of();
        String mode = String.valueOf(memoryCfg.getOrDefault("mode", "local")).strip().toLowerCase();
        return "cloud".equals(mode) ? "cloud" : "local";
    }

    public static String getMemoryMode() {
        return getMemoryMode(loadConfig());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static <T> List<T> asList(Object o) {
        return o instanceof List<?> l ? (List<T>) l : new ArrayList<>();
    }
}
