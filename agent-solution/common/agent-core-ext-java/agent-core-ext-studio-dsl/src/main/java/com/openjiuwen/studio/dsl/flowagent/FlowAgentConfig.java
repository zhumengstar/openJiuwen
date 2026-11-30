/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowagent;

import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * FlowAgent config — 1:1 with Python {@code FlowAgentConfig}.
 *
 * @since 2026-08-26
 */
public final class FlowAgentConfig {
    /**
     * JIUWEN_AGENT_TYPE.
     *
     * @since 0.1.0
     */
    public static final String JIUWEN_AGENT_TYPE = "jiuwen.agent";

    private final String strategyName;
    private final String strategyProvider;
    private final int maxIteration;
    private final boolean streaming;
    private final boolean withChatHistory;
    private final int chatHistoryMaxTurn;
    private final String systemPrompt;
    private final Map<String, Object> llmConfig;
    private final List<Map<String, Object>> plugins;

    /** Optional remote-agent id (test plan / FEAT failure surface). */
    private final String agentId;

    /** Optional remote-agent url (test plan / FEAT failure surface). */
    private final String url;

    /**
     * True when llm identity was copied from Studio {@code configs.model} and session
     * {@code model_map} must supply api_base/api_key.
     */
    private final boolean requiresSessionModelMap;

    private FlowAgentConfig(
            String strategyName,
            String strategyProvider,
            int maxIteration,
            boolean streaming,
            boolean withChatHistory,
            int chatHistoryMaxTurn,
            String systemPrompt,
            Map<String, Object> llmConfig,
            List<Map<String, Object>> plugins,
            String agentId,
            String url,
            boolean requiresSessionModelMap) {
        this.strategyName = strategyName;
        this.strategyProvider = strategyProvider;
        this.maxIteration = maxIteration;
        this.streaming = streaming;
        this.withChatHistory = withChatHistory;
        this.chatHistoryMaxTurn = chatHistoryMaxTurn;
        this.systemPrompt = systemPrompt;
        this.llmConfig = llmConfig;
        this.plugins = plugins;
        this.agentId = agentId;
        this.url = url;
        this.requiresSessionModelMap = requiresSessionModelMap;
    }

    /**
     * from.
     *
     * @param nodeId nodeId
     * @param conf conf
     * @return result
     * @since 0.1.0
     */
    public static FlowAgentConfig from(String nodeId, Map<String, Object> conf) {
        Map<String, Object> c = conf == null ? Map.of() : conf;
        String strategyName = str(first(c, "strategy_name", "strategyName"), "ReAct");
        String strategyProvider = str(first(c, "strategy_provider", "strategyProvider"), "JiuWen");
        int maxIteration = intVal(first(c, "max_iteration", "maxIteration"), 9);
        boolean streaming = boolVal(c.get("streaming"), false);
        boolean withChatHistory = boolVal(first(c, "with_chat_history", "withChatHistory"), true);
        int chatHistoryMaxTurn = intVal(first(c, "chat_history_max_turn", "chatHistoryMaxTurn"), 0);
        String systemPrompt = str(first(c, "system_prompt", "systemPrompt"), "");
        Map<String, Object> llmConfig = llmConfigFrom(c);
        List<Map<String, Object>> plugins = listOfMaps(c.get("plugins"));
        String agentId = str(first(c, "agentId", "agent_id"), "");
        String url = str(firstNonNull(c, "url", "agentUrl", "agent_url").orElse(null), "");
        boolean requiresSessionModelMap = needsSessionModelMap(c);

        FlowAgentConfig cfg = new FlowAgentConfig(
                strategyName,
                strategyProvider,
                maxIteration,
                streaming,
                withChatHistory,
                chatHistoryMaxTurn,
                systemPrompt,
                llmConfig,
                plugins,
                agentId,
                url,
                requiresSessionModelMap);
        cfg.validate(nodeId);
        return cfg;
    }

