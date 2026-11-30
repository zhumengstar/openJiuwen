/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowagent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.context.schema.ContextEngineConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.session.stream.StreamWriterManager;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.studio.dsl.contract.ToolRegistry;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.util.StudioModelConfigs;
import com.openjiuwen.studio.dsl.util.StudioSessionModelMaps;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * FlowAgent engine — strict 1:1 with Python {@code flow_agent.FlowAgent}.
 *
 * <p>Composes core {@link ReActAgent}; tests inject {@link ReactBridge} via constructor or
 * {@link com.openjiuwen.studio.dsl.exec.StudioEngineTestOverrides}.
 *
 * @since 2026-08-26
 */
public final class FlowAgentEngine {
    /**
     * USER_FIELDS.
     *
     * @since 0.1.0
     */
    public static final String USER_FIELDS = "userFields";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String nodeId;
    private FlowAgentConfig config;
    private final List<Tool> tools = new ArrayList<>();
    private ToolRegistry studioToolRegistry;
    private final ReactBridge presetBridge;
    private ReactBridge bridge;
    private ReActAgent reactAgent;
    private volatile boolean initialized;
    private final Object initLock = new Object();

    /**
     * FlowAgentEngine.
     *
     * @param nodeId nodeId
     * @since 0.1.0
     */
    public FlowAgentEngine(String nodeId) {
        this.nodeId = nodeId == null ? "agent" : nodeId;
        this.presetBridge = null;
    }

    /**
     * FlowAgentEngine.
     *
     * @param nodeId nodeId
     * @param config config
     * @param bridge bridge
     * @since 0.1.0
     */
    public FlowAgentEngine(String nodeId, FlowAgentConfig config, ReactBridge bridge) {
        this.nodeId = nodeId;
        this.config = config;
        config.validate(nodeId);
        this.presetBridge = bridge;
        this.bridge = bridge;
        this.initialized = false;
    }

    /**
     * Python {@code init} via conf map (IR node configs).
     *
     * @param conf conf
     * @since 0.1.0
     */
    public void init(Map<String, Object> conf) {
        this.config = FlowAgentConfig.from(nodeId, conf);
        this.initialized = false;
        this.bridge = presetBridge;
        this.reactAgent = null;
        this.tools.clear();
    }

    /**
     * setStudioToolRegistry.
     *
     * @param registry registry
     * @since 0.1.0
     */
    public void setStudioToolRegistry(ToolRegistry registry) {
        this.studioToolRegistry = registry;
    }

    /**
     * Python {@code add_tool}.
     *
     * @param tool tool
     * @return result
     * @since 0.1.0
     */
    public FlowAgentEngine addTool(Tool tool) {
        if (tool != null) {
        tools.add(tool);
    }
        return this;
    }

    /**
     * Python {@code add_tools}.
     *
     * @param more more
     * @return result
     * @since 0.1.0
     */
    public FlowAgentEngine addTools(List<Tool> more) {
        if (more != null) {
        tools.addAll(more);
    }
        return this;
    }

    /**
     * tools.
     *
     * @return result
     * @since 0.1.0
     */
    public List<Tool> tools() {
        return List.copyOf(tools);
    }

    /**
     * config.
     *
     * @return result
     * @since 0.1.0
     */
    public FlowAgentConfig config() {
        return config;
    }

    /**
     * isInitialized.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean isInitialized() {
        return initialized;
    }

    /**
     * Python {@code invoke}.
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return result
     * @since 0.1.0
     */
    public Map<String, Object> invoke(
            Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        ensureInitialized(session);
        try {
            Map<String, Object> mapped = mapInputsToQuery(inputs);
            Map<String, Object> result = bridge != null
                    ? bridge.invoke(mapped)
                    : asMap(reactAgent.invoke(mapped, toAgentSession(session).orElse(null)));

            return formatInvokeOutput(result);
        } catch (InterruptedException e) {
            // 不调用 Thread.interrupt()——以扁平错误上报（与 oracle 路径一致）。
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("output", "Error in FlowAgent execution: " + e.getMessage());
            err.put("result_type", "error");
            return err;
        } catch (RuntimeException | IOException e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("output", "Error in FlowAgent execution: " + e.getMessage());
            err.put("result_type", "error");
            // L1#8 / oracle: flat error map — do not wrap via formatInvokeOutput/userFields.
            return err;
        }
    }

