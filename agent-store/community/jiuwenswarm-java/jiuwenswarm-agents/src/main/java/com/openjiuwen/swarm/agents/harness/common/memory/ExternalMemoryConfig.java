/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.memory;

import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.memory.config.MemoryScopeConfig;
import com.openjiuwen.core.retrieval.common.EmbeddingConfig;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * External memory configuration helpers.
 *
 * <p>Corresponds to Python {@code memory/external_memory_config.py}. Reads
 * {@code memory.external} from config.yaml.
 */
public final class ExternalMemoryConfig {

    private static final Logger LOG = LoggerFactory.getLogger(ExternalMemoryConfig.class);

    private ExternalMemoryConfig() {
    }

    private static final String DEFAULT_USER = "__default__";
    private static final String DEFAULT_SCOPE = "__default__";
    private static final String LTM_SUBDIR = "memory/ltm";
    private static final Set<String> VALID_ENGINES = Set.of("builtin", "external", "both", "none");

    /** Return the memory engine policy: builtin | external | both | none. */
    public static String getMemoryEngine(Map<String, Object> config) {
        Map<String, Object> cfg = config != null ? config : MemoryConfig.loadConfig();
        Map<String, Object> mem = asMap(cfg.get("memory"));
        String value = String.valueOf(mem.getOrDefault("engine", "builtin")).strip().toLowerCase();
        return VALID_ENGINES.contains(value) ? value : "builtin";
    }

    public static String getMemoryEngine() {
        return getMemoryEngine(MemoryConfig.loadConfig());
    }

    /** Engine-level gate for the built-in MemoryRail. */
    public static boolean isBuiltinMemoryAllowed(Map<String, Object> config) {
        String engine = getMemoryEngine(config);
        return engine.equals("builtin") || engine.equals("both");
    }

    public static boolean isBuiltinMemoryAllowed() {
        return isBuiltinMemoryAllowed(MemoryConfig.loadConfig());
    }

    /** Engine-level gate for the ExternalMemoryRail. */
    public static boolean isExternalMemoryAllowed(Map<String, Object> config) {
        String engine = getMemoryEngine(config);
        return engine.equals("external") || engine.equals("both");
    }

    public static boolean isExternalMemoryAllowed() {
        return isExternalMemoryAllowed(MemoryConfig.loadConfig());
    }

    /** Return the {@code memory.external} section with defaults filled in. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> getExternalMemoryConfig(Map<String, Object> config) {
        Map<String, Object> cfg = config != null ? config : MemoryConfig.loadConfig();
        Map<String, Object> mem = asMap(cfg.get("memory"));
        Object extObj = mem.get("external");
        Map<String, Object> ext = extObj instanceof Map<?, ?> e ? (Map<String, Object>) e : Map.of();

        Map<String, Object> result = new HashMap<>();
        result.put("provider", ((String) ext.getOrDefault("provider", "")).strip());
        result.put("user_id", ext.getOrDefault("user_id", DEFAULT_USER));
        result.put("scope_id", ext.getOrDefault("scope_id", DEFAULT_SCOPE));
        result.put("allowed_plugins", ext.getOrDefault("allowed_plugins", List.of()));
        result.put("openjiuwen", ext.getOrDefault("openjiuwen", Map.of()));
        result.put("mem0", ext.getOrDefault("mem0", Map.of()));
        result.put("openviking", ext.getOrDefault("openviking", Map.of()));
        result.put("lakebase", ext.getOrDefault("lakebase", Map.of()));
        result.put("jiuwen", ext.getOrDefault("jiuwen", Map.of()));
        return result;
    }

    public static Map<String, Object> getExternalMemoryConfig() {
        return getExternalMemoryConfig(MemoryConfig.loadConfig());
    }

    /** Return True iff external memory is both engine-allowed and has a provider. */
    public static boolean isExternalMemoryEnabled(Map<String, Object> config) {
        if (!isExternalMemoryAllowed(config)) {
            return false;
        }
        Object provider = getExternalMemoryConfig(config).get("provider");
        return provider instanceof String s && !s.isEmpty();
    }

    public static boolean isExternalMemoryEnabled() {
        return isExternalMemoryEnabled(MemoryConfig.loadConfig());
    }

    /** Default LTM data dir under {workspace_dir}/memory/ltm. */
    static Path resolveLtmDir() {
        Path base = Paths.getUserWorkspaceDir().resolve(LTM_SUBDIR);
        try {
            Files.createDirectories(base);
        } catch (Exception e) {
            LOG.warn("[external_memory] Failed to create LTM dir: {}", e.getMessage());
        }
        return base;
    }

