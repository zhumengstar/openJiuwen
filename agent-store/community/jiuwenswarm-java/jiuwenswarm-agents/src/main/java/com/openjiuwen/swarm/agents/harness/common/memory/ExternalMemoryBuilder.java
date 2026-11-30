/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.memory;

import com.openjiuwen.memory.external.Mem0MemoryProvider;
import com.openjiuwen.core.memory.external.MemoryProvider;
import com.openjiuwen.memory.external.OpenJiuwenMemoryProvider;
import com.openjiuwen.memory.external.OpenVikingMemoryProvider;
import com.openjiuwen.harness.rails.memory.ExternalMemoryRail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;

/**
 * Builder for ExternalMemoryRail — single entry point, config-driven.
 *
 * <p>Corresponds to Python {@code memory/external_memory_builder.py}. Dispatches on
 * {@code memory.external.provider}: openjiuwen / mem0 / openviking / lakebase /
 * jiuwenmemory / plugin / "" (disabled).
 *
 * <p>Any failure returns null — the main flow is never blocked.
 */
public final class ExternalMemoryBuilder {

    private static final Logger LOG = LoggerFactory.getLogger(ExternalMemoryBuilder.class);

    private ExternalMemoryBuilder() {
    }

    private static final java.util.Set<String> BUILTIN_PROVIDERS =
            java.util.Set.of("openjiuwen", "mem0", "openviking");

    /** Build an ExternalMemoryRail from config, or null if disabled/failed. */
    public static ExternalMemoryRail buildExternalMemoryRail(Map<String, Object> config, String workspaceDir) {
        ExternalMemoryRail rail;
        try {
            Class.forName("com.openjiuwen.harness.rails.ExternalMemoryRail");
        } catch (ClassNotFoundException exc) {
            LOG.warn("[ExternalMemoryBuilder] ExternalMemoryRail import failed: {}", exc.getMessage());
            return null;
        }

        Map<String, Object> extCfg = ExternalMemoryConfig.getExternalMemoryConfig(config);
        String providerName = (String) extCfg.getOrDefault("provider", "");
        if (providerName.isEmpty()) {
            return null;
        }

        MemoryProvider provider;
        try {
            provider = switch (providerName) {
                case "openjiuwen" -> buildOpenjiuwenProvider(extCfg, config);
                case "mem0" -> buildMem0Provider(extCfg);
                case "openviking" -> buildOpenvikingProvider(extCfg);
                case "lakebase" -> buildLakebaseProvider(extCfg);
                case "jiuwenmemory" -> buildJiuwenProvider(extCfg, config);
                default -> loadPluginProvider(providerName,
                        (java.util.List<String>) extCfg.getOrDefault("allowed_plugins", java.util.List.of()));
            };
        } catch (Exception exc) {
            LOG.warn("[ExternalMemoryBuilder] build provider '{}' failed: {}", providerName, exc.getMessage());
            return null;
        }

        if (provider == null) {
            return null;
        }

        try {
            rail = new ExternalMemoryRail(
                    provider,
                    (String) extCfg.getOrDefault("user_id", "__default__"),
                    (String) extCfg.getOrDefault("scope_id", "__default__"),
                    null);
            LOG.info("[ExternalMemoryBuilder] ExternalMemoryRail built (provider={})", providerName);
            return rail;
        } catch (Exception exc) {
            LOG.warn("[ExternalMemoryBuilder] rail construction failed: {}", exc.getMessage());
            return null;
        }
    }

    public static ExternalMemoryRail buildExternalMemoryRail() {
        return buildExternalMemoryRail(MemoryConfig.loadConfig(), ".");
    }

    private static MemoryProvider buildOpenjiuwenProvider(Map<String, Object> extCfg, Map<String, Object> fullConfig) {
        Object[] built = ExternalMemoryConfig.buildOpenjiuwenProviderConfig(extCfg, fullConfig);
        Map<String, Object> providerConfig = (Map<String, Object>) built[0];
        return new OpenJiuwenMemoryProvider(providerConfig);
    }

    private static MemoryProvider buildMem0Provider(Map<String, Object> extCfg) {
        Map<String, Object> mem0Cfg = asMap(extCfg.get("mem0"));
        String apiKey = strOrEnv(mem0Cfg.get("api_key"), "MEM0_API_KEY", "");
        String userId = strOrEnv(mem0Cfg.get("user_id"), "MEM0_USER_ID", "jiuwenswarm-user");
        String agentId = strOrEnv(mem0Cfg.get("agent_id"), "MEM0_AGENT_ID", "jiuwenswarm");
        boolean rerank = mem0Cfg.getOrDefault("rerank", true) instanceof Boolean b ? b : true;

        Mem0MemoryProvider provider = new Mem0MemoryProvider(apiKey, userId, agentId, rerank);
        if (!provider.isAvailable()) {
            LOG.warn("[ExternalMemoryBuilder] Mem0 unavailable (no API key)");
            return null;
        }
        return provider;
    }

