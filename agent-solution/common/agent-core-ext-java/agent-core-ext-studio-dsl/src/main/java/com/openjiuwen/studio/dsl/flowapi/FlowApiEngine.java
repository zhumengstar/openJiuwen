/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.graph.pregel.GraphInterrupt;
import com.openjiuwen.core.session.interaction.WorkflowInteraction;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.studio.dsl.auth.AuthHookApplicator;
import com.openjiuwen.studio.dsl.auth.AuthHookException;
import com.openjiuwen.studio.dsl.contract.ToolRegistry;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.util.OutboundUrlSafety;
import com.openjiuwen.studio.dsl.util.TemplateRenderer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.function.Function;

/**
 * Strict 1:1 of Python {@code flow_api.FlowApi}.
 *
 * <p>Backend resolution: {@code mockResponse} → ToolRegistry({@code apiId}) → IR HTTP ({@code url}).
 * Tests inject {@link TestBridge} via constructor or {@link com.openjiuwen.studio.dsl.exec.StudioEngineTestOverrides}.
 *
 * @since 2026-08-26
 */
public final class FlowApiEngine {
    /**
     * USER_FIELDS.
     *
     * @since 0.1.0
     */
    public static final String USER_FIELDS = "userFields";

    /**
     * EXCEPTION_ENABLE.
     *
     * @since 0.1.0
     */
    public static final String EXCEPTION_ENABLE = "exceptionEnable";

    /**
     * EXCEPTION_SUPPRESSION.
     *
     * @since 0.1.0
     */
    public static final String EXCEPTION_SUPPRESSION = "exceptionSuppression";

    /**
     * OLD_IR_PLUGIN_RESPONSE.
     *
     * @since 0.1.0
     */
    public static final String OLD_IR_PLUGIN_RESPONSE = "raw_output";

    /**
     * PLUGIN_PARAM_MISS.
     *
     * @since 0.1.0
     */
    public static final String PLUGIN_PARAM_MISS = "plugin_param_miss";

    /**
     * PLUGIN_CALL_CONFIRM.
     *
     * @since 0.1.0
     */
    public static final String PLUGIN_CALL_CONFIRM = "plugin_call_confirm";

    /**
     * Python {@code flow_api.get_auth_token} parity placeholder when IR requires USER-scope
     * {@code X-Auth-Token}. Production hosts must inject a real token via session workflow param
     * {@code runtime_auth_headers} before invoke (see README).
     */
    public static final String PYTHON_PARITY_AUTH_TOKEN_PLACEHOLDER = "defaultUser|0";

    /**
     * Seconds-level env override, mirroring Python {@code PLUGIN_REQUEST_TIMEOUT_KEY}.
     */
    static final String TIMEOUT_ENV_KEY = "STUDIO_DSL_API_REQUEST_TIMEOUT";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    /**
     * Oracle {@code REQUEST_TIME_OUT = 50} (seconds) — FlowApi HTTP timeout default in milliseconds.
     */
    private static final long DEFAULT_HTTP_TIMEOUT_MS = 50_000L;

    private final String nodeId;
    private final TestBridge presetBridge;
    private Map<String, Object> conf = Map.of();
    private boolean enableValidate;
    private boolean enableConfirm;
    private boolean streaming;
    private String apiId = "";
    private String apiName = "";
    private List<FlowApiParam> params = List.of();
    private List<FlowApiParam> response = List.of();
    private Map<String, Object> userFieldsConf = Map.of();
    private ToolRegistry toolRegistry;
    private Object mockResponse;
    private WorkflowMetadata metadata = WorkflowMetadata.EMPTY;

    /**
     * Cached finish-frame userFields (Python {@code _final_stream_output}) for
     * {@link #getStreamOutput()} writeback after STREAM.
     */
    private volatile Map<String, Object> finalStreamOutput;

    /**
     * FlowApiEngine.
     *
     * @param nodeId nodeId
     * @since 0.1.0
     */
    public FlowApiEngine(String nodeId) {
        this(nodeId, null);
    }

    /**
     * FlowApiEngine.
     *
     * @param nodeId nodeId
     * @param bridge bridge
     * @since 0.1.0
     */
    public FlowApiEngine(String nodeId, TestBridge bridge) {
        this.nodeId = nodeId == null ? "plugin" : nodeId;
        this.presetBridge = bridge;
    }

    /**
     * setToolRegistry.
     *
     * @param toolRegistry toolRegistry
     * @since 0.1.0
     */
    public void setToolRegistry(ToolRegistry toolRegistry) {
        this.toolRegistry = toolRegistry;
    }

    /**
     * Python {@code init} / {@code _init_from_conf}.
     *
     * @param conf conf
     * @since 0.1.0
     */

    @SuppressWarnings("unchecked")
    public void init(Map<String, Object> conf) {
        Map<String, Object> c = conf == null ? Map.of() : new LinkedHashMap<>(conf);
        this.conf = c;
        this.enableValidate = bool(c.get("needValidate"));
        this.enableConfirm = bool(c.get("needConfirm"));
        this.streaming = bool(c.get("streaming"));
        Object uf = c.get(USER_FIELDS);
        if (uf instanceof Map<?, ?> m) {
            Map<String, Object> copy = new LinkedHashMap<>();
            m.forEach((k, v) -> copy.put(String.valueOf(k), v));
            this.userFieldsConf = copy;
        } else {
            this.userFieldsConf = Map.of();
        }
        this.metadata = WorkflowMetadata.fromConf(c, nodeId);
        this.mockResponse = c.get("mockResponse");
        this.params = parseParams(c);
        this.response = parseResponse(c);
        this.apiName = firstNonBlank(str(c.get("name")), str(c.get("plugin_name")), nodeId);

        promoteRequestInfoHttpFields();
        Object idObj = c.get("apiId");
        if (idObj == null || str(idObj).isBlank()) {
            idObj = c.get("api_id");
        }
        if (idObj == null || str(idObj).isBlank()) {
            this.apiId = str(c.get("id"));
        } else {
            this.apiId = str(idObj);
        }
        rejectUnknownApiIdWithoutUrl();
    }

    /**
     * Fail-fast only when an explicit registry {@code apiId} misses and IR has no HTTP url.
     *
     * <p>Studio export always has {@code configs.id} (plugin UUID). Python only looks up the
     * registry when {@code apiId} is set; {@code id} alone builds HTTP from IR.
     */
    private void rejectUnknownApiIdWithoutUrl() {
        if (mockResponse != null || presetBridge != null) {
            return;
        }
        if (hasInlineHttpUrl()) {
            return;
        }
        String registryId = explicitRegistryApiId();
        if (registryId.isBlank() || lookupRegisteredTool().isPresent()) {
            return;
        }
        throw FlowApiErrors.of(
                nodeId,
                FlowApiStatusCode.WORKFLOW_API_INIT_ERROR,
                "cannot find apiId[" + registryId + "] and no IR url");
    }

    /**
     * apiId.
     *
     * @return result
     * @since 0.1.0
     */
    public String apiId() {
        return apiId;
    }

    /**
     * params.
     *
     * @return result
     * @since 0.1.0
     */
    public List<FlowApiParam> params() {
        return params;
    }

    /**
     * response.
     *
     * @return result
     * @since 0.1.0
     */
    public List<FlowApiParam> response() {
        return response;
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
        try {
            boolean validated = bool(inputs == null ? null : inputs.get("validated"));
            boolean confirmed = bool(inputs == null ? null : inputs.get("confirmed"));
            Map<String, Object> inputsData = userFieldsOf(inputs);

            Map<String, Object> formattedInputs = formatApiInputs(
                    inputsData,
                    session,
                    enableValidate && !validated,
                    enableConfirm && !confirmed);

            Map<String, String> headers = assembleOutboundHeaders(session);

            Map<String, Object> apiOutputs = ainvokeBackend(formattedInputs, headers);
            Map<String, Object> formatted = projectHttpBodyOntoOutputs(formatApiOutputs(apiOutputs));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put(USER_FIELDS, formatted);
            return out;
        } catch (AuthHookException e) {
            // Tolerated hook failures are already degraded (unauthenticated request + WARN) inside
            // AuthHookApplicator; an exception reaching here must keep its cause-specific message
            // instead of being masked as a generic WORKFLOW_API_EXECUTE_ERROR below.
            throw e;
        } catch (NodeExecutionException e) {
            if (errIgnore()) {
                return Map.of(USER_FIELDS, loadJson(conf.get(EXCEPTION_SUPPRESSION)));
            }
            throw e;
        } catch (Exception e) {
            // Component boundary (Python except Exception): map to WORKFLOW_API_EXECUTE_ERROR.
            if (errIgnore()) {
                return Map.of(USER_FIELDS, loadJson(conf.get(EXCEPTION_SUPPRESSION)));
            }
            throw wrapExecuteError(e);
        }
    }