    /**
     * Map jiuwenswarm config into what OpenJiuwenMemoryProvider expects.
     *
     * @return [provider_config, scope_config]
     */
    public static Object[] buildOpenjiuwenProviderConfig(Map<String, Object> extCfg, Map<String, Object> fullConfig) {
        Map<String, Object> ojCfg = asMap(extCfg.get("openjiuwen"));
        Path ltmDir = resolveLtmDir();

        String kvBackend = String.valueOf(ojCfg.getOrDefault("kv_type", "shelve")).toLowerCase();
        String kvPath = ojCfg.get("kv_path") instanceof String s && !s.isEmpty()
                ? s : ltmDir.resolve("kv").toString();

        String vectorBackend = String.valueOf(ojCfg.getOrDefault("vector_type", "chroma")).toLowerCase();
        String vectorDir = ojCfg.get("vector_persist_dir") instanceof String s && !s.isEmpty()
                ? s : ltmDir.resolve("chroma").toString();

        String dbBackend = String.valueOf(ojCfg.getOrDefault("db_type", "sqlite")).toLowerCase();
        String dbPath = ojCfg.get("db_path") instanceof String s && !s.isEmpty()
                ? s : ltmDir.resolve("ltm.db").toString();

        Map<String, String> embedCfg = MemoryConfig.getEmbedConfig();
        Map<String, Object> embedding = new HashMap<>();
        embedding.put("model_name", embedCfg.get("model") != null ? embedCfg.get("model")
                : System.getenv("EMBED_MODEL"));
        embedding.put("base_url", embedCfg.get("base_url") != null ? embedCfg.get("base_url")
                : System.getenv("EMBED_BASE_URL"));
        embedding.put("api_key", embedCfg.get("api_key") != null ? embedCfg.get("api_key")
                : System.getenv("EMBED_API_KEY"));
        if (embedding.get("model_name") == null || ((String) embedding.get("model_name")).isEmpty()) {
            LOG.warn("[external_memory] Embedding not configured — OpenJiuwen LTM will skip vector search");
        }

        Map<String, Object> providerConfig = new HashMap<>();
        providerConfig.put("kv", Map.of("backend", kvBackend, "path", kvPath));
        providerConfig.put("vector", Map.of("backend", vectorBackend, "persist_directory", vectorDir));
        providerConfig.put("db", Map.of("backend", dbBackend, "path", dbPath));
        providerConfig.put("embedding", embedding);

        MemoryScopeConfig scopeConfig = buildScopeConfig(fullConfig, embedding);
        return new Object[]{providerConfig, scopeConfig};
    }

    /** Build MemoryScopeConfig from config.yaml's models.defaults list. */
    static MemoryScopeConfig buildScopeConfig(Map<String, Object> fullConfig, Map<String, Object> embedding) {
        Map<String, Object> cfg = fullConfig != null ? fullConfig : MemoryConfig.loadConfig();
        Map<String, Object> modelsCfg = asMap(cfg.get("models"));

        Object defaultsObj = modelsCfg.get("defaults");
        Map<String, Object> defaultModel = new HashMap<>();
        if (defaultsObj instanceof List<?> defaults) {
            for (Object entry : defaults) {
                if (entry instanceof Map<?, ?> e && Boolean.TRUE.equals(e.get("is_default"))) {
                    defaultModel = asMap(entry);
                    break;
                }
            }
            if (defaultModel.isEmpty() && !defaults.isEmpty()
                    && defaults.get(0) instanceof Map<?, ?> first) {
                defaultModel = asMap(first);
            }
        } else if (defaultsObj instanceof Map<?, ?> d) {
            defaultModel = asMap(d);
        } else {
            defaultModel = asMap(modelsCfg.get("default"));
        }

        Map<String, Object> clientCfg = asMap(defaultModel.get("model_client_config"));
        Map<String, Object> modelObjCfg = asMap(defaultModel.get("model_config_obj"));

        String apiBase = (String) clientCfg.getOrDefault("api_base", "");
        String apiKey = (String) clientCfg.getOrDefault("api_key", "");
        String modelName = (String) clientCfg.getOrDefault("model_name", "");
        String clientProvider = (String) clientCfg.getOrDefault("client_provider", "OpenAI");
        boolean verifySsl = clientCfg.getOrDefault("verify_ssl", true) instanceof Boolean b ? b : true;
        double timeout = clientCfg.get("timeout") instanceof Number n ? n.doubleValue() : 1800.0;

        if (apiKey.isEmpty() || modelName.isEmpty() || apiBase.isEmpty()) {
            LOG.warn("[external_memory] LLM not configured (models.defaults[is_default=true]) — "
                    + "sync_turn (fact extraction) will not work");
            return null;
        }

        ModelRequestConfig modelCfg = ModelRequestConfig.builder()
                .modelName(modelName)
                .temperature(modelObjCfg.get("temperature") instanceof Number t ? t.doubleValue() : 0.2)
                .topP(modelObjCfg.get("top_p") instanceof Number p ? p.doubleValue() : 0.7)
                .build();

        ModelClientConfig modelClientCfg = ModelClientConfig.builder()
                .clientProvider(clientProvider)
                .apiKey(apiKey)
                .apiBase(apiBase)
                .verifySsl(verifySsl)
                .timeout(timeout)
                .build();

        String embedModelName = (String) embedding.getOrDefault("model_name", "");
        String embedBaseUrl = (String) embedding.getOrDefault("base_url", "");
        String embedApiKey = (String) embedding.get("api_key");

        MemoryScopeConfig.Builder scopeBuilder = MemoryScopeConfig.builder()
                .modelCfg(modelCfg)
                .modelClientCfg(modelClientCfg);

        if (!embedModelName.isEmpty() && !embedBaseUrl.isEmpty()) {
            EmbeddingConfig embedCfgObj = new EmbeddingConfig(embedModelName, embedBaseUrl, embedApiKey);
            scopeBuilder.embeddingCfg(embedCfgObj);
        } else {
            LOG.warn("[external_memory] Embedding model_name or base_url missing — "
                    + "MemoryScopeConfig will not include embedding_cfg");
        }

        LOG.info("[external_memory] LLM config built for LTM: model={} api_base={}", modelName, apiBase);
        return scopeBuilder.build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }
}