    void validate(String nodeId) {
        if (!"ReAct".equals(strategyName)) {
            throw new NodeExecutionException(
                    nodeId,
                    JIUWEN_AGENT_TYPE,
                    NodeCauseCode.NODE_CONFIG_INVALID,
                    "Unsupported strategy: " + strategyName + ", only ReAct is supported");
        }
        if (!"JiuWen".equals(strategyProvider)) {
            throw new NodeExecutionException(
                    nodeId,
                    JIUWEN_AGENT_TYPE,
                    NodeCauseCode.NODE_CONFIG_INVALID,
                    "Unsupported strategy provider: " + strategyProvider + ", only JiuWen is supported");
        }
        if (maxIteration < 1) {
            throw new NodeExecutionException(
                    nodeId,
                    JIUWEN_AGENT_TYPE,
                    NodeCauseCode.NODE_CONFIG_INVALID,
                    "Invalid max_iteration: " + maxIteration + ", must be >= 1");
        }
        // L1#7 / oracle pydantic: max_iteration le=100.
        if (maxIteration > 100) {
            throw new NodeExecutionException(
                    nodeId,
                    JIUWEN_AGENT_TYPE,
                    NodeCauseCode.NODE_CONFIG_INVALID,
                    "Invalid max_iteration: " + maxIteration + ", must be <= 100");
        }
        // FEAT-031 §3 / L2: config incomplete must not silently COMPLETED.
        // Accept either remote pair (agentId+url) or a usable llm_config.
        boolean remoteOk = !agentId.isBlank() && !url.isBlank();
        boolean llmOk = hasUsableLlmConfig(llmConfig) || hasStudioModelDeclaration(llmConfig);
        if (!remoteOk && !llmOk) {
            List<String> missing = new ArrayList<>();
            if (agentId.isBlank()) {
                missing.add("agentId");
            }
            if (url.isBlank()) {
                missing.add("url");
            }
            missing.add("llm_config");
            throw new NodeExecutionException(
                    nodeId,
                    JIUWEN_AGENT_TYPE,
                    NodeCauseCode.NODE_CONFIG_INVALID,
                    "missing required config: "
                            + String.join(", ", missing)
                            + " (need agentId+url or a usable llm_config with model_name/api_base)");
        }
    }

    /**
     * Prefer inline {@code llm_config}; otherwise copy Studio {@code configs.model}
     * (modelName / id / string model / local extension endpoint).
     *
     * @param c node configs
     * @return llm config map (possibly with model identity only)
     */
    static Map<String, Object> llmConfigFrom(Map<String, Object> c) {
        Map<String, Object> llm = mapOf(first(c, "llm_config", "llmConfig"));
        if (hasUsableLlmConfig(llm)) {
            return llm;
        }
        Map<String, Object> fromStudio = copyFromStudioModel(c);
        return fromStudio.isEmpty() ? llm : fromStudio;
    }

    /**
     * True when the llm block names a model but has no inline HTTP endpoint.
     *
     * <p>Studio {@code jiuwen.LLMReAct} exports often carry {@code llm_config.model_name} only.
     * The host {@code model_map} still has to supply {@code api_base}. An inline {@code api_base}
     * (top level, {@code model_client_config}, or {@code extension}) opts out.
     *
     * @param c node configs
     * @return whether session {@code model_map} is required
     */
    static boolean needsSessionModelMap(Map<String, Object> c) {
        Map<String, Object> llm = llmConfigFrom(c);
        if (hasInlineEndpoint(llm)) {
            return false;
        }
        return hasUsableLlmConfig(llm) || hasStudioModelDeclaration(llm);
    }

    /**
     * Copy Studio node {@code model} / {@code modelConfig} / nested {@code llm.model} into llm_config.
     *
     * @param c node configs
     * @return llm map, empty when no Studio model block is present
     */
    static Map<String, Object> copyFromStudioModel(Map<String, Object> c) {
        Map<String, Object> llm = new LinkedHashMap<>();
        Map<String, Object> model = studioModelMap(c);
        String modelName = studioModelName(c, model);
        if (!blank(modelName)) {
            llm.put("model_name", modelName);
        }
        String modelType = firstNonBlank(str(model.get("modelType"), ""), str(model.get("model_type"), ""));
        if (!blank(modelType)) {
            llm.put("model_provider", modelType);
            llm.put("modelType", modelType);
        }
        copyExtensionEndpoint(llm, mapOf(model.get("extension")));
        return llm;
    }