    /**
     * * Python {@code stream} — yields userFields frames lazily, one per underlying astream item
     * (oracle {@code async for schema in _transform_async_stream_data(...): yield schema}).
     *
     * <p>Setup (input formatting, header assembly, backend resolution — including the HTTP connect
     * for the SSE path) stays eager, so pre-stream failures keep throwing at call time. Once the
     * lazy iterator is returned, frames are produced on pull: a mid-iteration failure surfaces
     * from {@code hasNext()}/{@code next()} after the already-produced frames have been delivered,
     * with the errIgnore suppression {@code OutputSchema} injected first (oracle yield-then-raise).
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return lazy iterator of stream frames; the finish frame is emitted only on clean exhaustion
     * @since 0.1.0
     */
    public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
        try {
            finalStreamOutput = null;
            Map<String, Object> in = asMap(inputs);
            Map<String, Object> inputsData = userFieldsOf(in);
            Map<String, Object> apiInputs = formatApiInputs(inputsData, session, false, false);
            Map<String, String> headers = assembleOutboundHeaders(session);
            Iterator<Object> apiOutputs = astreamBackend(apiInputs, headers);
            return transformAsyncStreamData(apiOutputs, session);
        } catch (AuthHookException e) {
            // Same as invoke(): the Applicator degrades under errIgnore, so surface the real cause.
            throw e;
        } catch (NodeExecutionException e) {
            throw e;
        } catch (Exception e) {
            // Component boundary (Python except Exception): map to WORKFLOW_API_EXECUTE_ERROR,
            // chaining the cause like Python raise ... from e (L1#19). Setup stays eager (M7):
            // a pre-stream failure surfaces here at call time — the errIgnore suppression-frame
            // parity lives in LazyStreamFrames for mid-iteration failures.
            throw wrapExecuteError(e);
        }
    }

    /**
     * Python {@code FlowApi.get_stream_output}: after STREAM finishes, return cached userFields
     * for studio-dsl {@link com.openjiuwen.studio.dsl.adapter.StreamOutputWriteBack} to store in
     * io_state (non-stream downstream bindings).
     *
     * @return {@code {userFields: …}} finish payload, or empty map if stream did not finish
     * @since 0.1.2
     */
    public Map<String, Object> getStreamOutput() {
        Map<String, Object> cached = finalStreamOutput;
        if (cached == null) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(USER_FIELDS, cached);
        return out;
    }

    /**
     * ISSUE-L1#19: wrap generic failures with {@code cause: {type}: {msg}} and chain the throwable.
     *
     * @param cause original failure
     * @return node execution exception
     */
    private NodeExecutionException wrapExecuteError(Throwable cause) {
        return FlowApiErrors.of(
                nodeId,
                FlowApiStatusCode.WORKFLOW_API_EXECUTE_ERROR,
                FlowApiErrors.formatCause(cause),
                cause);
    }

    /**
     * Python {@code _format_api_outputs} (static-friendly for IntentFaqMatcher).
     *
     * @param outputs raw plugin output
     * @param hasResponse whether API declares response schema ({@code if self._api.response})
     * @return formatted output map
     */

    @SuppressWarnings("unchecked")
    public Map<String, Object> formatApiOutputs(Object outputs, boolean hasResponse) {
        if (!(outputs instanceof Map<?, ?> m)) {
            Map<String, Object> wrap = new LinkedHashMap<>();
            wrap.put(OLD_IR_PLUGIN_RESPONSE, outputs);
            return wrap;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        m.forEach((k, v) -> map.put(String.valueOf(k), v));
        // Python: outputs.get("errCode", WORKFLOW_API_EXECUTE_ERROR) — a missing key is a failure.
        Object codeObj = map.get("errCode");
        if (codeObj == null) {
            codeObj = FlowApiStatusCode.WORKFLOW_API_EXECUTE_ERROR.code();
        }
        String errorMsg = str(map.getOrDefault(
                "errMessage", "plugin execution error, and no error information is specified"));
        if (!(codeObj instanceof Number n)) {
            // Python never coerces a non-int errCode — surface the raw value instead of parsing it.
            throw FlowApiErrors.ofCode(
                    nodeId,
                    FlowApiStatusCode.WORKFLOW_API_EXECUTE_ERROR.code(),
                    "plugin flow execute inner failed, errCode=" + codeObj + ", errMessage=" + errorMsg);
        }
        int errCode = n.intValue();
        if (errCode != FlowApiStatusCode.SUCCESS.code()) {
            if (errCode < 105000 || errCode > 105999) {
                errorMsg = "plugin flow execute inner failed, errCode=" + errCode + ", errMessage=" + errorMsg;
                errCode = FlowApiStatusCode.WORKFLOW_API_EXECUTE_ERROR.code();
            }
            throw FlowApiErrors.ofCode(nodeId, errCode, errorMsg);
        }
        if (hasResponse) {
            Object data = map.get("data");
            if (!(data instanceof Map<?, ?>)) {
                throw FlowApiErrors.of(nodeId, FlowApiStatusCode.WORKFLOW_API_OUTPUTS_ERROR, "");
            }
            Map<String, Object> out = new LinkedHashMap<>();
            ((Map<?, ?>) data).forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return map;
    }

    /**
     * Convenience: use engine response schema.
     *
     * @param outputs outputs
     * @return result
     * @since 0.1.0
     */
    public Map<String, Object> formatApiOutputs(Object outputs) {
        return formatApiOutputs(outputs, !response.isEmpty());
    }

    /**
     * Map HTTP {@code raw_output}/{@code body} onto declared response field ids and End aliases.
     *
     * <p>Studio End often binds {@code ${node_plugin.userFields.result}}; inline HTTP stores the
     * body under {@code raw_output} unless the JSON already exposes that key.
     *
     * @param formatted formatApiOutputs result
     * @return bag with missing response fields filled
     */
    Map<String, Object> projectHttpBodyOntoOutputs(Map<String, Object> formatted) {
        if (formatted == null) {
            return Map.of();
        }
        if (formatted.isEmpty()) {
            return formatted;
        }
        Map<String, Object> out = new LinkedHashMap<>(formatted);
        String content = httpBodyContent(out);
        if (content.isEmpty()) {
            return out;
        }
        for (FlowApiParam p : response) {
            fillDeclaredResponseField(out, p, content);
        }
        putMapIfBlank(out, "result", content);
        putMapIfBlank(out, "answer", content);
        putMapIfBlank(out, "responseContent", content);
        return out;
    }

    /**
     * Fill one declared response field when missing or blank.
     *
     * @param out mutable output bag
     * @param param response field
     * @param content HTTP body text
     */
    private static void fillDeclaredResponseField(
            Map<String, Object> out, FlowApiParam param, String content) {
        if (param == null || param.name() == null || param.name().isBlank()) {
            return;
        }
        Object existing = out.get(param.name());
        if (existing == null || str(existing).isBlank()) {
            out.put(param.name(), content);
        }
    }

    /**
     * Prefer {@code raw_output} / {@code body}; strip a single layer of JSON string quotes.
     *
     * @param bag formatted output bag
     * @return body text or empty
     */
    private static String httpBodyContent(Map<String, Object> bag) {
        String raw = firstNonBlank(str(bag.get(OLD_IR_PLUGIN_RESPONSE)), str(bag.get("body")));
        if (raw.isBlank()) {
            return "";
        }
        return stripOuterQuotes(raw.trim());
    }

    /**
     * Strip one pair of surrounding single/double quotes when present.
     *
     * @param trimmed trimmed text
     * @return unquoted text
     */
    private static String stripOuterQuotes(String trimmed) {
        if (trimmed.length() < 2) {
            return trimmed;
        }
        char first = trimmed.charAt(0);
        char last = trimmed.charAt(trimmed.length() - 1);
        if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    /**
     * Put {@code key} when missing or blank on a map bag.
     *
     * @param bag mutable map
     * @param key field id
     * @param value non-blank value
     */
    private static void putMapIfBlank(Map<String, Object> bag, String key, String value) {
        Object existing = bag.get(key);
        if (existing == null || str(existing).isBlank()) {
            bag.put(key, value);
        }
    }

    /**
     * * Static unwrap used by callers that only have a raw envelope (treat as hasResponse when data present).
     *
     * @param outputs outputs
     * @return result
     * @since 0.1.0
     */
    public static Map<String, Object> formatApiOutputsStatic(Object outputs) {
        FlowApiEngine tmp = new FlowApiEngine("plugin");
        boolean hasResponse = false;
        if (outputs instanceof Map<?, ?> m && m.get("data") instanceof Map<?, ?>) {
            hasResponse = true;
        }
        return tmp.formatApiOutputs(outputs, hasResponse);
    }

    Map<String, Object> formatApiInputs(
            Map<String, Object> inputs,
            NodeSessionApi session,
            boolean needValidate,
            boolean needConfirm) {
        Map<String, Object> in = inputs == null ? Map.of() : inputs;
        if (needValidate && session != null) {
            waitForRequiredParams(in, params, session);
        }
        if (needConfirm && session != null) {
            waitForUserConfirmation(in, params, session);
        }
        // Empty IR arguments → empty catalog (Python). Passthrough only for mock / ToolRegistry
        // backends that do not carry IR param schemas; IR HTTP stays strict (101743).
        if (params.isEmpty() && allowsEmptyParamsPassthrough()) {
            return passthroughNonNullInputs(in);
        }
        Map<String, FlowApiParam> byName = new LinkedHashMap<>();
        for (FlowApiParam p : params) {
            byName.put(p.name(), p);
        }
        Map<String, Object> apiInputs = applyDeclaredInputs(in, byName);
        fillDefaultRequiredParams(apiInputs);
        return apiInputs;
    }

    private static Map<String, Object> passthroughNonNullInputs(Map<String, Object> in) {
        Map<String, Object> passthrough = new LinkedHashMap<>();
        in.forEach((k, v) -> {
            if (v != null) {
                passthrough.put(k, v);
            }
        });
        return passthrough;
    }

    private Map<String, Object> applyDeclaredInputs(
            Map<String, Object> in, Map<String, FlowApiParam> byName) {
        Map<String, Object> apiInputs = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : in.entrySet()) {
            String name = e.getKey();
            Object value = e.getValue();
            if (value == null) {
                continue;
            }
            FlowApiParam param = byName.get(name);
            if (param != null) {
                apiInputs.put(param.name(), FlowApiTypeTransform.transform(nodeId, value, param.type(), name));
            } else {
                throw FlowApiErrors.of(
                        nodeId,
                        FlowApiStatusCode.WORKFLOW_API_INPUTS_ERROR,
                        undeclaredInputMessage(name, byName.keySet()));
            }
        }
        return apiInputs;
    }

    private void fillDefaultRequiredParams(Map<String, Object> apiInputs) {
        // H7 / Python RestfulApi: RequestParamsCreator(ignore_default_not_exit=True).
        applyDefaultRequiredParams(nodeId, params, apiInputs, true);
    }

    /**
     * Recursively fill missing required defaults (Python {@code request_params._fill_default_value_for_required}).
     * Package-visible for H7 parity tests. Uses RestfulApi default {@code ignore_default_not_exit=true}.
     *
     * @param nodeId node id (transform errors)
     * @param apiParams param catalog (may be nested schema)
     * @param inputs mutable inputs map
     */
    static void applyDefaultRequiredParams(
            String nodeId, List<FlowApiParam> apiParams, Map<String, Object> inputs) {
        applyDefaultRequiredParams(nodeId, apiParams, inputs, true);
    }

    /**
     * Same as {@link #applyDefaultRequiredParams(String, List, Map)} with explicit
     * missing-default policy (Python {@code ignore_default_not_exit}; MCP / SSE pass
     * {@code false}).
     *
     * @param nodeId node id
     * @param apiParams param catalog
     * @param inputs mutable inputs
     * @param allowMissingDefault true to skip error when a required non-object has no default
     */
    static void applyDefaultRequiredParams(
            String nodeId,
            List<FlowApiParam> apiParams,
            Map<String, Object> inputs,
            boolean allowMissingDefault) {
        if (apiParams == null || apiParams.isEmpty() || inputs == null) {
            return;
        }
        for (FlowApiParam p : apiParams) {
            if (!p.required()) {
                continue;
            }
            String type = p.type() == null ? "" : p.type();
            if (type.startsWith("file/")) {
                continue;
            }
            Object inputsValue = inputs.get(p.name());
            if (inputsValue != null) {
                // Python: if not is_object(type) or param.default_value: continue
                // (truthiness of default_value — not “key declared”).
                if (!p.isObjectType() || pythonTruthy(p.defaultValue())) {
                    continue;
                }
            }
            Object def = p.defaultValue();
            // Python: if param.default_value or param.default_value is False
            if (pythonTruthy(def) || Boolean.FALSE.equals(def)) {
                inputs.put(
                        p.name(),
                        FlowApiTypeTransform.transform(nodeId, def, p.type(), p.name()));
                continue;
            }
            if (p.isObjectType()) {
                fillObjectDefaultValue(nodeId, inputs, p, allowMissingDefault);
                continue;
            }
            if (!allowMissingDefault) {
                throw FlowApiErrors.ofCode(
                        nodeId,
                        FlowApiStatusCode.WORKFLOW_API_PARAMS_CHECK_ERROR.code(),
                        "param " + p.name() + " is not support default_value");
            }
        }
    }

    /**
     * Python truthiness for default_value checks in {@code _fill_default_value_for_required}.
     *
     * @param v value to test
     * @return true when Python would treat {@code v} as true
     */
    private static boolean pythonTruthy(Object v) {
        if (v == null) {
            return false;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof Number n) {
            return n.doubleValue() != 0.0d;
        }
        if (v instanceof CharSequence s) {
            return s.length() > 0;
        }
        if (v instanceof java.util.Collection<?> c) {
            return !c.isEmpty();
        }
        if (v instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }

    /**
     * Python {@code _fill_object_default_value}.
     *
     * @param nodeId node id
     * @param inputs inputs map
     * @param param object / nested-array param
     * @param allowMissingDefault true to skip error when a required non-object has no default
     */
    private static void fillObjectDefaultValue(
            String nodeId,
            Map<String, Object> inputs,
            FlowApiParam param,
            boolean allowMissingDefault) {
        Object inputsValue = inputs.get(param.name());
        if (param.isNestedArrayType()) {
            if (inputsValue instanceof List<?> list && !list.isEmpty()) {
                List<Object> filled = new ArrayList<>();
                for (Object item : list) {
                    Map<String, Object> row =
                            item instanceof Map<?, ?> m ? copyMap(m) : new LinkedHashMap<>();
                    applyDefaultRequiredParams(
                            nodeId, param.schema(), row, allowMissingDefault);
                    filled.add(row);
                }
                inputs.put(param.name(), filled);
            } else {
                Map<String, Object> row = new LinkedHashMap<>();
                applyDefaultRequiredParams(nodeId, param.schema(), row, allowMissingDefault);
                inputs.put(param.name(), List.of(row));
            }
            return;
        }
        Map<String, Object> existing =
                inputsValue instanceof Map<?, ?> m ? copyMap(m) : new LinkedHashMap<>();
        applyDefaultRequiredParams(nodeId, param.schema(), existing, allowMissingDefault);
        inputs.put(param.name(), existing);
    }

    private static Map<String, Object> copyMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    /**
     * Whether empty IR param catalog may passthrough runtime keys (non-IR backends).
     *
     * @return true for mockResponse / preset / ToolRegistry hit
     */
    private boolean allowsEmptyParamsPassthrough() {
        if (mockResponse != null || presetBridge != null) {
            return true;
        }
        return lookupRegisteredTool().isPresent();
    }

    /**
     * Diagnostic message when an input key is outside declared API params.
     *
     * @param key undeclared input key
     * @param declared declared param names
     * @return message for {@link FlowApiStatusCode#WORKFLOW_API_INPUTS_ERROR}
     */
    private static String undeclaredInputMessage(String key, Iterable<String> declared) {
        StringBuilder names = new StringBuilder();
        for (String name : declared) {
            if (names.length() > 0) {
                names.append(',');
            }
            names.append(name);
        }
        return "param is not api params: key=" + key + ", declared=[" + names + "]";
    }

    /**
     * Outbound headers: IR {@code configs.headers} first, then session {@code runtime_auth_headers},
     * {@link #getAuthToken}, and auth hooks override same-name keys.
     *
     * @param session node session (may be null)
     * @return mutable outbound header map
     * @since 0.1.1
     */
    private Map<String, String> assembleOutboundHeaders(NodeSessionApi session) {
        Map<String, String> headers = new LinkedHashMap<>(inlineConfigHeaders());
        headers.putAll(formatApiHeader(session));
        Map<String, String> auth = getAuthToken(headers);
        if (auth != null && !auth.isEmpty()) {
            headers.putAll(auth);
        }
        AuthHookApplicator.applyPluginAuthIfNeeded(conf, headers, new LinkedHashMap<>(), nodeId, errIgnore());
        // L1#17 / oracle request_params: inject x-request-id / x-execution-id from session context.
        injectTraceHeaders(session, headers);
        return headers;
    }

    /**
     * Inject oracle-style {@code x-request-id} / {@code x-execution-id}.
     *
     * <p>Python {@code request_params} always sets both keys ({@code get_x_request_id()} /
     * {@code get_x_execution_id()} return {@code ""} when context is empty). Match that: always
     * put the headers, using empty string when session has no value.
     *
     * @param session session
     * @param headers mutable outbound headers
     */
    private static void injectTraceHeaders(NodeSessionApi session, Map<String, String> headers) {
        headers.put(
                "x-request-id",
                firstNonBlankSession(
                        session, "x-request-id", "X-Request-Id", "requestId", "request_id"));
        headers.put(
                "x-execution-id",
                firstNonBlankSession(
                        session, "x-execution-id", "X-Execution-Id", "executionId", "execution_id"));
    }

    /**
     * First non-blank workflow param among {@code keys}, or empty string when none (never null).
     *
     * @param session session
     * @param keys candidate keys
     * @return non-null value, possibly empty
     */
    private static String firstNonBlankSession(NodeSessionApi session, String... keys) {
        for (String key : keys) {
            Object v = getWorkflowParam(session, key);
            if (v != null) {
                String s = String.valueOf(v).trim();
                if (!s.isEmpty()) {
                    return s;
                }
            }
        }
        return "";
    }

    private Map<String, String> inlineConfigHeaders() {
        Object raw = conf.get("headers");
        if (!(raw instanceof Map<?, ?> m) || m.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            String key = String.valueOf(e.getKey()).trim();
            if (key.isEmpty()) {
                continue;
            }
            out.put(key, String.valueOf(e.getValue()));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> formatApiHeader(NodeSessionApi session) {
        Object allHeaders = getWorkflowParam(session, "runtime_auth_headers");
        if (!(allHeaders instanceof Map<?, ?> m)) {
            return new LinkedHashMap<>();
        }
        Object forApi = m.get(String.valueOf(apiId));
        if (!(forApi instanceof Map<?, ?>)) {
            forApi = m.get("default");
        }
        if (!(forApi instanceof Map<?, ?> headers)) {
            return new LinkedHashMap<>();
        }
        Map<String, String> out = new LinkedHashMap<>();
        headers.forEach((k, v) -> out.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        return out;
    }

    /**
     * Python {@code get_auth_token} — dev placeholder unless host already set {@code X-Auth-Token}.
     *
     * @return result
     * @since 0.1.0
     */
    public Map<String, String> getAuthToken() {
        return getAuthToken(Map.of());
    }

    /**
     * Python {@code get_auth_token}. When {@code existingHeaders} already contains a non-blank
     * {@code X-Auth-Token} (from session {@code runtime_auth_headers}), returns {@code null} so the
     * host value is preserved.
     *
     * @param existingHeaders existingHeaders
     * @return result
     * @since 0.1.0
     */
    public Map<String, String> getAuthToken(Map<String, String> existingHeaders) {
        Object authObj = conf.get("auth");
        if (!(authObj instanceof Map<?, ?> auth) || auth.isEmpty()) {
            return Map.of();
        }
        if (!"USER".equals(String.valueOf(auth.get("scope")))) {
            return Map.of();
        }
        Object targetObj = auth.get("target");
        if (!(targetObj instanceof Map<?, ?> target) || target.isEmpty()) {
            return Map.of();
        }
        if (!"headers".equals(String.valueOf(target.get("domain")))) {
            return Map.of();
        }
        Object keys = target.get("auth_keys");
        if (!(keys instanceof List<?> list) || list.isEmpty()) {
            return Map.of();
        }
        boolean has = false;
        for (Object k : list) {
            if ("X-Auth-Token".equals(String.valueOf(k))) {
                has = true;
                break;
            }
        }
        if (!has) {
            return Map.of();
        }
        if (existingHeaders != null) {
            String existing = existingHeaders.get("X-Auth-Token");
            if (existing != null && !existing.isBlank()) {
                return Map.of();
            }
        }
        return Map.of("X-Auth-Token", PYTHON_PARITY_AUTH_TOKEN_PLACEHOLDER);
    }

        private void waitForRequiredParams(Map<String, Object> inputs,
            List<FlowApiParam> required, NodeSessionApi session) {
        Map<String, String> paramsDict = new LinkedHashMap<>();
        for (FlowApiParam p : required) {
            paramsDict.put(p.name(), p.description());
        }
        Map<String, String> missing = new LinkedHashMap<>();
        for (String name : paramsDict.keySet()) {
            if (!inputs.containsKey(name)) {
                missing.put(name, paramsDict.get(name));
            }
        }
        if (!missing.isEmpty()) {
            Map<String, Object> interrupt = new LinkedHashMap<>();
            interrupt.put("type", PLUGIN_PARAM_MISS);
            interrupt.put("tool_name", apiName);
            interrupt.put("missing_params", missing);
            interact(session, interrupt);
        }
    }

    private void waitForUserConfirmation(
            Map<String, Object> inputs, List<FlowApiParam> required, NodeSessionApi session) {
        Map<String, Object> inputParams = new LinkedHashMap<>();
        for (FlowApiParam p : required) {
            if (inputs.containsKey(p.name())) {
                inputParams.put(p.name(), inputs.get(p.name()));
            }
        }
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("type", PLUGIN_CALL_CONFIRM);
        interrupt.put("tool_name", apiName);
        interrupt.put("parameter_dict", inputParams);
        interact(session, interrupt);
    }

    private static void interact(NodeSessionApi session, Object message) {
        session.interact(message);
    }

    private static void rethrowGraphInterrupt(RuntimeException e) {
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof GraphInterrupt) {
                if (cur instanceof RuntimeException re) {
                    throw re;
                }
                throw e;
            }
            cur = cur.getCause();
        }
    }

    private Map<String, Object> ainvokeBackend(Map<String, Object> inputs, Map<String, String> headers)
            throws Exception {
        TestBridge bridge = presetBridge;
        if (bridge != null) {
            return bridge.ainvoke(apiId, inputs, headers);
        }
        if (mockResponse != null) {
            return asMap(mockResponse);
        }
        Optional<Tool> tool = lookupRegisteredTool();
        if (tool.isPresent()) {
            return invokeRegisteredTool(tool.get(), inputs, headers);
        }
        if (hasInlineHttpUrl() || explicitRegistryApiId().isBlank()) {
            return invokeHttp(inputs, headers);
        }
        throw missingApiAndUrl();
    }

    private Iterator<Object> astreamBackend(Map<String, Object> inputs, Map<String, String> headers)
            throws Exception {
        TestBridge bridge = presetBridge;
        if (bridge != null) {
            return bridge.astream(apiId, inputs, headers);
        }
        if (mockResponse != null) {
            Object data = mockResponse;
            if (data instanceof Map<?, ?> m && m.get("data") != null) {
                data = m.get("data");
            }
            return List.of(data).iterator();
        }
        Optional<Tool> tool = lookupRegisteredTool();
        if (tool.isPresent()) {
            return streamRegisteredTool(tool.get(), inputs, headers);
        }
        if (hasInlineHttpUrl() || explicitRegistryApiId().isBlank()) {
            return streamHttpSse(inputs, headers);
        }
        throw missingApiAndUrl();
    }

    /**
     * Registry hit for the current {@code apiId}, or empty when unset / unregistered.
     *
     * @return registered tool when present
     */
    private Optional<Tool> lookupRegisteredTool() {
        String registryId = explicitRegistryApiId();
        if (registryId.isBlank() || toolRegistry == null) {
            return Optional.empty();
        }
        return toolRegistry.find(registryId);
    }

    /**
     * Registry lookup key: explicit {@code apiId} / {@code api_id} only, not {@code configs.id}.
     *
     * @return registry id or empty
     */
    private String explicitRegistryApiId() {
        return firstNonBlank(str(conf.get("apiId")), str(conf.get("api_id")));
    }

    /**
     * Whether IR HTTP can be built from top-level or nested Studio export fields.
     *
     * @return true when a non-blank url is present
     */
    private boolean hasInlineHttpUrl() {
        return !urlOf(conf).isBlank();
    }

    /**
     * Lift Studio {@code request_info} / {@code requestInfo} url, method, and headers.
     */
    private void promoteRequestInfoHttpFields() {
        Map<String, Object> req = requestInfoMap(conf.get("request_info"));
        if (req.isEmpty()) {
            req = requestInfoMap(conf.get("requestInfo"));
        }
        if (req.isEmpty()) {
            return;
        }
        putIfBlank("url", firstNonBlank(str(req.get("url")), str(req.get("endpoint")), str(req.get("path"))));
        putIfBlank("method", str(req.get("method")));
        Object headers = req.get("headers");
        if (!(conf.get("headers") instanceof Map) && headers instanceof Map<?, ?>) {
            conf.put("headers", headers);
        }
    }

    /**
     * Put {@code key} when missing or blank.
     *
     * @param key config key
     * @param value non-blank value
     */
    private void putIfBlank(String key, String value) {
        if (value == null || value.isBlank() || !str(conf.get(key)).isBlank()) {
            return;
        }
        conf.put(key, value);
    }

    /**
     * Invoke a host-registered tool (registry takes priority over IR url).
     *
     * @param tool registered tool
     * @param inputs call inputs
     * @param headers runtime headers
     * @return tool result as map
     * @throws Exception when the tool invoke fails
     */
    private Map<String, Object> invokeRegisteredTool(
            Tool tool, Map<String, Object> inputs, Map<String, String> headers) throws Exception {
        return asMap(tool.invoke(inputs, runtimeAuthKwargs(headers)));
    }

    /**
     * Stream a host-registered tool.
     *
     * @param tool registered tool
     * @param inputs call inputs
     * @param headers runtime headers
     * @return tool stream
     * @throws Exception when the tool stream fails
     */
    private Iterator<Object> streamRegisteredTool(
            Tool tool, Map<String, Object> inputs, Map<String, String> headers) throws Exception {
        return tool.stream(inputs, runtimeAuthKwargs(headers));
    }

    /**
     * Runtime auth kwargs passed to registered tools.
     *
     * @param headers runtime headers
     * @return kwargs map
     */
    private static Map<String, Object> runtimeAuthKwargs(Map<String, String> headers) {
        Map<String, Object> kwargs = new LinkedHashMap<>();
        if (headers != null && !headers.isEmpty()) {
            kwargs.put("runtime_auth", Map.of("headers", headers));
        }
        return kwargs;
    }

    /**
     * Diagnostic when neither registry nor IR url can execute the plugin.
     *
     * @return node execution exception
     */
    private NodeExecutionException missingApiAndUrl() {
        return FlowApiErrors.of(
                nodeId,
                FlowApiStatusCode.WORKFLOW_API_INIT_ERROR,
                "cannot find apiId[" + apiId + "] and no IR url");
    }

    private Iterator<Object> streamHttpSse(Map<String, Object> inputs, Map<String, String> headers)
            throws Exception {
        HttpCall call = buildHttpCall(inputs, headers);
        try {
            return RestfulApiSseClient.stream(
                    new RestfulApiSseClient.DiagnosticTarget(call.prepared(), call.url()),
                    call.method(),
                    call.body(),
                    call.headers(),
                    call.timeoutMs());
        } catch (IOException e) {
            throw FlowApiErrors.of(
                    nodeId, FlowApiStatusCode.WORKFLOW_API_EXECUTE_ERROR, e.getMessage(), e);
        }
    }

    private Map<String, Object> invokeHttp(Map<String, Object> inputs, Map<String, String> headers) throws Exception {
        HttpCall call = buildHttpCall(inputs, headers);
        HttpClient client =
                HttpClient.newBuilder().connectTimeout(Duration.ofMillis(call.timeoutMs())).build();
        HttpRequest.Builder rb =
                HttpRequest.newBuilder(call.prepared().connectUri())
                        .timeout(Duration.ofMillis(call.timeoutMs()));
        OutboundUrlSafety.applyHostHeader(rb, call.prepared());
        call.headers().forEach(rb::header);
        applyMethod(rb, call.method(), call.body());
        HttpResponse<String> resp =
                client.send(rb.build(), OutboundUrlSafety.limitedStringBodyHandler());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw FlowApiErrors.of(
                    nodeId,
                    FlowApiStatusCode.WORKFLOW_API_EXECUTE_ERROR,
                    FlowApiHttpErrorDetail.format(resp.statusCode(), call.url(), resp.body()));
        }
        return FlowApiHttpEnvelope.fromHttpBody(resp.statusCode(), resp.body());
    }

    /**
     * Resolve the HTTP timeout in milliseconds: IR {@code timeoutMs} &gt; env
     * {@code STUDIO_DSL_API_REQUEST_TIMEOUT} (seconds) &gt; oracle default 50 s.
     *
     * @param conf IR configs (may be null)
     * @return timeout in milliseconds
     */
    static long resolveTimeoutMs(Map<String, Object> conf) {
        return resolveTimeoutMs(conf, System::getenv);
    }

    /**
     * Resolve with an explicit environment lookup.
     *
     * @param conf IR configs (may be null)
     * @param env environment lookup (may be null)
     * @return timeout in milliseconds
     */
    static long resolveTimeoutMs(Map<String, Object> conf, Function<String, String> env) {
        Object irTimeout = conf == null ? null : conf.get("timeoutMs");
        if (irTimeout instanceof Number n) {
            return n.longValue();
        }
        String envSeconds = env == null ? null : env.apply(TIMEOUT_ENV_KEY);
        if (envSeconds != null && !envSeconds.isBlank()) {
            try {
                return Long.parseLong(envSeconds.trim()) * 1000L;
            } catch (NumberFormatException ignored) {
                // fall through to the oracle default
            }
        }
        return DEFAULT_HTTP_TIMEOUT_MS;
    }

    private HttpCall buildHttpCall(Map<String, Object> inputs, Map<String, String> headers) throws Exception {
        String url = urlOf(conf);
        if (url.isBlank()) {
            throw FlowApiErrors.of(
                    nodeId,
                    FlowApiStatusCode.WORKFLOW_API_INIT_ERROR,
                    "Failed to build API from IR config: url, apiId+ToolRegistry, or mockResponse required");
        }
        Map<String, Object> in = inputs == null ? Map.of() : inputs;
        // Keep ${}/{{\}} template substitution, then Path `{name}` (Python url.format).
        url = TemplateRenderer.render(url, in);
        url = applyPathPlaceholders(url, paramsAt(in, FlowApiParam.METHOD_PATH));

        String method = str(conf.getOrDefault("method", "POST"));
        if (method.isBlank()) {
            method = "POST";
        }
        // M18: IR timeoutMs > env STUDIO_DSL_API_REQUEST_TIMEOUT (seconds) > oracle 50 s default.
        long timeoutMs = resolveTimeoutMs(conf);

        Map<String, String> query = paramsAt(in, FlowApiParam.METHOD_QUERY);
        url = appendQueryString(url, query);

        Map<String, String> hdrs = headers == null ? new LinkedHashMap<>() : new LinkedHashMap<>(headers);
        hdrs.putAll(paramsAt(in, FlowApiParam.METHOD_HEADERS));

        String body = "";
        Object bodyCfg = conf.get("body");
        if (bodyCfg != null && !str(bodyCfg).isBlank()) {
            body = TemplateRenderer.render(str(bodyCfg), in);
        } else {
            // GET / HEAD keep empty body; other methods serialize Body params or full inputs.
            if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                Map<String, Object> bodyParams = bodyParamsOf(in);
                if (!bodyParams.isEmpty() || !params.isEmpty()) {
                    // Python request_params._format_request_args: input_list wraps body as [map].
                    body = MAPPER.writeValueAsString(
                            wrapBodyParamsForInputList(bodyParams, paramsWrapperInputList(conf)));
                } else {
                    // No IR arguments catalog — legacy: serialize all inputs (passthrough backends).
                    body = MAPPER.writeValueAsString(in);
                }
            }
        }
        OutboundUrlSafety.PreparedOutbound prepared = OutboundUrlSafety.prepareOutbound(url);
        ensureJsonContentTypeIfNeeded(method, body, hdrs);
        return new HttpCall(url, prepared, method, body, hdrs, timeoutMs);
    }

    /**
     * Collect params at a location from formatted inputs (Python {@code _get_params_from_input}).
     *
     * @param inputs formatted API inputs
     * @param location Body / Headers / Query / Path
     * @return name → string value map
     */
    private Map<String, String> paramsAt(Map<String, Object> inputs, String location) {
        Map<String, String> out = new LinkedHashMap<>();
        if (params == null || params.isEmpty()) {
            return out;
        }
        for (FlowApiParam p : params) {
            if (!p.atLocation(location)) {
                continue;
            }
            Object value = inputs.get(p.name());
            if (value == null) {
                continue;
            }
            out.put(p.name(), String.valueOf(value));
        }
        return out;
    }

    /**
     * Body-location params only (Python keeps native types for JSON body).
     *
     * @param inputs formatted API inputs
     * @return body map
     */
    private Map<String, Object> bodyParamsOf(Map<String, Object> inputs) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (params == null || params.isEmpty()) {
            return out;
        }
        for (FlowApiParam p : params) {
            if (!p.atLocation(FlowApiParam.METHOD_BODY)) {
                continue;
            }
            Object value = inputs.get(p.name());
            if (value == null) {
                continue;
            }
            out.put(p.name(), value);
        }
        return out;
    }

    /**
     * Python {@code param_wrapper.get("input_list", False) is True} — Studio IR may use camelCase
     * {@code pluginDependency.paramsWrapper.inputList} or snake_case equivalents.
     *
     * @param configs node configs
     * @return true when Body must be serialized as a single-element JSON array
     */
    static boolean paramsWrapperInputList(Map<String, Object> configs) {
        Map<String, Object> dependency = nestedMap(configs, "pluginDependency", "plugin_dependency");
        Map<String, Object> wrapper = nestedMap(dependency, "paramsWrapper", "params_wrapper");
        if (wrapper.isEmpty()) {
            return false;
        }
        Object raw = wrapper.containsKey("inputList") ? wrapper.get("inputList") : wrapper.get("input_list");
        // Python uses identity check {@code is True}; accept Boolean.TRUE only.
        return Boolean.TRUE.equals(raw);
    }

    /**
     * Wrap body map as {@code [body]} when {@code inputList} is true (Python parity).
     *
     * @param bodyParams body parameter map
     * @param inputList whether to wrap
     * @return map or single-element list
     */
    static Object wrapBodyParamsForInputList(Map<String, Object> bodyParams, boolean inputList) {
        Map<String, Object> safe = bodyParams == null ? Map.of() : bodyParams;
        return inputList ? List.of(safe) : safe;
    }

    private static Map<String, Object> nestedMap(Map<?, ?> parent, String... keys) {
        if (parent == null || keys == null) {
            return Map.of();
        }
        for (String key : keys) {
            Object raw = parent.get(key);
            if (raw instanceof Map<?, ?> m) {
                Map<String, Object> out = new LinkedHashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
        }
        return Map.of();
    }

    /**
     * Replace `{name}` path placeholders (Python {@code url.format(**path_params)}).
     *
     * @param url url after template render
     * @param pathParams path location values
     * @return formatted url
     */
    static String applyPathPlaceholders(String url, Map<String, String> pathParams) {
        if (url == null || url.isBlank() || pathParams == null || pathParams.isEmpty()) {
            return url == null ? "" : url;
        }
        String out = url;
        for (Map.Entry<String, String> e : pathParams.entrySet()) {
            out = out.replace("{" + e.getKey() + "}", e.getValue() == null ? "" : e.getValue());
        }
        return out;
    }

    /**
     * Append query string (Python requests {@code params=} / mcp {@code urlencode}).
     *
     * @param url base url
     * @param query query map
     * @return url with query
     */
    static String appendQueryString(String url, Map<String, String> query) {
        if (url == null || url.isBlank() || query == null || query.isEmpty()) {
            return url == null ? "" : url;
        }
        StringBuilder sb = new StringBuilder(url);
        sb.append(url.indexOf('?') >= 0 ? '&' : '?');
        boolean first = true;
        for (Map.Entry<String, String> e : query.entrySet()) {
            if (!first) {
                sb.append('&');
            }
            first = false;
            sb.append(java.net.URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8));
            sb.append('=');
            sb.append(java.net.URLEncoder.encode(
                    e.getValue() == null ? "" : e.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private record HttpCall(
            String url,
            OutboundUrlSafety.PreparedOutbound prepared,
            String method,
            String body,
            Map<String, String> headers,
            long timeoutMs) {}

    private static void ensureJsonContentTypeIfNeeded(String method, String body, Map<String, String> headers) {
        if (method == null || "GET".equalsIgnoreCase(method) || "DELETE".equalsIgnoreCase(method)) {
            return;
        }
        if (body == null || body.isEmpty()) {
            return;
        }
        for (String key : headers.keySet()) {
            if ("content-type".equalsIgnoreCase(key)) {
                return;
            }
        }
        headers.put("Content-Type", "application/json");
    }

    private static void applyMethod(HttpRequest.Builder rb, String method, String body) {
        String payload = body == null ? "" : body;
        String m = method.toUpperCase(Locale.ROOT);
        switch (m) {
            case "GET" -> rb.GET();
            case "HEAD", "OPTIONS", "TRACE" -> rb.method(m, HttpRequest.BodyPublishers.noBody());
            case "POST" -> rb.POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            case "PUT" -> rb.PUT(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            case "PATCH" -> rb.method("PATCH", HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            case "DELETE" -> rb.DELETE();
            default -> throw new IllegalArgumentException("unsupported HTTP method: " + m);
        }
    }

    /**
     * Python {@code _transform_async_stream_data} — lazy frame pipeline (issue #406 M7).
     *
     * <p>The oracle is an async generator: every underlying astream item is transformed and
     * yielded as soon as it arrives ({@code async for item in res: ... yield ...}), and the
     * aggregated finish frame is yielded once after clean exhaustion. This port returns a
     * wrapper iterator with the same per-item pull semantics — no intermediate {@code List}
     * collection, so the downstream consumer sees {@code partial_content} in real time instead
     * of after the HTTP stream has already ended.
     *
     * @param res underlying astream iterator (SSE data lines / tool chunks)
     * @param session node session (reserved, oracle signature parity)
     * @return lazy iterator of stream frames with the finish frame last
     */
    private Iterator<Object> transformAsyncStreamData(Iterator<Object> res, NodeSessionApi session) {
        Map<String, Boolean> requiredFields = getRequiredOutputFields();
        List<Map<String, Object>> outputDefs = getOutputsListFromConf();
        String streamNodeId = metadata.nodeId();
        String streamNodeType = metadata.nodeType();
        Map<String, Object> streamingMeta = new LinkedHashMap<>();
        streamingMeta.put("node_id", streamNodeId);
        streamingMeta.put("node_type", streamNodeType);
        streamingMeta.put("messages_type", "streaming");
        return new LazyStreamFrames(
                res, requiredFields, outputDefs, streamingMeta, streamNodeId, streamNodeType);
    }

    /**
     * Per-item lazy wrapper over the underlying astream iterator — the try/catch boundary is one
     * item (one oracle generator step), not the whole stream.
     *
     * <p>Failure semantics mirror the oracle {@code stream} except arms: a failure raised while
     * pulling an item surfaces from {@code hasNext()}/{@code next()} after every frame produced
     * before it has been delivered; under errIgnore exactly one suppression
     * {@code OutputSchema(type="error", index=0)} is injected as the next frame and the wrapped
     * failure is raised on the following pull (oracle yields the frame, then raises). The finish
     * frame is emitted only when the underlying iterator is exhausted without failure.
     *
     * @since 2026-09-29
     */
    private final class LazyStreamFrames implements Iterator<Object> {
        private final Iterator<Object> res;
        private final Map<String, Boolean> requiredFields;
        private final List<Map<String, Object>> outputDefs;
        private final Map<String, Object> streamingMeta;
        private final String streamNodeId;
        private final String streamNodeType;

        /** Aggregated raw item text, appended as frames are pulled (oracle {@code final_output}). */
        private final StringBuilder finalOutput = new StringBuilder();

        /** Overflow frames when one item maps to more than one (oracle yields one data per item). */
        private final ArrayDeque<Object> queuedFrames = new ArrayDeque<>();

        private Object nextFrame;
        private boolean finishEmitted;
        private NodeExecutionException pendingFailure;

        LazyStreamFrames(
                Iterator<Object> res,
                Map<String, Boolean> requiredFields,
                List<Map<String, Object>> outputDefs,
                Map<String, Object> streamingMeta,
                String streamNodeId,
                String streamNodeType) {
            this.res = res;
            this.requiredFields = requiredFields;
            this.outputDefs = outputDefs;
            this.streamingMeta = streamingMeta;
            this.streamNodeId = streamNodeId;
            this.streamNodeType = streamNodeType;
        }

        /**
         * hasNext.
         *
         * @return result
         * @since 2026-09-29
         */
        @Override
        public boolean hasNext() {
            if (nextFrame == null && pendingFailure == null) {
                advance();
            }
            // A staged frame (including the errIgnore suppression frame) outranks the armed
            // failure: the consumer must be able to take it before the raise surfaces.
            if (nextFrame != null) {
                return true;
            }
            if (pendingFailure != null) {
                throw pendingFailure;
            }
            return false;
        }

        /**
         * next.
         *
         * @return result
         * @since 2026-09-29
         */
        @Override
        public Object next() {
            if (nextFrame == null && pendingFailure == null) {
                advance();
            }
            if (nextFrame != null) {
                Object out = nextFrame;
                nextFrame = queuedFrames.poll();
                return out;
            }
            if (pendingFailure != null) {
                throw pendingFailure;
            }
            throw new NoSuchElementException();
        }

        private void advance() {
            if (finishEmitted) {
                return;
            }
            try {
                if (res.hasNext()) {
                    Object item = res.next();
                    for (Map<String, Object> data : itemStreamData(item, finalOutput)) {
                        Map<String, Object> processed = processAndFilterAnswer(data, requiredFields);
                        queuedFrames.add(buildStreamFrame(processed, outputDefs, streamingMeta));
                    }
                } else {
                    finishEmitted = true;
                    Object finish =
                            buildFinishFrame(finalOutput, outputDefs, streamNodeId, streamNodeType);
                    cacheFinalStreamOutput(finish);
                    queuedFrames.add(finish);
                }
                nextFrame = queuedFrames.poll();
            } catch (NodeExecutionException
                    | AuthHookException
                    | IllegalStateException
                    | UncheckedIOException
                    | NoSuchElementException e) {
                handleFailure(e);
            }
        }

        /**
         * Per-item failure handling — the catch ladder of {@link #stream}, shrunk from
         * whole-stream scope down to a single pull.
         *
         * @param e failure raised while pulling / transforming one underlying item
         */
        private void handleFailure(RuntimeException e) {
            if (!errIgnore() || e instanceof AuthHookException) {
                throw wrapStreamFailure(e);
            }
            // Inject the suppression frame, then terminate: no finish frame, wrapped failure on
            // the next pull (oracle: yield OutputSchema(type="error") then raise).
            queuedFrames.clear();
            nextFrame = new OutputSchema(
                    "error", 0, Map.of(USER_FIELDS, loadJson(conf.get(EXCEPTION_SUPPRESSION))));
            pendingFailure = wrapSuppressedFailure(e);
        }

        /**
         * Wrap the failure armed by the errIgnore suppression path: {@link AuthHookException}
         * never reaches here (it rethrows immediately in {@link #handleFailure}), so the result
         * is always a {@link NodeExecutionException} — the original node error when there is
         * one, else the generic 101745 execute error.
         *
         * @param e non-auth failure raised while pulling one item
         * @return failure to raise on the pull after the suppression frame
         */
        private NodeExecutionException wrapSuppressedFailure(RuntimeException e) {
            if (e instanceof NodeExecutionException ne) {
                return ne;
            }
            return FlowApiErrors.of(nodeId, FlowApiStatusCode.WORKFLOW_API_EXECUTE_ERROR, "");
        }

        /**
         * Wrap a mid-stream failure exactly like the {@link #stream} ladder: AuthHook keeps its
         * cause, NodeExecution keeps its error code, anything else becomes 101745.
         *
         * @param e original failure
         * @return failure to surface to the consumer
         */
        private RuntimeException wrapStreamFailure(RuntimeException e) {
            if (e instanceof AuthHookException || e instanceof NodeExecutionException) {
                return e;
            }
            return FlowApiErrors.of(nodeId, FlowApiStatusCode.WORKFLOW_API_EXECUTE_ERROR, "");
        }
    }

    private Object buildStreamFrame(
            Map<String, Object> processed, List<Map<String, Object>> outputDefs, Map<String, Object> streamingMeta) {
        Object answer = processed.get("answer");
        if (answer instanceof Map<?, ?> am && !am.containsKey(OLD_IR_PLUGIN_RESPONSE)) {
            Map<String, Object> formatted = new LinkedHashMap<>();
            for (Map<String, Object> def : outputDefs) {
                Object id = def.get("id");
                if (id != null) {
                    formatted.put(String.valueOf(id), am.get(String.valueOf(id)));
                }
            }
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put(USER_FIELDS, formatted);
            frame.put("__stream_metadata__", streamingMeta);
            return frame;
        }
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put(USER_FIELDS, answer);
        frame.put("__stream_metadata__", new LinkedHashMap<>(streamingMeta));
        return frame;
    }

    /**
     * Cache finish-frame userFields for {@link #getStreamOutput()} (Python
     * {@code _final_stream_output}).
     *
     * @param finishFrame map with {@code userFields} from {@link #buildFinishFrame}
     */
    private void cacheFinalStreamOutput(Object finishFrame) {
        if (!(finishFrame instanceof Map<?, ?> frame)) {
            return;
        }
        Object uf = frame.get(USER_FIELDS);
        if (uf instanceof Map<?, ?> m) {
            Map<String, Object> copy = new LinkedHashMap<>();
            m.forEach((k, v) -> copy.put(String.valueOf(k), v));
            finalStreamOutput = copy;
        }
    }

    private Object buildFinishFrame(
            StringBuilder finalOutput, List<Map<String, Object>> outputDefs,
            String streamNodeId, String streamNodeType) {
        Map<String, Object> finishMeta = new LinkedHashMap<>();
        finishMeta.put("node_id", streamNodeId);
        finishMeta.put("node_type", streamNodeType);
        finishMeta.put("messages_type", "finish");
        Map<String, Object> formattedRes = new LinkedHashMap<>();
        for (Map<String, Object> def : outputDefs) {
            Object id = def.get("id");
            if (id != null) {
                formattedRes.put(String.valueOf(id), finalOutput.toString());
            }
        }
        Map<String, Object> finish = new LinkedHashMap<>();
        finish.put(USER_FIELDS, formattedRes);
        finish.put("__stream_metadata__", finishMeta);
        return finish;
    }

    private List<Map<String, Object>> itemStreamData(Object item, StringBuilder finalOutput) {
        List<Map<String, Object>> list = new ArrayList<>();
        Object content = tryGetContent(item);
        Map<String, Object> data = new LinkedHashMap<>();
        if (content != null && !str(content).isBlank()) {
            data.put("answer", content);
            data.putAll(getStreamMetadata());
            finalOutput.append(str(content));
        } else {
            data.put("answer", item);
            data.putAll(getStreamMetadata());
            finalOutput.append(str(item));
        }
        list.add(data);
        return list;
    }

    private static Object tryGetContent(Object item) {
        return tryGetContentOpt(item).orElse(null);
    }

    private static Optional<Object> tryGetContentOpt(Object item) {
        if (item == null) {
        return Optional.empty();
    }
        try {
            var m = item.getClass().getMethod("getContent");
            return Optional.ofNullable(m.invoke(item));
        } catch (ReflectiveOperationException ignored) {
            try {
                var f = item.getClass().getField("content");
                return Optional.ofNullable(f.get(item));
            } catch (ReflectiveOperationException ignored2) {
                return Optional.empty();
            }
        }
    }

    private Map<String, Object> getStreamMetadata() {
        if (metadata == WorkflowMetadata.EMPTY) {
            return Map.of();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("node_id", metadata.nodeId());
        m.put("node_name", metadata.nodeName());
        m.put("node_type", metadata.nodeType());
        return m;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> processAndFilterAnswer(Map<String, Object> data, Map<String, Boolean> requiredFields) {
        Object answer = data.get("answer");
        Map<String, Object> streamingResponse = null;
        if (answer instanceof Map<?, ?> am) {
            Map<String, Object> copy = new LinkedHashMap<>();
            am.forEach((k, v) -> copy.put(String.valueOf(k), v));
            streamingResponse = copy;
        } else if (answer instanceof String s) {
            try {
                Map<String, Object> parsed = MAPPER.readValue(s, MAP_TYPE);
                streamingResponse = parsed;
            } catch (JsonProcessingException ignored) {
                // keep null
            }
        } else {
            String.valueOf(Boolean.FALSE);
        }
        if (requiredFields.containsKey(OLD_IR_PLUGIN_RESPONSE) && requiredFields.size() == 1) {
            data.put("answer", answer);
            return data;
        }
        if (streamingResponse == null) {
            data.put("answer", Map.of(OLD_IR_PLUGIN_RESPONSE, str(answer)));
            return data;
        }
        Map<String, Object> filtered = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : streamingResponse.entrySet()) {
            if (Boolean.TRUE.equals(requiredFields.get(e.getKey()))) {
                filtered.put(e.getKey(), e.getValue());
            }
        }
        data.put("answer", filtered);
        return data;
    }

    private Map<String, Boolean> getRequiredOutputFields() {
        Object outputs = userFieldsConf.get("outputs");
        if (!(outputs instanceof List<?> list)) {
            return Map.of();
        }
        Map<String, Boolean> out = new LinkedHashMap<>();
        for (Object o : list) {
            if (o instanceof Map<?, ?> m && m.get("id") != null) {
                out.put(String.valueOf(m.get("id")), bool(m.get("required")));
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> getOutputsListFromConf() {
        Object outputs = userFieldsConf.get("outputs");
        if (!(outputs instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                Map<String, Object> copy = new LinkedHashMap<>();
                m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                out.add(copy);
            }
        }
        return out;
    }

    private boolean errIgnore() {
        Object enable = conf.get(EXCEPTION_ENABLE);
        return enable != null && bool(enable);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> loadJson(Object inputData) {
        if (inputData instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        if (!(inputData instanceof String s)) {
            return Map.of();
        }
        try {
            return MAPPER.readValue(s, MAP_TYPE);
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }

    /**
     * Resolve param catalog from {@code arguments} only (Python {@code convert_ir_to_card} parity).
     *
     * <p>Do not fall back to {@code userFields.inputs}: empty/missing {@code arguments} yields an
     * empty catalog, same as Python {@code ir_data.get("arguments", [])}.
     *
     * @param c node configs
     * @return parsed params, possibly empty
     */
    private static List<FlowApiParam> parseParams(Map<String, Object> c) {
        return parseArgumentParams(c);
    }

    /**
     * Params from {@code configs.arguments} / {@code configs.params}.
     *
     * @param c node configs
     * @return parsed params, possibly empty
     */
    private static List<FlowApiParam> parseArgumentParams(Map<String, Object> c) {
        Object args = c.get("arguments");
        if (!(args instanceof List<?>)) {
            args = c.get("params");
        }
        if (!(args instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        return parseParamList(list);
    }

    private static List<FlowApiParam> parseResponse(Map<String, Object> c) {
        Object resp = c.get("response");
        if (!(resp instanceof List<?> list)) {
            return List.of();
        }
        return parseParamList(list);
    }

    private static List<FlowApiParam> parseParamList(List<?> list) {
        List<FlowApiParam> out = new ArrayList<>();
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                Map<String, Object> copy = new LinkedHashMap<>();
                m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                if (copy.containsKey("id") && !copy.containsKey("name")) {
                    copy.put("name", copy.get("id"));
                }
                out.add(FlowApiParam.fromDict(copy));
            }
        }
        return out;
    }

    private static String urlOf(Map<String, Object> c) {
        if (c == null || c.isEmpty()) {
            return "";
        }
        String top = firstNonBlank(
                str(c.get("url")), str(c.get("endpoint")), str(c.get("path")), str(c.get("plugin_url")));
        if (!top.isBlank()) {
            return top;
        }
        return firstNonBlank(
                nestedUrl(c.get("request_info")),
                nestedUrl(c.get("requestInfo")),
                nestedUrl(c.get("http")),
                nestedUrl(c.get("plugin")));
    }

    /**
     * URL inside a nested Studio request-info map or JSON string.
     *
     * @param raw nested value
     * @return url or empty
     */
    private static String nestedUrl(Object raw) {
        Map<String, Object> m = requestInfoMap(raw);
        if (m.isEmpty()) {
            return "";
        }
        return firstNonBlank(str(m.get("url")), str(m.get("endpoint")), str(m.get("path")));
    }

    /**
     * Parse {@code request_info} as a map or JSON object string.
     *
     * @param raw nested value
     * @return map or empty
     */
    private static Map<String, Object> requestInfoMap(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        if (!(raw instanceof String s)) {
            return Map.of();
        }
        String trimmed = s.trim();
        if (!trimmed.startsWith("{")) {
            return Map.of();
        }
        try {
            return MAPPER.readValue(trimmed, MAP_TYPE);
        } catch (JsonProcessingException ignored) {
            return Map.of();
        }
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

    private static Map<String, Object> userFieldsOf(Map<String, Object> inputs) {
        if (inputs == null) {
            return new LinkedHashMap<>();
        }
        Object uf = inputs.get(USER_FIELDS);
        if (uf instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return new LinkedHashMap<>(inputs);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        if (o == null) {
            return new LinkedHashMap<>();
        }
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        Map<String, Object> wrap = new LinkedHashMap<>();
        wrap.put(OLD_IR_PLUGIN_RESPONSE, o);
        return wrap;
    }

    private static boolean bool(Object o) {
        if (o == null) {
        return false;
    }
        if (o instanceof Boolean b) {
            return b;
        }
        return "true".equalsIgnoreCase(String.valueOf(o));
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
    private static String firstNonBlank(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isBlank()) {
        return v;
    }
        }
        return "";
    }

    /**
     * * Python {@code WorkflowMetadata} subset.
     *
     * @param nodeId nodeId
     * @param nodeType nodeType
     * @param nodeName nodeName
     * @since 0.1.0
     */
    public record WorkflowMetadata(String nodeId, String nodeType, String nodeName) {
        static final WorkflowMetadata EMPTY = new WorkflowMetadata("", "", "");

        static WorkflowMetadata fromConf(Map<String, Object> configs, String fallbackId) {
            Object metaObj = configs.get("metadata");
            Map<String, Object> meta = Map.of();
            if (metaObj instanceof Map<?, ?> m) {
                Map<String, Object> copy = new LinkedHashMap<>();
                m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                meta = copy;
            }
            return new WorkflowMetadata(
                    firstNonBlank(str(meta.get("node_id")), str(configs.get("node_id")), fallbackId),
                    firstNonBlank(
                            str(meta.get("node_type")),
                            str(configs.get("node_type")),
                            str(configs.get("nodeType")),
                            "FlowApi"),
                    firstNonBlank(
                            str(meta.get("node_name")),
                            str(configs.get("node_name")),
                            str(configs.get("name")),
                            fallbackId));
        }
    }

    /**
     * * * Test stub for ainvoke/astream (mirrors patching RestfulApiToolNew).
     */
    public interface TestBridge {
        /**
         * ainvoke.
         *
         * @param apiId apiId
         * @param inputs inputs
         * @param headers headers
         * @return result
         * @since 0.1.0
         */
        Map<String, Object> ainvoke(String apiId, Map<String, Object> inputs, Map<String, String> headers);

        /**
         * astream.
         *
         * @param apiId apiId
         * @param inputs inputs
         * @param headers headers
         * @return result
         * @since 0.1.0
         */
        default Iterator<Object> astream(String apiId, Map<String, Object> inputs, Map<String, String> headers) {
            return Collections.emptyIterator();
        }
    }
}