    private static MemoryProvider buildOpenvikingProvider(Map<String, Object> extCfg) {
        Map<String, Object> vkCfg = asMap(extCfg.get("openviking"));
        String endpoint = strOrEnv(vkCfg.get("endpoint"), "OPENVIKING_ENDPOINT", "");
        String apiKey = strOrEnv(vkCfg.get("api_key"), "OPENVIKING_API_KEY", "");
        String account = strOrEnv(vkCfg.get("account"), "OPENVIKING_ACCOUNT", "root");
        String user = strOrEnv(vkCfg.get("user"), "OPENVIKING_USER", "default");

        OpenVikingMemoryProvider provider = new OpenVikingMemoryProvider(endpoint, apiKey, account, user, "default");
        if (!provider.isAvailable()) {
            LOG.warn("[ExternalMemoryBuilder] OpenViking unavailable (no endpoint)");
            return null;
        }
        return provider;
    }

    /**
     * Build LakeBase (DBay) external memory provider.
     *
     * <p>NOTE: {@code LakeBaseMemoryProvider} does not exist in agent-core-java yet.
     * This is an interface stub that throws until the provider is available upstream.
     */
    private static MemoryProvider buildLakebaseProvider(Map<String, Object> extCfg) {
        Map<String, Object> lbCfg = asMap(extCfg.get("lakebase"));
        String apiKey = strOrEnv(lbCfg.get("api_key"), "LAKEBASE_API_KEY", "");
        String baseUrl = strOrEnv(lbCfg.get("base_url"), "LAKEBASE_API_URL", "http://localhost:8080/api/v1");
        String baseId = strOrEnv(lbCfg.get("base_id"), "LAKEBASE_MEM_BASE_ID", "mem_default");
        String databaseId = strOrEnv(lbCfg.get("database_id"), "LAKEBASE_DATABASE_ID", "db_agent_memory");
        double timeout = lbCfg.get("timeout") instanceof Number n ? n.doubleValue() : 60.0;

        if (apiKey.isEmpty()) {
            LOG.warn("[ExternalMemoryBuilder] LakeBase unavailable (no api_key)");
            return null;
        }
        LOG.warn("[ExternalMemoryBuilder] LakeBaseMemoryProvider not yet in agent-core-java; stubbed. "
                + "base_url={}, base_id={}", baseUrl, baseId);
        return new LakeBaseProviderStub(apiKey, baseUrl, baseId, databaseId, timeout);
    }

    /**
     * Build Jiuwen (agent-memory) external memory provider — server or sdk.
     *
     * <p>NOTE: {@code JiuwenMemoryProvider} does not exist in agent-core-java yet.
     * Stubbed until the provider is available upstream.
     */
    private static MemoryProvider buildJiuwenProvider(Map<String, Object> extCfg, Map<String, Object> fullConfig) {
        Map<String, Object> jCfg = asMap(extCfg.get("jiuwen"));
        String mode = strOrEnv(jCfg.get("mode"), "JIUWEN_MEMORY_MODE", "server").strip().toLowerCase();
        String tenantId = strOrEnv(jCfg.get("tenant_id"), "JIUWEN_MEMORY_TENANT_ID", "default");
        String userId = strOrEnv(jCfg.get("user_id"), "JIUWEN_MEMORY_USER_ID", "");
        boolean inferTurns = jCfg.getOrDefault("infer_turns", true) instanceof Boolean b ? b : true;
        boolean saveAssistantTurns = jCfg.getOrDefault("save_assistant_turns", false) instanceof Boolean b ? b : false;

        if ("sdk".equals(mode)) {
            Map<String, Object> sdkCfg = asMap(jCfg.get("sdk"));
            Map<String, Object> configDict = buildJiuwenSdkConfigDict(sdkCfg, fullConfig);
            LOG.warn("[ExternalMemoryBuilder] JiuwenMemoryProvider not yet in agent-core-java; stubbed (mode=sdk, tenant={})", tenantId);
            return new JiuwenProviderStub("sdk", null, "", tenantId, userId, inferTurns, saveAssistantTurns, configDict);
        }

        Map<String, Object> serverCfg = asMap(jCfg.get("server"));
        String baseUrl = firstNonEmpty(
                serverCfg.get("base_url"), jCfg.get("base_url"),
                System.getenv("JIUWEN_MEMORY_BASE_URL"), "http://127.0.0.1:8137");
        String apiKey = firstNonEmpty(
                serverCfg.get("api_key"), jCfg.get("api_key"),
                System.getenv("JIUWEN_MEMORY_API_KEY"), "");
        double readTimeout = Math.max(
                parseTimeout(serverCfg.get("read_timeout"), jCfg.get("read_timeout"), 30.0), 30.0);
        double writeTimeout = Math.max(
                parseTimeout(serverCfg.get("write_timeout"), jCfg.get("write_timeout"), 120.0), 120.0);

        LOG.warn("[ExternalMemoryBuilder] JiuwenMemoryProvider not yet in agent-core-java; stubbed (mode=server, base_url={}, tenant={})", baseUrl, tenantId);
        return new JiuwenProviderStub("server", baseUrl, apiKey, tenantId, userId, readTimeout, writeTimeout, inferTurns, saveAssistantTurns, null);
    }

