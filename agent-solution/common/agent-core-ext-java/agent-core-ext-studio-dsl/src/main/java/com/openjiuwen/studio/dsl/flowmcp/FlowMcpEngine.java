/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowmcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.tool.mcp.McpClient;
import com.openjiuwen.core.foundation.tool.mcp.McpClientFactory;
import com.openjiuwen.core.foundation.tool.mcp.McpClientProvider;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.core.foundation.tool.mcp.McpTool;
import com.openjiuwen.core.foundation.tool.mcp.McpToolCard;
import com.openjiuwen.core.foundation.tool.mcp.provider.SseMcpClientProvider;
import com.openjiuwen.core.foundation.tool.mcp.provider.StreamableHttpMcpClientProvider;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.auth.AuthHookApplicator;
import com.openjiuwen.studio.dsl.auth.AuthHookException;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;

import io.modelcontextprotocol.json.McpJsonDefaults;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.ServiceConfigurationError;
import java.util.concurrent.locks.ReentrantLock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * FlowMcp engine — strict 1:1 with Python {@code flow_mcp.FlowMcp}.
 *
 * <p>Uses core {@link McpClient} ({@code sse} / {@code streamable_http}) + {@link McpTool}. Tests inject a stub
 * {@link McpClient} via constructor or {@link com.openjiuwen.studio.dsl.exec.StudioEngineTestOverrides}.
 *
 * @since 2026-08-26
 */
public final class FlowMcpEngine {
    /**
     * USER_FIELDS.
     *
     * @since 0.1.0
     */
    public static final String USER_FIELDS = "userFields";

    /**
     * * * Python {@code JIUWEN_RUNTIME_KWARGS}.
     */
    public static final String JIUWEN_RUNTIME_KWARGS = "_jiuwen_runtime_kwargs";

    private static final String ERR_CODE = "errCode";
    private static final String ERR_MESSAGE = "errMessage";
    private static final String RESTFUL_DATA = "data";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Logger LOG = Logger.getLogger(FlowMcpEngine.class.getName());

    private final String nodeId;
    private final McpClient presetMcpClient;
    private Map<String, Object> conf = Map.of();
    private McpClient client;
    private List<McpToolParam> toolParams = List.of();
    private McpTool api;
    private boolean olderVersion;
    private Map<String, Object> headerParams = Map.of();
    private final ReentrantLock initLock = new ReentrantLock();

    /**
     * FlowMcpEngine.
     *
     * @param nodeId nodeId
     * @since 0.1.0
     */
    public FlowMcpEngine(String nodeId) {
        this(nodeId, null);
    }

    /**
     * Test constructor — preset MCP client (mirrors Python patch on SSEClientNew).
     *
     * @param nodeId nodeId
     * @param presetMcpClient presetMcpClient
     * @since 0.1.0
     */
    public FlowMcpEngine(String nodeId, McpClient presetMcpClient) {
        this.nodeId = nodeId == null ? "mcp" : nodeId;
        this.presetMcpClient = presetMcpClient;
    }

    /**
     * Python {@code init}.
     *
     * @param conf conf
     * @since 0.1.0
     */
    public void init(Map<String, Object> conf) {
        Map<String, Object> c = conf == null ? Map.of() : new LinkedHashMap<>(conf);
        validateConfigs(c);
        this.conf = c;
        this.olderVersion = isOlderVersion(c.get("arguments"));
        this.api = null;
        this.headerParams = Map.of();
        this.client = null;
        this.toolParams = List.of();
        createClient(c);
    }

    /**
     * isOlderVersion.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean isOlderVersion() {
        return olderVersion;
    }

    /**
     * client.
     *
     * @return result
     * @since 0.1.0
     */
    public McpClient client() {
        return client;
    }

