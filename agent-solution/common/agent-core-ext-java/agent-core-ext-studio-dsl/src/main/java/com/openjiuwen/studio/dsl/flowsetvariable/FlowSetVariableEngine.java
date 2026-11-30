/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowsetvariable;

import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.state.CommitStateLike;
import com.openjiuwen.core.session.state.WorkflowCommitState;
import com.openjiuwen.core.session.utils.SessionUtils;
import com.openjiuwen.core.workflow.internal.WorkflowRuntimeSession;
import com.openjiuwen.core.workflow.internal.WorkflowSessionSupport;
import com.openjiuwen.studio.dsl.exec.WorkflowVariableScope;
import com.openjiuwen.studio.dsl.flowstart.FlowStartAssignmentSupport;
import com.openjiuwen.studio.dsl.flowstart.FlowStartEngine;
import com.openjiuwen.studio.dsl.store.ConversationValsStore;
import com.openjiuwen.studio.dsl.store.ConversationValsStores;
import com.openjiuwen.studio.dsl.util.PathResolver;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Python {@code LoopSetVariable} / {@code loop_set_variable.py}.
 *
 * <p>Python {@code invoke} returns {@code None}; this engine applies side effects and returns the
 * applied var map for callers that need it (Handler discards and returns empty).
 *
 * @since 2026-08-26
 */
public final class FlowSetVariableEngine {
    /**
     * USER_FIELDS.
     *
     * @since 0.1.0
     */
    public static final String USER_FIELDS = "userFields";

    /**
     * * * Python {@code GLOBAL_REF_PREFIX}.
     */
    public static final String MEMORY_PREFIX = "MEMORY_VARIABLE.";

    /**
     * * * Python {@code MEMORY_VAR_INDICATOR}.
     */
    public static final String MEMORY_VAR_INDICATOR = "memory";

    /**
     * * * Python {@code REDIS_GLOBAL_VALS_NAME}.
     */
    public static final String REDIS_GLOBAL_VALS_NAME = "global.vals";

    /**
     * SESSION_VAR_DEFS.
     *
     * @since 0.1.0
     */
    public static final String SESSION_VAR_DEFS = "_session_var_defs";

    /**
     * REQUEST_KEY.
     *
     * @since 0.1.0
     */
    public static final String REQUEST_KEY = "_REQUEST";

    /**
     * REQUEST_KEY_ALT.
     *
     * @since 0.1.0
     */
    public static final String REQUEST_KEY_ALT = "_request";
    private static final long DEFAULT_CONVERSATION_TTL_SECONDS = 3L * 24 * 3600;

    private final FlowSetVariableConfig config;
    private final WorkflowVariableScope scope;
    private final String workflowId;
    private final ConversationValsStore valsStore;

    /**
     * FlowSetVariableEngine.
     *
     * @param config config
     * @param scope scope
     * @param workflowId workflowId
     * @param valsStore valsStore
     * @since 0.1.0
     */
    public FlowSetVariableEngine(
            FlowSetVariableConfig config,
            WorkflowVariableScope scope,
            String workflowId,
            ConversationValsStore valsStore) {
        this.config = config;
        this.scope = scope;
        this.workflowId = workflowId;
        this.valsStore = valsStore == null ? ConversationValsStores.get() : valsStore;
    }