    static Map<String, Object> buildJiuwenSdkConfigDict(Map<String, Object> sdkCfg, Map<String, Object> fullConfig) {
        String kvType = strOrDefault(sdkCfg.get("kv_type"), "sqlite").toLowerCase();
        String kvUrl = strOrEmpty(sdkCfg.get("kv_url"));
        String vectorType = strOrDefault(sdkCfg.get("vector_type"), "milvus").toLowerCase();
        String vectorUrl = strOrEmpty(sdkCfg.get("vector_url"));
        String dbType = strOrDefault(sdkCfg.get("db_type"), "elasticsearch").toLowerCase();
        String dbUrl = strOrEmpty(sdkCfg.get("db_url"));
        int embedderDim = sdkCfg.get("embedder_dim") instanceof Number n ? n.intValue() : 1024;

        Map<String, Object> kvStore = kvSpec(kvType, kvUrl);
        Map<String, Object> vectorStore = vectorSpec(vectorType, vectorUrl, embedderDim);
        Map<String, Object> fulltextStore = fulltextSpec(dbType, dbUrl);

        Map<String, String> llmCreds = jiuwenswarmLlmCreds(fullConfig);
        Map<String, String> embedCreds = MemoryConfig.getEmbedConfig();

        Map<String, Object> globals = new HashMap<>();
        globals.put("vector_enabled", true);
        globals.put("graph_enabled", false);
        globals.put("rerank_enabled", false);
        globals.put("embedder_dim", embedderDim);
        globals.put("chunk_size", 512);
        globals.put("enable_thinking", "false");
        globals.put("embedder_ssl_verify", "false");
        if (llmCreds.get("api_key") != null && !llmCreds.get("api_key").isEmpty()
                && llmCreds.get("model") != null && !llmCreds.get("model").isEmpty()
                && llmCreds.get("base_url") != null && !llmCreds.get("base_url").isEmpty()) {
            globals.put("llm_api_key", llmCreds.get("api_key"));
            globals.put("llm_model", llmCreds.get("model"));
            globals.put("llm_base_url", llmCreds.get("base_url"));
        }
        if (embedCreds.get("api_key") != null && !embedCreds.get("api_key").isEmpty()
                && embedCreds.get("base_url") != null && !embedCreds.get("base_url").isEmpty()
                && embedCreds.get("model") != null && !embedCreds.get("model").isEmpty()) {
            globals.put("embedder_api_key", embedCreds.get("api_key"));
            globals.put("embedder_base_url", stripEmbeddingsSuffix(embedCreds.get("base_url")));
            globals.put("embedder_model", embedCreds.get("model"));
        }

        Map<String, Object> cfg = new HashMap<>();
        cfg.put("globals", globals);
        cfg.put("tokenizer", Map.of("default", Map.of("target", "jieba")));
        cfg.put("kv_store", kvStore);
        cfg.put("vector_store", vectorStore);
        cfg.put("fulltext_store", fulltextStore);
        if (llmCreds.get("api_key") != null && !llmCreds.get("api_key").isEmpty()
                && llmCreds.get("model") != null && !llmCreds.get("model").isEmpty()
                && llmCreds.get("base_url") != null && !llmCreds.get("base_url").isEmpty()) {
            cfg.put("llm", Map.of("default", Map.of("target", llmCreds.get("target"))));
        }
        if (embedCreds.get("api_key") != null && !embedCreds.get("api_key").isEmpty()
                && embedCreds.get("base_url") != null && !embedCreds.get("base_url").isEmpty()
                && embedCreds.get("model") != null && !embedCreds.get("model").isEmpty()) {
            cfg.put("embedder", Map.of("default", Map.of("target", "openai")));
        }
        return cfg;
    }