    /**
     * True when llm_config can identify a model endpoint (local ReAct path).
     *
     * @param llm llm_config map
     * @return whether config is usable
     */
    static boolean hasUsableLlmConfig(Map<String, Object> llm) {
        if (llm == null || llm.isEmpty()) {
            return false;
        }
        if (!blank(str(llm.get("model_name"), "")) || !blank(str(llm.get("modelName"), ""))) {
            return true;
        }
        if (hasInlineEndpoint(llm)) {
            return true;
        }
        Object rcRaw = llm.get("request_config");
        if (rcRaw == null) {
            rcRaw = llm.get("requestConfig");
        }
        if (rcRaw instanceof Map<?, ?> rc) {
            if (!blank(str(rc.get("model_name"), "")) || !blank(str(rc.get("modelName"), ""))) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when Studio copied a local {@code configs.model} block (identity may be filled later
     * from session {@code model_map}).
     *
     * @param llm llm_config after Studio copy
     * @return whether a Studio model declaration is present
     */
    static boolean hasStudioModelDeclaration(Map<String, Object> llm) {
        if (llm == null || llm.isEmpty()) {
            return false;
        }
        if (!blank(str(llm.get("model_name"), str(llm.get("modelName"), "")))) {
            return true;
        }
        if (!blank(str(llm.get("modelType"), str(llm.get("model_type"), "")))) {
            return true;
        }
        return llm.get("extension") instanceof Map<?, ?>;
    }

    /**
     * True when llm_config already has an HTTP endpoint.
     *
     * @param llm llm_config map
     * @return whether api_base is present at top level, client config, or extension
     */
    static boolean hasInlineEndpoint(Map<String, Object> llm) {
        if (llm == null || llm.isEmpty()) {
            return false;
        }
        if (!blank(str(llm.get("api_base"), str(llm.get("apiBase"), "")))) {
            return true;
        }
        Object mcRaw = llm.getOrDefault("model_client_config", llm.get("modelClientConfig"));
        if (mcRaw instanceof Map<?, ?> mc
                && !blank(str(mc.get("api_base"), str(mc.get("apiBase"), "")))) {
            return true;
        }
        Map<String, Object> extension = mapOf(llm.get("extension"));
        return !blank(str(extension.get("api_base"), str(extension.get("apiBase"), "")));
    }

    /**
     * Resolve the Studio model object from node configs.
     *
     * @param c node configs
     * @return model map; string {@code model} becomes {@code modelName}
     */
    static Map<String, Object> studioModelMap(Map<String, Object> c) {
        Object raw = studioModelRaw(c);
        if (raw instanceof String s && !s.isBlank()) {
            Map<String, Object> named = new LinkedHashMap<>();
            named.put("modelName", s.trim());
            return named;
        }
        return mapOf(raw);
    }

    private static Object studioModelRaw(Map<String, Object> c) {
        Object model = c.get("model");
        if (presentStudioModel(model)) {
            return model;
        }
        Object modelConfig = c.get("modelConfig");
        if (presentStudioModel(modelConfig)) {
            return modelConfig;
        }
        return mapOf(first(c, "llm", "llmConfig")).get("model");
    }

    private static boolean presentStudioModel(Object raw) {
        if (raw == null) {
            return false;
        }
        if (raw instanceof String s) {
            return !s.isBlank();
        }
        return !(raw instanceof Map<?, ?> m) || !m.isEmpty();
    }

    private static String studioModelName(Map<String, Object> c, Map<String, Object> model) {
        String fromModel = firstNonBlank(
                str(model.get("modelName"), ""),
                firstNonBlank(str(model.get("model_name"), ""), str(model.get("id"), "")));
        fromModel = firstNonBlank(fromModel, firstNonBlank(str(model.get("modelId"), ""), str(model.get("name"), "")));
        if (!blank(fromModel)) {
            return fromModel;
        }
        return str(first(c, "modelName", "model_name"), "");
    }

    private static void copyExtensionEndpoint(Map<String, Object> llm, Map<String, Object> extension) {
        if (extension.isEmpty()) {
            return;
        }
        llm.put("extension", extension);
        putIfPresent(llm, "api_base", firstNonBlank(
                str(extension.get("api_base"), ""), str(extension.get("apiBase"), "")));
        putIfPresent(llm, "api_key", firstNonBlank(
                str(extension.get("api_key"), ""), str(extension.get("apiKey"), "")));
    }

    private static void putIfPresent(Map<String, Object> dest, String key, String value) {
        if (!blank(value)) {
            dest.put(key, value);
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (!blank(a)) {
            return a;
        }
        return blank(b) ? "" : b;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static Optional<Object> firstNonNull(Map<String, Object> c, String... keys) {
        for (String k : keys) {
            if (c.containsKey(k) && c.get(k) != null) {
                return Optional.of(c.get(k));
            }
        }
        return Optional.empty();
    }

    /**
     * strategyName.
     *
     * @return result
     * @since 0.1.0
     */
    public String strategyName() {
        return strategyName;
    }

    /**
     * strategyProvider.
     *
     * @return result
     * @since 0.1.0
     */
    public String strategyProvider() {
        return strategyProvider;
    }

    /**
     * maxIteration.
     *
     * @return result
     * @since 0.1.0
     */
    public int maxIteration() {
        return maxIteration;
    }

    /**
     * streaming.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean streaming() {
        return streaming;
    }

    /**
     * withChatHistory.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean withChatHistory() {
        return withChatHistory;
    }

    /**
     * chatHistoryMaxTurn.
     *
     * @return result
     * @since 0.1.0
     */
    public int chatHistoryMaxTurn() {
        return chatHistoryMaxTurn;
    }

    /**
     * systemPrompt.
     *
     * @return result
     * @since 0.1.0
     */
    public String systemPrompt() {
        return systemPrompt;
    }

    /**
     * llmConfig used to build ReAct (may hold modelName only until session map merge).
     *
     * @return llm config map
     * @since 0.1.0
     */
    public Map<String, Object> llmConfig() {
        return llmConfig;
    }

    /**
     * plugins declared on the agent node.
     *
     * @return plugin config list
     * @since 0.1.0
     */
    public List<Map<String, Object>> plugins() {
        return plugins;
    }

    /**
     * Optional remote agent id from IR.
     *
     * @return agentId or empty
     */
    public String agentId() {
        return agentId;
    }

    /**
     * Optional remote agent url from IR.
     *
     * @return url or empty
     */
    public String url() {
        return url;
    }

    /**
     * Whether session {@code model_map} must fill api_base/api_key.
     *
     * @return true when llm identity was copied from Studio {@code configs.model}
     */
    public boolean requiresSessionModelMap() {
        return requiresSessionModelMap;
    }

    private static Object first(Map<String, Object> c, String a, String b) {
        if (c.containsKey(a) && c.get(a) != null) {
        return c.get(a);
    }
        return c.get(b);
    }

    private static String str(Object o, String def) {
        if (o == null) {
        return def;
    }
        String s = String.valueOf(o);
        return s.isBlank() ? def : s;
    }

    private static int intVal(Object o, int def) {
        if (o instanceof Number n) {
        return n.intValue();
    }
        if (o != null) {
            try {
                return Integer.parseInt(String.valueOf(o));
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    private static boolean boolVal(Object o, boolean def) {
        if (o instanceof Boolean b) {
        return b;
    }
        if (o != null) {
            return Boolean.parseBoolean(String.valueOf(o));
        }
        return def;
    }

    private static Map<String, Object> mapOf(Object raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> m) {
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
        }
        return out;
    }

    private static List<Map<String, Object>> listOfMaps(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(raw instanceof List<?> list)) {
            return out;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                out.add(mapOf(m));
            }
        }
        return out;
    }
}