    /**
     * Apply mappings — Python {@code LoopSetVariable.invoke}.
     *
     * @param inputs inputs
     * @param session session
     * @return applied fields (Handler returns empty for Python {@code None})
     */
    public Map<String, Object> invoke(Map<String, Object> inputs, NodeSessionApi session) {
        Map<String, Object> vars = new LinkedHashMap<>();
        if (scope != null) {
            vars.putAll(scope.snapshot());
        }
        Map<String, Object> inputUserFields = userFieldsOf(inputs);

        Map<String, Object> sessionVarDefs = loadSessionVarDefs(session);
        Map<String, Object> redisPatch = new LinkedHashMap<>();
        Map<String, Object> requestPatch = new LinkedHashMap<>();
        Map<String, Object> globalPatch = new LinkedHashMap<>();

        for (Map.Entry<String, Object> e : config.variableMapping().entrySet()) {
            String left = e.getKey();
            Object right = e.getValue();
            String operator = resolveOperator(left);
            SetVarContext ctx = new SetVarContext(
                    vars,
                    inputUserFields,
                    session,
                    redisPatch,
                    requestPatch,
                    globalPatch,
                    sessionVarDefs);
            applyOne(ctx, left, right, operator);
        }

        if (scope != null) {
            scope.putAll(vars);
        }
        persistLocal(session, vars);
        persistGlobal(session, globalPatch);
        persistRequest(session, requestPatch);
        persistRedis(session, inputs, sessionVarDefs, redisPatch);

        return vars;
    }

    private String resolveOperator(String left) {
        Map<String, String> ops = config.operatorMapping();
        String op = ops.get(left);
        if (op != null) {
            return op;
        }
        String stripped = stripRef(left);
        return ops.getOrDefault(stripped, ops.getOrDefault("${" + stripped + "}", ""));
    }

    private record SetVarContext(
            Map<String, Object> vars,
            Map<String, Object> inputUserFields,
            NodeSessionApi session,
            Map<String, Object> redisPatch,
            Map<String, Object> requestPatch,
            Map<String, Object> globalPatch,
            Map<String, Object> sessionVarDefs) {}

    private static String resolveLeftRef(String left) {
        String leftRefStr = SessionUtils.extractOriginKey(left);
        if (leftRefStr == null || leftRefStr.isBlank()) {
            leftRefStr = stripRef(left);
        }
        return leftRefStr;
    }

    private void applyOne(
            SetVarContext ctx,
            String left,
            Object right,
            String operator) {
        if (left == null || left.isBlank()) {
            return;
        }
        String leftRefStr = resolveLeftRef(left);
        Object value = generateValue(ctx.vars(), ctx.inputUserFields(), ctx.session(), right);

        // MEMORY_VARIABLE.* → update_global (Python); bare prefix accepted for Studio settings IR
        if (leftRefStr.startsWith(MEMORY_PREFIX)) {
            applyMemoryPrefixWrite(ctx, left, leftRefStr, value, operator);
            return;
        }

        // ${_request.xxx} — Studio/SubWorkflow global_state bucket (legacy REQUEST_VARIABLES path)
        if (leftRefStr.startsWith("_request.") || leftRefStr.startsWith("_REQUEST.")) {
            value = applyOperator(ctx, left, value, operator, false);
            String reqName = leftRefStr.substring(leftRefStr.indexOf('.') + 1);
            ctx.requestPatch().put(reqName, value);
            ctx.vars().put(reqName, value);
            ctx.vars().put(leftRefStr, value);
            return;
        }

        applyPathWrite(ctx, left, leftRefStr, value, operator);
    }

    private void applyMemoryPrefixWrite(
            SetVarContext ctx, String left, String leftRefStr, Object value, String operator) {
        Object written = applyOperator(ctx, left, value, operator, true);
        ctx.globalPatch().put(leftRefStr, written);
        String varName = leftRefStr.substring(MEMORY_PREFIX.length());
        ctx.vars().put(leftRefStr, written);
        ctx.vars().put(varName, written);
        if (ctx.sessionVarDefs().containsKey(varName)) {
            ctx.redisPatch().put(varName, sanitizePersistedValue(written));
        }
    }