    /**
     * api.
     *
     * @return result
     * @since 0.1.0
     */
    public McpTool api() {
        return api;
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

    @SuppressWarnings("unchecked")
    public Map<String, Object> invoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        if (client == null) {
            Map<String, Object> uf = new LinkedHashMap<>();
            uf.put("content", "not contain mcp api, not run");
            uf.put("isError", false);
            return Map.of(USER_FIELDS, uf);
        }

        if (api == null) {
            initLock.lock();
            try {
                if (api == null) {
                    initApi();
                }
            } finally {
                initLock.unlock();
            }
        }

        Map<String, Object> inputsData = userFieldsOf(inputs);
        Map<String, Object> apiInputs;
        if (!olderVersion) {
            apiInputs = formatApiInputs(inputsData);
        } else {
            apiInputs = new LinkedHashMap<>(inputsData);
        }

        apiInputs = applyRuntimeKwargs(apiInputs, session);

        try {
            Object result = api.invoke(apiInputs);
            Map<String, Object> apiOutputs = convertMcpResult(result);
            Map<String, Object> outputs = formatApiOutputs(apiOutputs);
            return Map.of(USER_FIELDS, outputs);
        } catch (AuthHookException e) {
            throw e;
        } catch (NodeExecutionException e) {
            throw e;
        } catch (Exception e) {
            throw createErrorResponse(e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> applyRuntimeKwargs(Map<String, Object> apiInputs, NodeSessionApi session) {
        Map<String, Object> jiuwenKwargs = new LinkedHashMap<>();
        Map<String, String> runtimeAuth = new LinkedHashMap<>(formatRuntimeAuth(session));
        applyMcpAuthHook(runtimeAuth);
        if (!runtimeAuth.isEmpty()) {
            jiuwenKwargs.put("runtime_auth", Map.of("headers", runtimeAuth));
        }
        Object runtimeContextHeader = getRuntimeContextHeader(session);
        if (runtimeContextHeader != null) {
            jiuwenKwargs.put("runtime_context", runtimeContextHeader);
        }
        if (headerParams != null && !headerParams.isEmpty()) {
            Map<String, Object> ra = (Map<String, Object>) jiuwenKwargs.computeIfAbsent("runtime_auth", k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("headers", new LinkedHashMap<String, Object>());
                return m;
            });
            Map<String, Object> headers =
                    (Map<String, Object>) ra.computeIfAbsent("headers", k -> new LinkedHashMap<>());
            headers.putAll(headerParams);
        }
        if (!jiuwenKwargs.isEmpty()) {
            Map<String, Object> merged = new LinkedHashMap<>(apiInputs);
            merged.put(JIUWEN_RUNTIME_KWARGS, jiuwenKwargs);
            return merged;
        }
        return apiInputs;
    }

    /**
     * Best-effort MCP auth hook (Python {@code mcpapi._validate_auth_hook_function}, IR
     * {@code plugin_dependency.hook_function.mcp_auth}).
     *
     * <p>Oracle parity (M25 / #406): {@code mcpapi.py:257-279} only {@code logger.error}s a failing
     * hook and returns, so the MCP call is still issued without the auth header. This engine has no
     * {@code exceptionEnable} knob (unlike {@link com.openjiuwen.studio.dsl.flowapi.FlowApiEngine},
     * where errIgnore gates the tolerance), so the failure is swallowed unconditionally here — the
     * hook call is kept inside its own try so it can never escape {@code invoke} through the
     * unprotected runtime-kwargs path.
     *
     * @param runtimeAuth mutable runtime auth headers the hook injects into
     */
    private void applyMcpAuthHook(Map<String, String> runtimeAuth) {
        try {
            AuthHookApplicator.applyMcpAuthIfNeeded(conf, runtimeAuth, new LinkedHashMap<>(), nodeId);
        } catch (AuthHookException e) {
            LOG.warning(() -> "mcp_auth hook failed; continuing without auth header (mcpapi.py parity): "
                    + e.getMessage());
        }
    }

    /**
     * Package-visible for parity tests — Python {@code _format_api_outputs}.
     *
     * @param outputs outputs
     * @return result
     * @since 0.1.0
     */

    @SuppressWarnings("unchecked")
    Map<String, Object> formatApiOutputs(Map<String, Object> outputs) {
        ensureMcpSuccess(outputs);
        Object outputData = outputs.get(RESTFUL_DATA);
        if (outputData == null) {
            return Map.of("content", List.of(), "isError", false);
        }
        if (outputData instanceof List<?> list) {
            return formatListContent(list);
        }
        // L1#9 / oracle: String data is not a valid CallToolResult payload → OUTPUTS_TYPE_ERROR.
        if (outputData instanceof String) {
            throw unexpectedOutputType(outputData);
        }
        if (outputData instanceof Map<?, ?> dict) {
            return formatMapContent(castMap(dict));
        }
        throw unexpectedOutputType(outputData);
    }

    private void ensureMcpSuccess(Map<String, Object> outputs) {
        Object errorCodeObj = outputs.getOrDefault(ERR_CODE, FlowMcpStatusCode.WORKFLOW_MCP_EXECUTE_ERROR_CODE);
        int errorCode = errorCodeObj instanceof Number n
                ? n.intValue()
                : FlowMcpStatusCode.WORKFLOW_MCP_EXECUTE_ERROR_CODE;
        if (errorCode == FlowMcpStatusCode.SUCCESS_CODE) {
            return;
        }
        Object errorMsg = outputs.getOrDefault(
                ERR_MESSAGE, "plugin execution error, and no error information is specified");
        if (errorCode < 105000 || errorCode > 105999) {
            errorMsg = "plugin flow execute inner failed, errCode="
                    + errorCode
                    + ", errMessage="
                    + (errorMsg == null ? "null" : errorMsg.getClass().getName());
            errorCode = FlowMcpStatusCode.WORKFLOW_API_EXECUTE_ERROR_CODE;
        }
        throw new NodeExecutionException(
                nodeId, "jiuwen.mcp", NodeCauseCode.NODE_INVOKE_FAILED, String.valueOf(errorMsg), errorCode);
    }

    private static Map<String, Object> formatListContent(List<?> list) {
        List<Object> responseData = new ArrayList<>();
        for (Object item : list) {
            responseData.add(modelDumpOrSelf(item));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("content", responseData);
        out.put("isError", false);
        return out;
    }

    private Map<String, Object> formatMapContent(Map<String, Object> asMap) {
        Map<String, Object> wrapped = wrapContentIfNeeded(asMap);
        if (!wrapped.isEmpty()) {
            return wrapped;
        }
        return asMap;
    }

    private NodeExecutionException unexpectedOutputType(Object outputData) {
        return FlowMcpErrors.of(
                nodeId,
                FlowMcpStatusCode.WORKFLOW_MCP_OUTPUTS_TYPE_ERROR,
                Map.of(
                        "msg",
                        "Expected list if 'content' field of CallToolResult is passed, "
                                + "or expected dict if 'structuredContent' field of CallToolResult is passed, "
                                + "got type: "
                                + (outputData == null ? "null" : outputData.getClass().getName())));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> wrapContentIfNeeded(Map<String, Object> asMap) {
        java.util.Set<Object> outputIds = collectOutputIds();
        if (!outputIds.contains("content") || asMap.containsKey("content")) {
            return Map.of();
        }
        try {
            Map<String, Object> wrapped = new LinkedHashMap<>();
            wrapped.put("type", "text");
            wrapped.put("text", MAPPER.writeValueAsString(asMap));
            return Map.of("content", List.of(wrapped), "isError", false);
        } catch (JsonProcessingException ignored) {
            // soft-fail like Python bare except
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private java.util.Set<Object> collectOutputIds() {
        Object userFields = conf.get("userFields");
        Object outputsCfg = userFields instanceof Map<?, ?> uf ? uf.get("outputs") : null;
        java.util.Set<Object> outputIds = new java.util.HashSet<>();
        if (!(outputsCfg instanceof List<?> outs)) {
            return outputIds;
        }
        for (Object o : outs) {
            if (o instanceof Map<?, ?> m && m.get("id") != null) {
                outputIds.add(m.get("id"));
            }
        }
        return outputIds;
    }

    /**
     * Package-visible for parity tests — Python {@code _format_api_inputs}.
     *
     * @param inputs inputs
     * @return result
     * @since 0.1.0
     */
    Map<String, Object> formatApiInputs(Map<String, Object> inputs) {
        Map<String, McpToolParam> byName = new LinkedHashMap<>();
        for (McpToolParam p : toolParams) {
            byName.put(p.name(), p);
        }
        Map<String, Object> apiInputs = new LinkedHashMap<>();
        Map<String, Object> headers = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : inputs.entrySet()) {
            String name = e.getKey();
            McpToolParam param = byName.get(name);
            if (param == null) {
                throw FlowMcpErrors.of(nodeId, FlowMcpStatusCode.WORKFLOW_MCP_INPUTS_ERROR, Map.of("param", name));
            }
            if (McpToolParam.METHOD_HEADERS.equals(param.method())) {
                headers.put(name, TypeTransform.transform(e.getValue(), param.type(), name));
            } else {
                apiInputs.put(name, TypeTransform.transform(e.getValue(), param.type(), name));
            }
        }
        this.headerParams = headers;
        return apiInputs;
    }

    private void initApi() {
        if (client == null) {
        return;
    }
        String toolName = str(conf.get("tool_name"));
        if (toolName.isBlank()) {
            toolName = str(conf.get("toolName"));
        }
        String serverName = str(conf.get("name"));
        try {
            ensureConnected();
            McpToolCard matchedCard;
            if (olderVersion) {
                matchedCard = fetchCardFromServer(toolName, serverName);
            } else {
                matchedCard = McpToolCard.builder()
                        .id(toolName.isBlank() ? "mcp-tool" : toolName)
                        .name(toolName)
                        .serverName(serverName)
                        .description(str(conf.get("description")))
                        .inputParams(buildInputParamsFromArguments())
                        .build();
            }
            this.api = new McpTool(client, matchedCard);
        } catch (NodeExecutionException e) {
            throw e;
        } catch (Exception e) {
            throw FlowMcpErrors.execute(nodeId, e.getClass().getSimpleName());
        }
    }

    private McpToolCard fetchCardFromServer(String toolName, String serverName) throws Exception {
        ensureConnected();
        List<Object> toolCards = client.listTools();
        for (Object card : toolCards) {
            if (card instanceof McpToolCard c && toolName.equals(c.getName())) {
                if (c.getId() == null || c.getId().isBlank()) {
                    c.setId(toolName);
                }
                return c;
            }
        }
        return McpToolCard.builder()
                .id(toolName.isBlank() ? "mcp-tool" : toolName)
                .name(toolName)
                .serverName(serverName)
                .description(str(conf.get("description")))
                .inputParams(null)
                .build();
    }

    private Map<String, Object> buildInputParamsFromArguments() {
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        for (McpToolParam param : toolParams) {
            if (McpToolParam.METHOD_HEADERS.equals(param.method())) {
                continue;
            }
            Map<String, Object> prop = new LinkedHashMap<>();
            prop.put("type", param.type());
            prop.put("description", param.description());
            prop.put("default", param.defaultValue());
            properties.put(param.name(), prop);
            if (param.required()) {
                required.add(param.name());
            }
        }
        properties.put(JIUWEN_RUNTIME_KWARGS, Map.of("type", "object"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("additionalProperties", true);
        if (!required.isEmpty()) {
            schema.put("required", required);
        }
        return schema;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> convertMcpResult(Object result) {
        Object callResult = result;
        if (result instanceof Map<?, ?> m) {
            if (m.containsKey("result")) {
                callResult = m.get("result");
            }
        }
        // Core McpClient.callTool returns CallToolResult.content already extracted to the
        // text string (0.1.16 AbstractHttpMcpClient.flattenToolTextContent / 0.1.17
        // McpBase.extractMcpToolResultContent) and McpTool.invoke wraps it as
        // {"result": <extracted>}; restore it to the standard text content part list so
        // formatApiOutputs maps userFields.content like oracle _format_api_outputs.
        if (callResult instanceof String text) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put(ERR_CODE, 0);
            out.put(ERR_MESSAGE, "success");
            out.put(RESTFUL_DATA, List.of(Map.of("type", "text", "text", text)));
            return out;
        }
        Object data;
        Object structured = reflectGet(callResult, "getStructuredContent", "structuredContent");
        if (structured != null) {
            data = structured;
        } else {
            Object content = reflectGet(callResult, "getContent", "content");
            data = content != null ? content : callResult;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(ERR_CODE, 0);
        out.put(ERR_MESSAGE, "success");
        out.put(RESTFUL_DATA, data);
        return out;
    }

    private NodeExecutionException createErrorResponse(Exception error) {
        String errorType = error.getClass().getSimpleName();
        // Python ExceptionGroup → "ExceptionGroup"; otherwise "Exception"
        if (error.getClass().getName().contains("ExceptionGroup")) {
            errorType = "ExceptionGroup";
        } else {
            errorType = "Exception";
        }
        return FlowMcpErrors.execute(nodeId, errorType);
    }

    private void createClient(Map<String, Object> conf) {
        String mcpType = str(conf.get("type"));
        if (!"sse".equals(mcpType) && !"streamable_http".equals(mcpType)) {
            return;
        }
        IrToMcpServerConfig.Converted converted = IrToMcpServerConfig.convert(conf);
        McpServerConfig config = converted.config();
        Map<String, String> headers = config.getAuthHeaders();
        if (headers != null) {
            Map<String, String> extended = IrToMcpServerConfig.extendHeaders(new LinkedHashMap<>(headers), conf);
            headers.clear();
            headers.putAll(extended);
        }
        this.toolParams = converted.toolParams();

        if (presetMcpClient != null) {
            this.client = new RuntimeAwareMcpClient(presetMcpClient, config, toolParams);
            return;
        }
        try {
            ensureMcpProvider(config.getClientType());
            McpClient raw = McpClientFactory.create(config);
            this.client = new RuntimeAwareMcpClient(raw, config, toolParams);
        } catch (UnsupportedOperationException e) {
            throw FlowMcpErrors.config(
                    nodeId,
                    FlowMcpStatusCode.WORKFLOW_MCP_UNSUPPORTED_TYPE_ERROR,
                    Map.of("mcp_type", config.getClientType()));
        }
    }

    /**
     * Ensure {@link McpClientFactory} has a provider for the MCP client type before
     * {@code create}. Core 0.1.17 executes graph nodes on {@code ForkJoinPool.commonPool()},
     * whose JDK 21 worker threads get the <em>system</em> class loader as TCCL; inside a
     * Spring Boot fat jar that loader cannot see the nested jar's {@code META-INF/services},
     * so the factory's static {@code ServiceLoader} scan freezes an empty registry (#443).
     * Two-step bootstrap:
     *
     * <ol>
     *   <li>touch the factory under this module's class loader so a not-yet-initialized
     *       registry is populated by the ServiceLoader scan (TCCL is restored afterwards);</li>
     *   <li>if the registry is already frozen empty (initialized earlier on a commonPool
     *       thread), register the built-in provider explicitly — same semantics as
     *       agent-runtime's {@code DefaultExternalSvcAdapterRegistrar}.</li>
     * </ol>
     *
     * @param mcpType MCP client type ({@code sse} / {@code streamable_http})
     */
    static void ensureMcpProvider(String mcpType) {
        if (mcpType == null || mcpType.isBlank()) {
            return;
        }
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        ClassLoader moduleLoader = FlowMcpEngine.class.getClassLoader();
        boolean known;
        try {
            Thread.currentThread().setContextClassLoader(moduleLoader);
            known = McpClientFactory.hasProvider(mcpType);
            primeMcpSdkDefaults();
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
        if (known) {
            return;
        }
        builtinProvider(mcpType).ifPresent(
                provider -> McpClientFactory.register(mcpType, provider));
    }

    /**
     * Prime the MCP SDK's lazily-loaded ServiceLoader defaults ({@code McpJsonMapperSupplier} /
     * {@code JsonSchemaValidatorSupplier}) under the module class loader. The SDK's
     * {@code McpServiceLoader.getDefault()} resolves via single-arg
     * {@code ServiceLoader.load} (TCCL) and caches the result on first success — a first
     * lookup on a commonPool thread (system class loader in a fat jar) throws
     * {@code ServiceConfigurationError: No McpJsonMapperSupplier available…} and the node
     * never reaches {@code tools/call} (#443 follow-up). Once cached, later lookups on any
     * thread return the cached instance. Best-effort: a failure here is left to surface on
     * the real call path with its own error context.
     */
    private static void primeMcpSdkDefaults() {
        try {
            McpJsonDefaults.getMapper();
            McpJsonDefaults.getSchemaValidator();
        } catch (ServiceConfigurationError | RuntimeException | LinkageError e) {
            LOG.log(Level.FINE, "MCP SDK defaults priming skipped: {0}", e.toString());
        }
    }

    private static Optional<McpClientProvider> builtinProvider(String mcpType) {
        if ("streamable_http".equals(mcpType)) {
            return Optional.of(new StreamableHttpMcpClientProvider());
        }
        if ("sse".equals(mcpType)) {
            return Optional.of(new SseMcpClientProvider());
        }
        return Optional.empty();
    }

    private void ensureConnected() throws Exception {
        if (client != null) {
        client.connect();
    }
    }

    private void validateConfigs(Map<String, Object> config) {
        String mcpType = str(config.get("type"));
        if (!List.of("sse", "streamable_http", "stdio").contains(mcpType)) {
            throw FlowMcpErrors.config(
                    nodeId, FlowMcpStatusCode.WORKFLOW_MCP_UNSUPPORTED_TYPE_ERROR, Map.of("mcp_type", mcpType));
        }
        if ("sse".equals(mcpType) || "streamable_http".equals(mcpType)) {
            boolean hasUrl =
                    config.containsKey("url") && config.get("url") != null && !str(config.get("url")).isBlank();
            boolean hasTool = (config.containsKey("tool_name") && config.get("tool_name") != null)
                    || (config.containsKey("toolName") && config.get("toolName") != null);
            if (!hasUrl || !hasTool) {
                throw FlowMcpErrors.config(
                        nodeId,
                        FlowMcpStatusCode.WORKFLOW_MCP_FIELD_EMPTY_TYPE_ERROR,
                        Map.of("field", "url or tool_name", "mcp_type", mcpType));
            }
        }
        // validate tool_params methods when present (Python _create_client)
        if ("sse".equals(mcpType) || "streamable_http".equals(mcpType)) {
            Object args = config.get("arguments");
            if (args instanceof List<?>) {
                IrToMcpServerConfig.paramDeserialization(args, true);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> formatRuntimeAuth(NodeSessionApi session) {
        Object allHeaders = getWorkflowParam(session, "runtime_auth_headers");
        if (!(allHeaders instanceof Map<?, ?> m)) {
            return Map.of();
        }
        String toolName = str(conf.get("tool_name"));
        if (toolName.isBlank()) {
            toolName = str(conf.get("toolName"));
        }
        Object forTool = m.get(toolName);
        if (!(forTool instanceof Map<?, ?>)) {
            forTool = m.get("default");
        }
        if (!(forTool instanceof Map<?, ?> headers)) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        headers.forEach((k, v) -> out.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        return out;
    }

    private Object getRuntimeContextHeader(NodeSessionApi session) {
        return getRuntimeContextHeaderOpt(session).orElse(null);
    }

    private Optional<Object> getRuntimeContextHeaderOpt(NodeSessionApi session) {
        if (session == null) {
        return Optional.empty();
    }
        return getWorkflowParamOpt(session, "api_config");
    }

    private static Object getWorkflowParam(NodeSessionApi session, String key) {
        return getWorkflowParamOpt(session, key).orElse(null);
    }

    private static Optional<Object> getWorkflowParamOpt(NodeSessionApi session, String key) {
        if (session == null) {
        return Optional.empty();
    }
        try {
            return Optional.ofNullable(session.getGlobalState(key));
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            return Optional.empty();
        }
    }

    /**
     * Python: {@code not conf.get("arguments")} — missing / empty list / null → older.
     *
     * @param arguments arguments
     * @return result
     * @since 0.1.0
     */
    private static boolean isOlderVersion(Object arguments) {
        if (arguments == null) {
        return true;
    }
        if (arguments instanceof List<?> list) {
            return list.isEmpty();
        }
        // non-list present (legacy thin Map) → treat as newer schema path with no tool_params
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> userFieldsOf(Map<String, Object> inputs) {
        if (inputs == null) {
            return new LinkedHashMap<>();
        }
        Object uf = inputs.get(USER_FIELDS);
        if (uf instanceof Map<?, ?> m) {
            return castMap(m);
        }
        return new LinkedHashMap<>(inputs);
    }

    private static Map<String, Object> castMap(Map<?, ?> source) {
        Map<String, Object> out = new LinkedHashMap<>();
        source.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private static Object modelDumpOrSelf(Object item) {
        return modelDumpOrSelfOpt(item).orElse(null);
    }

    private static Optional<Object> modelDumpOrSelfOpt(Object item) {
        if (item == null) {
        return Optional.empty();
    }
        Object dumped = reflectGet(item, "modelDump", null);
        if (dumped == null) {
            dumped = reflectInvoke(item, "model_dump");
        }
        return Optional.ofNullable(dumped != null ? dumped : item);
    }

    private static Object reflectGet(Object target, String getter, String field) {
        return reflectGetOpt(target, getter, field).orElse(null);
    }

    private static Optional<Object> reflectGetOpt(Object target, String getter, String field) {
        if (target == null) {
        return Optional.empty();
    }
        Object viaGetter = reflectInvoke(target, getter);
        if (viaGetter != null) {
            return Optional.ofNullable(viaGetter);
        }
        if (field != null && target instanceof Map<?, ?> m) {
            return Optional.ofNullable(m.get(field));
        }
        return Optional.empty();
    }

    private static Object reflectInvoke(Object target, String method) {
        return reflectInvokeOpt(target, method).orElse(null);
    }

    private static Optional<Object> reflectInvokeOpt(Object target, String method) {
        try {
            Method m = target.getClass().getMethod(method);
            return Optional.ofNullable(m.invoke(target));
        } catch (ReflectiveOperationException e) {
            return Optional.empty();
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