    /**
     * Python {@code stream}.
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return result
     * @since 0.1.0
     */
    public Iterator<Object> stream(
            Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        ensureInitialized(session);
        try {
            Map<String, Object> mapped = mapInputsToQuery(inputs);
            if (bridge != null) {
                return bridge.stream(mapped);
            }
            return reactAgent.stream(mapped, toAgentSession(session).orElse(null), List.of(StreamMode.OUTPUT));
        } catch (RuntimeException | IOException | InterruptedException e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("type", "error");
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("output", "Error in FlowAgent streaming: " + e.getMessage());
            payload.put("result_type", "error");
            err.put("payload", payload);
            return List.<Object>of(err).iterator();
        }
    }

    /**
     * Python {@code collect} — aggregate last chunk then invoke.
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return result
     * @since 0.1.0
     */
    public Map<String, Object> collect(
            Object inputs, NodeSessionApi session, ModelContext context) {
        ensureInitialized(session);
        try {
            Object finalInputs = inputs;
            if (inputs instanceof Iterable<?> it) {
                Object last = null;
                int count = 0;
                for (Object chunk : it) {
                    last = chunk;
                    count++;
                }
                finalInputs = count == 1 ? last : last;
            }
            Map<String, Object> mapped = mapInputsToQuery(asMap(finalInputs));
            Object result = bridge != null
                    ? bridge.invoke(mapped)
                    : reactAgent.invoke(mapped, toAgentSession(session).orElse(null));

            return asMap(result);
        } catch (RuntimeException | IOException | InterruptedException e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("output", "Error in FlowAgent collect: " + e.getMessage());
            err.put("result_type", "error");
            return err;
        }
    }

    /**
     * Resolve session {@code model_map} then build ReAct or attach the test bridge.
     *
     * @param session node session (nullable)
     * @throws NodeExecutionException when config or model mapping is invalid
     */
    void ensureInitialized(NodeSessionApi session) {
        if (initialized) {
            return;
        }
        synchronized (initLock) {
            if (initialized) {
                return;
            }
            if (config == null) {
                config = FlowAgentConfig.from(nodeId, Map.of());
            }
            mergeSessionModelMap(session);
            config.validate(nodeId);
            if (presetBridge != null) {
                this.bridge = presetBridge;
                tools.addAll(FlowAgentToolLoader.loadToolsFromPlugins(config.plugins(), studioToolRegistry));
                initialized = true;
                return;
            }
            createReactAgent();
            tools.addAll(FlowAgentToolLoader.loadToolsFromPlugins(config.plugins(), studioToolRegistry));
            registerTools();
            reactAgent.registerRail(new ToolCallLimitRail(config.maxIteration()));
            initialized = true;
        }
    }