    private void applyPathWrite(
            SetVarContext ctx, String left, String leftRefStr, Object value, String operator) {
        String[] keys = leftRefStr.split("\\.", -1);
        if (keys.length == 0 || (keys.length == 1 && keys[0].isBlank())) {
            throw new IllegalArgumentException("key[" + left + "] not supported format");
        }

        Object written = applyOperator(ctx, left, value, operator, false);
        Object outputData = generateOutput(slice(keys, 1), written);

        String simple = keys[keys.length - 1];
        ctx.vars().put(simple, written);
        ctx.vars().put(leftRefStr, written);
        if (keys.length == 1) {
            ctx.vars().put(keys[0], written);
        }

        // Studio left = node_start.memory.X (or userFields.memory.X): also mirror to MEMORY_VARIABLE
        // so refs rewritten at assemble (and Python-style global reads) observe the write.
        studioMemoryVarName(keys).ifPresent(memoryVar -> {
            ctx.globalPatch().put(MEMORY_PREFIX + memoryVar, written);
            ctx.vars().put(MEMORY_PREFIX + memoryVar, written);
            if (ctx.sessionVarDefs().containsKey(memoryVar)) {
                ctx.redisPatch().put(memoryVar, sanitizePersistedValue(written));
            }
        });

        if (isSessionVar(leftRefStr, ctx.sessionVarDefs(), keys)) {
            Object redisVal = extractMemoryValue(outputData, simple);
            Object toStore = redisVal == null ? written : redisVal;
            ctx.redisPatch().put(simple, sanitizePersistedValue(toStore));
        }

        // Python loop_set_variable.invoke: for a ref target node_id.rest.…, write the nested
        // output map into the ROOT session's io bucket for node_id
        // (NodeSession(root_session, node_id).state().set_outputs(output_data)). This is how a
        // loop body setVariable updates ${<loop>.intermediateLoopVar.x}: core's OutputCallback
        // resolves the loop output from that bucket, and the parent workflow reads the loop's
        // userFields from it (dryrun case28 endFlag → outer internFlag branch).
        if (keys.length >= 2 && outputData instanceof Map<?, ?> nodeOutput
                && !"node_start".equals(keys[0])) {
            writeNodeOutputs(ctx.session(), keys[0], nodeOutput);
        }
    }