    private static Map<String, Object> kvSpec(String kvType, String kvUrl) {
        if ("redis".equals(kvType)) {
            return Map.of("default", Map.of("target", "redis",
                    "params", Map.of("url", kvUrl.isEmpty() ? "redis://localhost:6379/0" : kvUrl)));
        }
        if ("memory".equals(kvType)) {
            return Map.of("default", Map.of("target", "memory"));
        }
        String effectiveUrl = kvUrl;
        if (effectiveUrl != null && !effectiveUrl.isEmpty() && effectiveUrl.contains("://")) {
            effectiveUrl = "agent_memory.db";
        }
        return Map.of("default", Map.of("target", "sqlite",
                "params", Map.of("db_path",
                        (effectiveUrl == null || effectiveUrl.isEmpty()) ? "agent_memory.db" : effectiveUrl)));
    }

    private static Map<String, Object> vectorSpec(String vectorType, String vectorUrl, int dim) {
        if ("memory".equals(vectorType)) {
            return Map.of("default", Map.of("target", "memory"));
        }
        return Map.of("default", Map.of("target", "milvus", "params", Map.of(
                "uri", vectorUrl == null || vectorUrl.isEmpty() ? "http://localhost:19530" : vectorUrl,
                "collection", "agent_memory_vectors",
                "dim", dim,
                "metric_type", "COSINE")));
    }

    private static Map<String, Object> fulltextSpec(String dbType, String dbUrl) {
        if ("memory".equals(dbType)) {
            return Map.of("default", Map.of("target", "memory"));
        }
        return Map.of("default", Map.of("target", "elasticsearch",
                "params", Map.of("hosts", dbUrl == null || dbUrl.isEmpty() ? "http://localhost:9200" : dbUrl)));
    }

    static Map<String, String> jiuwenswarmLlmCreds(Map<String, Object> fullConfig) {
        Map<String, Object> cfg = fullConfig != null ? fullConfig : MemoryConfig.loadConfig();
        Map<String, Object> modelsCfg = asMap(cfg.get("models"));
        Object defaultsObj = modelsCfg.get("defaults");
        Map<String, Object> defaultModel = new HashMap<>();
        if (defaultsObj instanceof java.util.List<?> defaults) {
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
        }

        Map<String, Object> clientCfg = asMap(defaultModel.get("model_client_config"));
        String apiBase = (String) clientCfg.getOrDefault("api_base", "");
        String apiKey = (String) clientCfg.getOrDefault("api_key", "");
        String modelName = (String) clientCfg.getOrDefault("model_name", "");
        String clientProvider = String.valueOf(clientCfg.getOrDefault("client_provider", "OpenAI"));

        boolean isDashscope = (apiBase + clientProvider).toLowerCase().contains("dashscope");
        String target = isDashscope ? "dashscope" : "openai";
        Map<String, String> result = new HashMap<>();
        result.put("api_key", apiKey);
        result.put("model", modelName);
        result.put("base_url", apiBase);
        result.put("target", target);
        return result;
    }

    static String stripEmbeddingsSuffix(String baseUrl) {
        if (baseUrl == null || baseUrl.isEmpty()) {
            return baseUrl;
        }
        String s = baseUrl.replaceAll("/+$", "");
        String lower = s.toLowerCase();
        for (String suffix : new String[]{"/embeddings", "/embedding"}) {
            if (lower.endsWith(suffix)) {
                return s.substring(0, s.length() - suffix.length()).replaceAll("/+$", "");
            }
        }
        return baseUrl;
    }