    /**
     * Fill api_base / api_key from session {@code model_map} when the llm block names a model
     * but has no inline endpoint. Covers both Studio {@code configs.model} and exported
     * {@code llm_config.model_name}. Missing {@code modelName} falls back to a single
     * {@code model_map} entry.
     *
     * @param session node session
     * @throws NodeExecutionException when mapping is missing or incomplete
     */
    void mergeSessionModelMap(NodeSessionApi session) {
        if (!config.requiresSessionModelMap()) {
            return;
        }
        Map<String, Object> llm = config.llmConfig();
        if (llm == null || llm.isEmpty() || FlowAgentConfig.hasInlineEndpoint(llm)) {
            return;
        }
        Map<String, Object> modelMap = StudioSessionModelMaps.resolveModelMap(session);
        String modelName = str(llm.get("model_name"), str(llm.get("modelName"), ""));
        if (modelName.isBlank()) {
            modelName = singleModelMapKey(modelMap);
        }
        if (modelName.isBlank()) {
            throw new NodeExecutionException(
                    nodeId,
                    FlowAgentConfig.JIUWEN_AGENT_TYPE,
                    NodeCauseCode.NODE_CONFIG_INVALID,
                    "model_map is required to resolve Studio agent model (missing modelName)");
        }
        String modelType = str(llm.get("modelType"), str(llm.get("model_provider"),
                str(llm.get("modelProvider"), "")));
        ModelClientConfig client = StudioModelConfigs.resolveClient(
                modelName,
                modelType,
                extensionOf(llm),
                modelMap,
                msg -> new NodeExecutionException(
                        nodeId, FlowAgentConfig.JIUWEN_AGENT_TYPE, NodeCauseCode.NODE_CONFIG_INVALID, msg));
        applyResolvedClient(llm, client);
        llm.put("model_name", modelName);
    }