    private static void writeNodeOutputs(
            NodeSessionApi session, String nodeId, Map<?, ?> outputData) {
        if (session == null || nodeId == null || nodeId.isBlank()) {
            return;
        }
        try {
            BaseSession inner = session.getInner();
            if (inner == null) {
                return;
            }
            BaseSession root = WorkflowSessionSupport.parentOrSelf(inner);
            Map<String, Object> typedOutput = new LinkedHashMap<>();
            outputData.forEach((k, v) -> typedOutput.put(String.valueOf(k), v));
            WorkflowCommitState state = WorkflowSessionSupport.workflowState(root);
            if (state != null && root instanceof WorkflowRuntimeSession runtime) {
                CommitStateLike ioState = state.getIoState();
                if (ioState != null) {
                    String target = targetExecutableId(runtime, nodeId);
                    Map<String, Object> wrapped = new LinkedHashMap<>();
                    wrapped.put(target, typedOutput);
                    ioState.updateById(target, wrapped);
                    state.commit();
                    return;
                }
            }
            BaseSession nodeSession =
                    root instanceof WorkflowRuntimeSession runtime
                            && nodeId.equals(WorkflowSessionSupport.componentId(runtime))
                            ? root
                            : WorkflowRuntimeSession.nodeSession(root, nodeId);
            WorkflowSessionSupport.setOutputs(nodeSession, typedOutput);
            if (state != null) {
                state.commit();
            }
        } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock / incomplete session
        }
    }

    private static String targetExecutableId(WorkflowRuntimeSession rootSession, String nodeId) {
        String executableId = rootSession.executableId();
        String componentId = WorkflowSessionSupport.componentId(rootSession);
        if (nodeId != null
                && (nodeId.equals(componentId)
                || nodeId.equals(executableId)
                || (executableId != null && executableId.endsWith("." + nodeId)))) {
            return executableId == null || executableId.isBlank() ? nodeId : executableId;
        }
        if (executableId == null || executableId.isBlank()) {
            return nodeId;
        }
        return executableId + "." + nodeId;
    }

    /**
     * Extract memory variable name from Studio paths {@code node_start.memory.X} or
     * {@code node_start.userFields.memory.X}.
     *
     * @param keys dotted path segments
     * @return memory var name when the path is a Studio start-node memory ref
     */
    static Optional<String> studioMemoryVarName(String[] keys) {
        if (keys == null || keys.length < 3 || !"node_start".equals(keys[0])) {
            return Optional.empty();
        }
        if (MEMORY_VAR_INDICATOR.equals(keys[1])) {
            return Optional.of(keys[keys.length - 1]);
        }
        if (USER_FIELDS.equals(keys[1])
                && keys.length >= 4
                && MEMORY_VAR_INDICATOR.equals(keys[2])) {
            return Optional.of(keys[keys.length - 1]);
        }
        return Optional.empty();
    }

    private Object applyOperator(
            SetVarContext ctx,
            String left,
            Object rightValue,
            String operator,
            boolean memoryGlobal) {
        String leftRefStr = resolveLeftRef(left);
        String op = operator == null ? "" : operator;
        return switch (op) {
            case "increment" ->
                    toLong(readCurrent(ctx, left, memoryGlobal)) + 1;
            case "decrement" ->
                    toLong(readCurrent(ctx, left, memoryGlobal)) - 1;
            case "empty" -> null;
            case "empty_str" -> "";
            case "empty_arr" -> List.of();
            default -> rightValue;
        };
    }

    /**
     * Current value for increment/decrement.
     *
     * <p>Python uses {@code generate_value(session, left)} when {@code left} is a {@code ${...}} ref;
     * Studio IR often uses bare keys ({@code "n"}), which must be read from vars/scope.
     *
     * @param ctx ctx
     * @param left left
     * @param memoryGlobal memoryGlobal
     * @return result
     * @since 0.1.0
     */
    private static Object readCurrent(
            SetVarContext ctx,
            String left,
            boolean memoryGlobal) {
        String leftRefStr = resolveLeftRef(left);
        Map<String, Object> vars = ctx.vars();
        Map<String, Object> inputUserFields = ctx.inputUserFields();
        NodeSessionApi session = ctx.session();
        if (memoryGlobal) {
            return firstNonNull(java.util.Arrays.asList(
                    sessionGlobal(session, leftRefStr),
                    vars.get(leftRefStr),
                    vars.get(simpleName(leftRefStr))));
        }
        if (SessionUtils.isRefPath(left)) {
            return generateValue(vars, inputUserFields, session, left);
        }
        return firstNonNull(java.util.Arrays.asList(
                vars.get(leftRefStr),
                lookupInput(inputUserFields, leftRefStr),
                vars.get(simpleName(leftRefStr)),
                lookupInput(inputUserFields, simpleName(leftRefStr)),
                vars.get(left)));
    }

    private static String simpleName(String ref) {
        if (ref == null) {
        return "";
    }
        return ref.contains(".") ? ref.substring(ref.lastIndexOf('.') + 1) : ref;
    }

    /**
     * Python {@code LoopSetVariableComponent.generate_value}.
     *
     * @param vars vars
     * @param session session
     * @param value value
     * @return result
     * @since 0.1.0
     */
    static Object generateValue(Map<String, Object> vars, NodeSessionApi session, Object value) {
        return generateValue(vars, Map.of(), session, value);
    }

    /**
     * Python {@code LoopSetVariableComponent.generate_value}.
     *
     * <p>When {@code value} is a {@code ${…}} ref: resolve from session global, then vars /
     * inputUserFields. On miss return {@code null} (Python {@code get_global_state} → {@code None}),
     * never the unresolved template literal — writing {@code "${…}"} into Redis caused onsite
     * TASK_STATE_FAILED / {@code json.loads} failures. Strings that are not whole-string refs
     * are returned unchanged.
     *
     * @param vars vars
     * @param inputUserFields inputUserFields
     * @param session session
     * @param value value
     * @return resolved value, or {@code null} when a ref cannot be resolved
     * @since 0.1.0
     */
    static Object generateValue(
            Map<String, Object> vars, Map<String, Object> inputUserFields, NodeSessionApi session, Object value) {
        if (value instanceof String s && SessionUtils.isRefPath(s)) {
            // Exact whole-string refs: resolve via global / io_state / vars; miss → null (M13).
            return resolveRefValue(vars, inputUserFields, session, SessionUtils.extractOriginKey(s));
        }
        if (value instanceof String s) {
            String t = s.trim();
            if (t.startsWith("${") && t.endsWith("}")) {
                Object resolved = resolveRefValue(vars, inputUserFields, session, stripRef(t));
                // Padded "${...}" is not an oracle ref path (is_ref_path never trims, so Python
                // returns the raw string): keep the literal fallback on miss — only exact
                // whole-string refs resolve to null (Python None) per M13 / a30a5f1f2.
                return resolved != null ? resolved : value;
            }
        }
        return value;
    }

    /**
     * Resolve {@code ${node_start.systemFields.query}} etc.: global (incl. core io_state fallback),
     * then dump/io_state path, then local vars / inputUserFields. Blank strings are treated as miss
     * so resume paths do not persist an emptied query into session memory.
     *
     * @param vars local vars
     * @param inputUserFields node inputs
     * @param session session
     * @param ref stripped ref path
     * @return resolved value or null
     */
    static Object resolveRefValue(
            Map<String, Object> vars, Map<String, Object> inputUserFields, NodeSessionApi session, String ref) {
        Object g = sessionGlobal(session, ref);
        if (!blankRefValue(g)) {
            return g;
        }
        Optional<Object> fromIo = resolveFromIoState(session, ref);
        if (fromIo.isPresent() && !blankRefValue(fromIo.get())) {
            return fromIo.get();
        }
        return lookupVar(vars, inputUserFields, ref);
    }

    /**
     * Direct io_state / dump lookup when {@code getGlobalState} miss or blank (host / resume gaps).
     *
     * @param session session
     * @param ref dotted path e.g. {@code node_start.systemFields.query}
     * @return value when present in io_state
     */
    static Optional<Object> resolveFromIoState(NodeSessionApi session, String ref) {
        if (session == null || ref == null || ref.isBlank()) {
            return Optional.empty();
        }
        Map<String, Object> io = FlowStartEngine.readIoState(session);
        if (io.isEmpty()) {
            return Optional.empty();
        }
        return PathResolver.get(io, ref);
    }

    private static boolean blankRefValue(Object v) {
        if (v == null) {
            return true;
        }
        return v instanceof String s && s.isBlank();
    }

    private static Object lookupVar(Map<String, Object> vars, Map<String, Object> inputUserFields, String ref) {
        if (vars.containsKey(ref)) {
        return vars.get(ref);
    }
        Object fromInput = lookupInput(inputUserFields, ref);
        if (fromInput != null) {
            return fromInput;
        }
        // Sibling-node refs (${node_x.userFields.y}) may live in a node-scoped bag carried by
        // the loop body frame; resolve the dotted path before falling back to the leaf key.
        Optional<Object> nestedInput = PathResolver.get(inputUserFields, ref);
        if (nestedInput.isPresent()) {
            return nestedInput.get();
        }
        String simple = ref.contains(".") ? ref.substring(ref.lastIndexOf('.') + 1) : ref;
        if (vars.containsKey(simple)) {
            return vars.get(simple);
        }
        return lookupInput(inputUserFields, simple);
    }

    private static Object lookupInput(Map<String, Object> inputUserFields, String key) {
        return lookupInputOpt(inputUserFields, key).orElse(null);
    }

    private static Optional<Object> lookupInputOpt(Map<String, Object> inputUserFields, String key) {
        if (inputUserFields == null || key == null || key.isBlank()) {
        return Optional.empty();
    }
        return Optional.ofNullable(inputUserFields.get(key));
    }

    /**
     * Python {@code LoopSetVariableComponent.generate_output}.
     *
     * @param keys keys
     * @param value value
     * @return result
     * @since 0.1.0
     */

    @SuppressWarnings("unchecked")
    static Object generateOutput(String[] keys, Object value) {
        Object output = value;
        for (int i = keys.length - 1; i >= 0; i--) {
            Map<String, Object> nested = new LinkedHashMap<>(1);
            nested.put(keys[i], output);
            output = nested;
        }
        return output;
    }

    static boolean isSessionVar(String leftRefStr, Map<String, Object> sessionVarDefs, String[] keys) {
        if (sessionVarDefs == null || sessionVarDefs.isEmpty()) {
        return false;
    }
        if (keys.length >= 4 && MEMORY_VAR_INDICATOR.equals(keys[2])) {
            return sessionVarDefs.containsKey(keys[keys.length - 1]);
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Object extractMemoryValue(Object outputData, String varName) {
        if (!(outputData instanceof Map<?, ?> od)) {
        return outputData;
    }
        Object uf = od.get(USER_FIELDS);
        if (uf instanceof Map<?, ?> ufm) {
            Object memory = ufm.get(MEMORY_VAR_INDICATOR);
            if (memory instanceof Map<?, ?> mm) {
                return mm.get(varName);
            }
        }
        Object direct = od.get(varName);
        return direct != null ? direct : od;
    }

    private void persistRedis(
            NodeSessionApi session,
            Map<String, Object> inputs,
            Map<String, Object> sessionVarDefs,
            Map<String, Object> redisPatch) {
        if (redisPatch.isEmpty() || sessionVarDefs.isEmpty()) {
            return;
        }
        // L1#21 / oracle loop_set_variable._save_to_redis: skip when workflow_id blank
        // (never use a fake "wf" key that cross-pollutes conversations).
        if (workflowId == null || workflowId.isBlank()) {
            return;
        }
        String conversationId = resolveConversationId(inputs, session);
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        String key = redisKey(workflowId, conversationId);
        Map<String, Object> merged = new LinkedHashMap<>();
        try {
            Map<String, Object> old = valsStore.getMap(key);
            if (old != null) {
                merged.putAll(old);
            }
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // soft-fail like Python
        }
        merged.putAll(redisPatch);
        try {
            valsStore.setMap(key, merged, conversationTtlSeconds());
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // soft-fail
        }
    }

    static String redisKey(String workflowId, String conversationId) {
        return REDIS_GLOBAL_VALS_NAME + "." + workflowId + "." + conversationId;
    }
    static long conversationTtlSeconds() {
        String env = System.getenv("CONVERSATION_VARIABLE_STORE_TIME");
        if (env == null || env.isBlank()) {
            env = System.getProperty("studio.dsl.conversation.ttl.seconds");
        }
        if (env == null || env.isBlank()) {
            return DEFAULT_CONVERSATION_TTL_SECONDS;
        }
        try {
            return Long.parseLong(env.trim());
        } catch (NumberFormatException e) {
            return DEFAULT_CONVERSATION_TTL_SECONDS;
        }
    }

    private static void persistGlobal(NodeSessionApi session, Map<String, Object> globalPatch) {
        if (session == null || globalPatch.isEmpty()) {
        return;
    }
        try {
            // LinkedHashMap copy, not Map.copyOf: a null value (unresolved ref / "empty" operator)
            // is legal here and must reach the SDK state update (Python writes None). Map.copyOf
            // rejects null values and would drop the whole batch, losing sibling variables too.
            session.updateGlobalState(new LinkedHashMap<>(globalPatch));
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock
        }
    }

    @SuppressWarnings("unchecked")
    private static void persistRequest(NodeSessionApi session, Map<String, Object> requestPatch) {
        if (session == null || requestPatch.isEmpty()) {
        return;
    }
        try {
            Map<String, Object> merged = new LinkedHashMap<>();
            Object existing = session.getGlobalState(REQUEST_KEY);
            if (!(existing instanceof Map<?, ?>)) {
                existing = session.getGlobalState(REQUEST_KEY_ALT);
            }
            if (existing instanceof Map<?, ?> m) {
                m.forEach((k, v) -> merged.put(String.valueOf(k), v));
            }
            merged.putAll(requestPatch);
            session.updateGlobalState(Map.of(REQUEST_KEY, merged, REQUEST_KEY_ALT, merged));
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock
        }
    }

    private static void persistLocal(NodeSessionApi session, Map<String, Object> vars) {
        if (session == null) {
        return;
    }
        try {
            // LinkedHashMap copy, not Map.copyOf: a null value (unresolved ref / "empty" operator)
            // is legal here and must reach the SDK state update (Python writes None). Map.copyOf
            // rejects null values and would drop the whole batch, losing sibling variables too.
            session.updateState(new LinkedHashMap<>(vars));
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> loadSessionVarDefs(NodeSessionApi session) {
        if (session == null) {
            return Map.of();
        }
        try {
            Object defs = session.getGlobalState(SESSION_VAR_DEFS);
            if (defs instanceof Map<?, ?> m) {
                Map<String, Object> out = new LinkedHashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock
        }
        return Map.of();
    }

    private static String resolveConversationId(Map<String, Object> inputs, NodeSessionApi session) {
        Map<String, Object> uf = userFieldsOf(inputs);
        Object c = uf.get("conversationId");
        if (c != null && !String.valueOf(c).isBlank()) {
            return String.valueOf(c);
        }
        if (inputs != null && inputs.get("conversationId") != null) {
            return String.valueOf(inputs.get("conversationId"));
        }
        if (session != null) {
            try {
                Object g = session.getGlobalState("conversationId");
                if (g != null && !String.valueOf(g).isBlank()) {
                    return String.valueOf(g);
                }
                String s = session.getSessionId();
                if (s != null && !s.isBlank()) {
                    return s;
                }
                        } catch (IllegalStateException | ClassCastException
                    | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
                // mock
            }
        }
        return "";
    }

    static Map<String, Object> userFieldsOf(Map<String, Object> inputs) {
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

    static String stripRef(String left) {
        String s = left.trim();
        if (s.startsWith("${") && s.endsWith("}")) {
            return s.substring(2, s.length() - 1);
        }
        return s;
    }

    /**
     * Never persist an unresolved {@code ${…}} template into conversation Redis (onsite pollution).
     *
     * @param value candidate redis value
     * @return {@code null} when value is a whole-string ref template; otherwise value
     */
    public static Object sanitizePersistedValue(Object value) {
        return sanitizePersistedValueOpt(value).orElse(null);
    }

    private static Optional<Object> sanitizePersistedValueOpt(Object value) {
        if (FlowStartAssignmentSupport.isRefTemplate(value)) {
            return Optional.empty();
        }
        return Optional.ofNullable(value);
    }

    private static Object sessionGlobal(NodeSessionApi session, String key) {
        return sessionGlobalOpt(session, key).orElse(null);
    }

    private static Optional<Object> sessionGlobalOpt(NodeSessionApi session, String key) {
        if (session == null || key == null) {
        return Optional.empty();
    }
        try {
            return Optional.ofNullable(session.getGlobalState(key));
        } catch (NullPointerException | ClassCastException
            | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
            return Optional.empty();
        }
    }

    private static Object firstNonNull(List<?> values) {
        return firstNonNullOpt(values).orElse(null);
    }

    private static Optional<Object> firstNonNullOpt(List<?> values) {
        for (Object v : values) {
            if (v != null) {
                return Optional.ofNullable(v);
            }
        }
        return Optional.empty();
    }

    private static String[] slice(String[] keys, int from) {
        if (from >= keys.length) {
            return new String[0];
        }
        String[] out = new String[keys.length - from];
        System.arraycopy(keys, from, out, 0, out.length);
        return out;
    }

    private static long toLong(Object v) {
        if (v instanceof Number n) {
        return n.longValue();
    }
        if (v == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