    private static MemoryProvider loadPluginProvider(String name, java.util.List<String> allowed) {
        try {
            Class<?> loaderClass = Class.forName(
                    "com.openjiuwen.swarm.agents.harness.common.memory.PluginDiscovery");
            return (MemoryProvider) loaderClass.getMethod("loadMemoryPlugin",
                    String.class, java.util.List.class).invoke(null, name, allowed);
        } catch (ClassNotFoundException e) {
            LOG.warn("[ExternalMemoryBuilder] plugin '{}' requested but plugin_discovery not yet available", name);
            return null;
        } catch (Exception e) {
            LOG.warn("[ExternalMemoryBuilder] plugin '{}' load failed: {}", name, e.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static String strOrEnv(Object configVal, String envVar, String defaultValue) {
        if (configVal instanceof String s && !s.isEmpty()) {
            return s;
        }
        String env = System.getenv(envVar);
        return env != null && !env.isEmpty() ? env : defaultValue;
    }

    private static String strOrDefault(Object configVal, String defaultValue) {
        if (configVal instanceof String s && !s.isEmpty()) {
            return s;
        }
        return defaultValue;
    }

    private static String strOrEmpty(Object configVal) {
        if (configVal instanceof String s) {
            return s;
        }
        return "";
    }

    private static String firstNonEmpty(Object... values) {
        for (Object v : values) {
            if (v instanceof String s && !s.isEmpty()) {
                return s;
            }
        }
        return "";
    }

    private static double parseTimeout(Object a, Object b, double fallback) {
        if (a instanceof Number n) {
            return n.doubleValue();
        }
        if (b instanceof Number n) {
            return n.doubleValue();
        }
        return fallback;
    }

    /**
     * Stub for {@code LakeBaseMemoryProvider} (not yet in agent-core-java).
     */
    public static final class LakeBaseProviderStub extends MemoryProvider {
        private final String apiKey;
        private final String baseUrl;
        private final String baseId;
        private final String databaseId;
        private final double timeout;

        LakeBaseProviderStub(String apiKey, String baseUrl, String baseId, String databaseId, double timeout) {
            this.apiKey = apiKey;
            this.baseUrl = baseUrl;
            this.baseId = baseId;
            this.databaseId = databaseId;
            this.timeout = timeout;
        }

        @Override
        public String getName() {
            return "lakebase";
        }

        @Override
        public boolean isAvailable() {
            return apiKey != null && !apiKey.isEmpty();
        }

        @Override
        public java.util.concurrent.CompletableFuture<Void> initialize(Map<String, Object> kwargs) {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }

        @Override
        public java.util.List<Map<String, Object>> getToolSchemas() {
            return java.util.List.of();
        }

        @Override
        public java.util.concurrent.CompletableFuture<String> handleToolCall(String toolName, Map<String, Object> args) {
            return java.util.concurrent.CompletableFuture.completedFuture("");
        }

        @Override
        public java.util.concurrent.CompletableFuture<String> prefetch(String query, Map<String, Object> kwargs) {
            return java.util.concurrent.CompletableFuture.completedFuture("");
        }

        @Override
        public java.util.concurrent.CompletableFuture<Void> syncTurn(String userMsg, String assistantMsg,
                Map<String, Object> kwargs) {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Stub for {@code JiuwenMemoryProvider} (not yet in agent-core-java).
     */
    public static final class JiuwenProviderStub extends MemoryProvider {
        private final String mode;
        private final String baseUrl;
        private final String apiKey;
        private final String tenantId;
        private final String userId;
        private final boolean inferTurns;
        private final boolean saveAssistantTurns;
        private final double readTimeout;
        private final double writeTimeout;
        private final Map<String, Object> configDict;

        JiuwenProviderStub(String mode, String baseUrl, String apiKey, String tenantId, String userId,
                           double readTimeout, double writeTimeout,
                           boolean inferTurns, boolean saveAssistantTurns, Map<String, Object> configDict) {
            this.mode = mode;
            this.baseUrl = baseUrl;
            this.apiKey = apiKey;
            this.tenantId = tenantId;
            this.userId = userId;
            this.readTimeout = readTimeout;
            this.writeTimeout = writeTimeout;
            this.inferTurns = inferTurns;
            this.saveAssistantTurns = saveAssistantTurns;
            this.configDict = configDict;
        }

        JiuwenProviderStub(String mode, String baseUrl, String apiKey, String tenantId, String userId,
                           boolean inferTurns, boolean saveAssistantTurns, Map<String, Object> configDict) {
            this(mode, baseUrl, apiKey, tenantId, userId, 30.0, 120.0, inferTurns, saveAssistantTurns, configDict);
        }

        @Override
        public String getName() {
            return "jiuwenmemory";
        }

        @Override
        public boolean isAvailable() {
            return baseUrl != null && !baseUrl.isEmpty();
        }

        @Override
        public java.util.concurrent.CompletableFuture<Void> initialize(Map<String, Object> kwargs) {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }

        @Override
        public java.util.List<Map<String, Object>> getToolSchemas() {
            return java.util.List.of();
        }

        @Override
        public java.util.concurrent.CompletableFuture<String> handleToolCall(String toolName, Map<String, Object> args) {
            return java.util.concurrent.CompletableFuture.completedFuture("");
        }

        @Override
        public java.util.concurrent.CompletableFuture<String> prefetch(String query, Map<String, Object> kwargs) {
            return java.util.concurrent.CompletableFuture.completedFuture("");
        }

        @Override
        public java.util.concurrent.CompletableFuture<Void> syncTurn(String userMsg, String assistantMsg,
                Map<String, Object> kwargs) {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }
    }
}