    /**
     * Studio {@code configs.model.extension} copied onto llm_config.
     *
     * @param llm llm_config
     * @return extension map, empty when absent
     */
    private static Map<String, Object> extensionOf(Map<String, Object> llm) {
        Object raw = llm.get("extension");
        if (!(raw instanceof Map<?, ?> m)) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    /**
     * When IR omitted {@code modelName}, use the sole {@code model_map} entry.
     *
     * @param modelMap session model_map
     * @return the single key or empty
     */
    private static String singleModelMapKey(Map<String, Object> modelMap) {
        if (modelMap == null || modelMap.size() != 1) {
            return "";
        }
        return str(modelMap.keySet().iterator().next(), "");
    }

    /**
     * Write resolved client fields onto the mutable llm_config map.
     *
     * @param llm llm_config
     * @param client resolved client
     */
    private static void applyResolvedClient(Map<String, Object> llm, ModelClientConfig client) {
        llm.put("api_key", client.getApiKey());
        llm.put("api_base", client.getApiBase());
        if (str(llm.get("model_provider"), "").isBlank()) {
            llm.put("model_provider", client.getClientProvider());
        }
        // ReActAgent.getLlm() requires modelClientConfig; flat api_* alone is not enough.
        if (!(llm.get("model_client_config") instanceof Map<?, ?>)
                && !(llm.get("modelClientConfig") instanceof Map<?, ?>)) {
            llm.put("model_client_config", modelClientConfigMap(client));
        }
    }

    /**
     * Persist a resolved {@link ModelClientConfig} as the IR-shaped nested map ReAct expects.
     *
     * @param client resolved client
     * @return model_client_config map
     */
    private static Map<String, Object> modelClientConfigMap(ModelClientConfig client) {
        Map<String, Object> mc = new LinkedHashMap<>();
        mc.put("client_provider", client.getClientProvider());
        mc.put("api_key", client.getApiKey());
        mc.put("api_base", client.getApiBase());
        return mc;
    }

    /**
     * True when llm_config already has an HTTP endpoint (inline ReAct path).
     *
     * @param llm llm_config
     * @return whether api_base is present
     */
    static boolean hasInlineEndpoint(Map<String, Object> llm) {
        return FlowAgentConfig.hasInlineEndpoint(llm);
    }

    private void createReactAgent() {
        ReActAgentConfig reactConfig = buildReactConfig();
        this.reactAgent = new ReActAgent(AgentCard.builder()
                .id("flow_agent_workflow")
                .name("FlowAgent Workflow Component")
                .description("FlowAgent for workflow execution with plugin tools")
                .build());
        this.reactAgent.configure(reactConfig);
    }

    private ReActAgentConfig buildReactConfig() {
        Map<String, Object> modelCfg = config.llmConfig();
        Optional<ModelClientConfig> modelClient = resolveModelClient(modelCfg);
        Optional<ModelRequestConfig> modelRequestConfig = resolveModelRequestConfig(modelCfg);
        int window = config.chatHistoryMaxTurn() > 0 ? config.chatHistoryMaxTurn() : 10;
        ContextEngineConfig contextEngineConfig = ContextEngineConfig.builder()
                .maxContextMessageNum(200)
                .defaultWindowRoundNum(window)
                .build();
        String apiKey = str(modelCfg.get("api_key"), str(modelCfg.get("apiKey"), ""));
        String apiBase = str(modelCfg.get("api_base"), str(modelCfg.get("apiBase"), ""));
        if (modelClient.isPresent()) {
            ModelClientConfig client = modelClient.get();
            if (apiKey.isBlank()) {
                apiKey = str(client.getApiKey(), "");
            }
            if (apiBase.isBlank()) {
                apiBase = str(client.getApiBase(), "");
            }
        }
        return ReActAgentConfig.builder()
                .modelName(str(modelCfg.get("model_name"), str(modelCfg.get("modelName"), "")))
                .modelProvider(str(modelCfg.get("model_provider"), str(modelCfg.get("modelProvider"), "openai")))
                .apiKey(apiKey)
                .apiBase(apiBase)
                .maxIterations(config.maxIteration() + 1)
                .promptTemplate(buildPromptTemplate())
                .modelClientConfig(modelClient.orElse(null))
                .modelConfigObj(modelRequestConfig.orElse(null))
                .contextEngineConfig(contextEngineConfig)
                .build();
    }

    /**
     * Resolve nested or flat Studio model credentials into a client config.
     *
     * @param modelCfg llm_config
     * @return client when endpoint/key present
     */
    private static Optional<ModelClientConfig> resolveModelClient(Map<String, Object> modelCfg) {
        Object mcRaw = modelCfg.getOrDefault("model_client_config", modelCfg.get("modelClientConfig"));
        if (mcRaw instanceof Map<?, ?> mc) {
            return Optional.of(buildModelClientConfig(mc));
        }
        // Studio model_map / local extension only fill flat api_key+api_base; core ReActAgent
        // refuses to build Model without modelClientConfig (0 HTTP, swallowed as empty End).
        return modelClientFromFlatLlm(modelCfg);
    }

    /**
     * Resolve nested request_config or flat model_name into {@link ModelRequestConfig}.
     *
     * @param modelCfg llm_config
     * @return request config when a model name is present
     */
    private Optional<ModelRequestConfig> resolveModelRequestConfig(Map<String, Object> modelCfg) {
        Object rcRaw = modelCfg.getOrDefault("request_config", modelCfg.get("requestConfig"));
        if (rcRaw instanceof Map<?, ?> rc) {
            ModelRequestConfig cfg = ModelRequestConfig.builder()
                    .modelName(str(rc.get("model_name"), str(rc.get("modelName"), "")))
                    .temperature((double) num(rc.get("temperature"), 0.7))
                    .topP((double) num(rc.get("top_p"), num(rc.get("topP"), 1.0)))
                    .build();
            applyStreamingFlag(cfg);
            return Optional.of(cfg);
        }
        String modelName = str(modelCfg.get("model_name"), str(modelCfg.get("modelName"), ""));
        if (modelName.isBlank()) {
            return Optional.empty();
        }
        ModelRequestConfig cfg =
                ModelRequestConfig.builder().modelName(modelName).temperature(0.7).topP(1.0).build();
        applyStreamingFlag(cfg);
        return Optional.of(cfg);
    }

    private void applyStreamingFlag(ModelRequestConfig modelRequestConfig) {
        if (config.streaming()) {
            modelRequestConfig.getExtraFields().put("stream", true);
        }
    }

    private List<Map<String, String>> buildPromptTemplate() {
        List<Map<String, String>> promptTemplate = new ArrayList<>();
        if (config.systemPrompt() != null && !config.systemPrompt().isBlank()) {
            promptTemplate.add(Map.of("role", "system", "content", config.systemPrompt()));
        }
        return promptTemplate;
    }

    /**
     * Build {@link ModelClientConfig} from flat llm_config credentials when nested map is absent.
     *
     * @param modelCfg llm_config
     * @return client when endpoint/key present
     */
    private static Optional<ModelClientConfig> modelClientFromFlatLlm(Map<String, Object> modelCfg) {
        if (modelCfg == null || !FlowAgentConfig.hasInlineEndpoint(modelCfg)) {
            return Optional.empty();
        }
        String apiKey = str(modelCfg.get("api_key"), str(modelCfg.get("apiKey"), ""));
        String apiBase = str(modelCfg.get("api_base"), str(modelCfg.get("apiBase"), ""));
        if (apiKey.isBlank() || apiBase.isBlank()) {
            return Optional.empty();
        }
        String provider =
                str(modelCfg.get("model_provider"), str(modelCfg.get("modelProvider"),
                        str(modelCfg.get("modelType"), "openai")));
        return Optional.of(ModelClientConfig.builder()
                .clientProvider(provider)
                .apiKey(apiKey)
                .apiBase(apiBase)
                .build());
    }

    /**
     * Build the model client config from a resolved {@code model_client_config} /
     * {@code modelClientConfig} map, including {@code custom_headers} request headers.
     *
     * @param mc resolved model client config map
     * @return client config
     */
    private static ModelClientConfig buildModelClientConfig(Map<?, ?> mc) {
        Map<String, String> customHeaders = new LinkedHashMap<>();
        Object headersRaw = mc.get("custom_headers");
        if (headersRaw instanceof Map<?, ?> headers) {
            headers.forEach((k, v) -> {
                if (k != null && v != null && !String.valueOf(v).isBlank()) {
                    customHeaders.put(String.valueOf(k), String.valueOf(v));
                }
            });
        }
        ModelClientConfig.Builder b =
                ModelClientConfig.builder()
                        .clientProvider(str(mc.get("client_provider"), str(mc.get("clientProvider"), "openai")))
                        .apiKey(str(mc.get("api_key"), str(mc.get("apiKey"), "")))
                        .apiBase(str(mc.get("api_base"), str(mc.get("apiBase"), "")))
                        .timeout(num(mc.get("timeout"), 60f));
        if (!customHeaders.isEmpty()) {
            b.headers(customHeaders);
        }
        return b.build();
    }

    private void registerTools() {
        if (tools.isEmpty() || reactAgent == null) {
        return;
    }
        for (Tool tool : tools) {
            try {
                ToolCard card = tool.getCard();
                if (card != null) {
                    reactAgent.getAbilityManager().add(card);
                }
                try {
                    Runner.resourceMgr().addTool(tool, null);
                } catch (NullPointerException | ClassCastException
                    | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
                    // soft-fail like Python
                }
                        } catch (IllegalStateException | ClassCastException
                    | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
                // soft-fail
            }
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> mapInputsToQuery(Object inputs) {
        Map<String, Object> map = asMap(inputs);
        // Prefer userFields if present (Studio IR envelope)
        if (map.containsKey(USER_FIELDS) && map.get(USER_FIELDS) instanceof Map<?, ?>) {
            map = asMap(map.get(USER_FIELDS));
        }
        if (!map.containsKey("query") && !map.isEmpty()) {
            Object first = map.values().iterator().next();
            return Map.of("query", first == null ? "" : first);
        }
        if (map.isEmpty()) {
            return Map.of("query", "");
        }
        return map;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> formatInvokeOutput(Map<String, Object> result) {
        Object output = result == null ? Map.of() : result.getOrDefault("output", Map.of());
        if (output instanceof String s) {
            Object parsed = tryLiteralEval(s);
            if (parsed != null) {
                output = parsed;
            }
        }
        Object userOutput;
        if (output instanceof String) {
            userOutput = output;
        } else if (output instanceof Map<?, ?> om) {
            Object data = om.get("data");
            if (data instanceof Map<?, ?> dm) {
                Object nestedResult = dm.get("result");
                userOutput = nestedResult == null ? "" : nestedResult;
            } else {
                userOutput = "";
            }
        } else {
            userOutput = output == null ? "" : output;
        }
        String resultType =
                result == null ? "answer" : String.valueOf(result.getOrDefault("result_type", "answer"));
        Map<String, Object> uf = new LinkedHashMap<>();
        uf.put("output", userOutput);
        // Studio export Aggregate/End bind ${….userFields.raw_output} (same as LLMComponent).
        uf.put("raw_output", userOutput);
        uf.put("result", userOutput);
        uf.put("result_type", resultType);
        return Map.of(USER_FIELDS, uf);
    }

    private static Object tryLiteralEval(String s) {
        return tryLiteralEvalOpt(s).orElse(null);
    }

    private static Optional<Object> tryLiteralEvalOpt(String s) {
        String t = s == null ? "" : s.trim();
        if (!(t.startsWith("{") || t.startsWith("["))) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(MAPPER.readValue(t, new TypeReference<Object>() {}));
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    /**
     * Narrows a workflow node session to the agent-session surface {@link ReActAgent} consumes
     * (core 0.1.17 shape). Mirrors the core {@code ReActAgentCompExecutable#toAgentSession}
     * adapter: sessions already exposing the agent surface pass through, others wrap.
     *
     * @param session node session, may be null
     * @return agent session view, empty when the input is null
     * @since 0.1.2
     */
    private static Optional<AgentSessionApi> toAgentSession(NodeSessionApi session) {
        if (session == null) {
            return Optional.empty();
        }
        if (session instanceof AgentSessionApi agentSessionApi) {
            return Optional.of(agentSessionApi);
        }
        return Optional.of(new NodeSessionApiAdapter(session));
    }

    /**
     * Wraps a {@link NodeSessionApi} as the {@link AgentSessionApi} the ReactAgent expects.
     */
    private static final class NodeSessionApiAdapter implements AgentSessionApi {
        private final NodeSessionApi delegate;

        private NodeSessionApiAdapter(NodeSessionApi delegate) {
            this.delegate = delegate;
        }

        @Override
        public String getSessionId() {
            return delegate.getSessionId();
        }

        @Override
        public Object getState(String key) {
            return delegate.getState(key);
        }

        @Override
        public void updateState(Map<String, Object> data) {
            delegate.updateState(data);
        }

        @Override
        public void writeStream(Object data) {
            delegate.writeStream(data);
        }

        @Override
        public Iterator<Object> streamIterator() {
            StreamWriterManager mgr = delegate.streamWriterManager();
            if (mgr != null) {
                return mgr.streamIterator();
            }
            return List.<Object>of().iterator();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return new LinkedHashMap<>();
    }

    private static String str(Object o, String def) {
        if (o == null) {
        return def;
    }
        String s = String.valueOf(o);
        return s.isBlank() ? def : s;
    }

    private static float num(Object o, double def) {
        if (o instanceof Number n) {
        return n.floatValue();
    }
        if (o != null) {
            try {
                return Float.parseFloat(String.valueOf(o));
            } catch (NumberFormatException ignored) {
                return (float) def;
            }
        }
        return (float) def;
    }

    /**
     * * * Test / host stub for ReAct invoke+stream (mirrors patching ReActAgent).
     */
    public interface ReactBridge {
        /**
         * invoke.
         *
         * @param mappedInputs mappedInputs
         * @return result
         * @throws IOException IOException
         * @throws InterruptedException InterruptedException
         * @since 0.1.0
         */
        Map<String, Object> invoke(Map<String, Object> mappedInputs) throws IOException, InterruptedException;

        /**
         * stream.
         *
         * @param mappedInputs mappedInputs
         * @return result
         * @throws IOException IOException
         * @throws InterruptedException InterruptedException
         * @since 0.1.0
         */
        Iterator<Object> stream(Map<String, Object> mappedInputs) throws IOException, InterruptedException;
    }
}
