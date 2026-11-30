/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowstart;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.control.SubRequestScope;
import com.openjiuwen.studio.dsl.store.ConversationValsStore;
import com.openjiuwen.studio.dsl.util.DeepCopies;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;

/**
 * Strict 1:1 with Python {@code jiuwen/extension/workflow_node/start.py} {@code Start.invoke}.
 *
 * <p>Studio host adaptations (documented): {@code userFields} unwrap; {@code buildWorkflowId} fallback;
 * {@code ConversationValsStore} instead of Redis client; no native {@code set_outputs} — writes
 * {@code MEMORY_VARIABLE.*} / node state best-effort.
 *
 * <p>Hardening vs Python start.py: session-var {@code default_value} that is a {@code ${…}} ref is
 * resolved against Start userFields before seeding {@code memory} / {@code MEMORY_VARIABLE}; miss
 * → {@code null} (never seed the template literal).
 *
 * @since 2026-08-26
 */
public final class FlowStartEngine {
    private final FlowStartConfig config;
    private final String buildWorkflowId;
    private final ConversationValsStore valsStore;

    /**
     * FlowStartEngine.
     *
     * @param nodeId nodeId
     * @param config config
     * @param buildWorkflowId buildWorkflowId
     * @param valsStore valsStore
     * @since 0.1.0
     */
    public FlowStartEngine(
            String nodeId, FlowStartConfig config, String buildWorkflowId, ConversationValsStore valsStore) {
        this.config = config == null ? FlowStartConfig.fromNodeConfigs(Map.of(), nodeId) : config;
        this.buildWorkflowId = buildWorkflowId;
        this.valsStore = valsStore;
    }

    /**
     * Python {@code Start.invoke}.
     *
     * @param inputs invoke inputs (may wrap {@code userFields})
     * @param session session
     * @return assembled output map ({@code systemFields}/{@code userFields}/{@code memory})
     */
    public Map<String, Object> invoke(Map<String, Object> inputs, NodeSessionApi session) {
        Map<String, Object> configs = config.raw();
        Map<String, Object> in = inputs == null ? Map.of() : inputs;
        Map<String, Object> working = workingInputs(in);

        FlowStartAssignmentSupport.validateRequired(configs, working);
        Map<String, Object> inputsWithDefaults = FlowStartAssignmentSupport.fillDefaults(configs, working);

        String workflowId = resolveWorkflowId(in, session);
        String conversationId = resolveConversationId(in, session);

        Object assignmentInputs = FlowStartAssignmentSupport.assignmentInputs(configs);
        Map<String, Object> rawSessionVarDefs =
                FlowStartAssignmentSupport.extractSessionVarDefs(assignmentInputs);
        // Resolve ${…} default_value against host userFields before memory / MEMORY_VARIABLE seed.
        Map<String, Object> sessionVarDefs =
                FlowStartAssignmentSupport.resolveDefaultValueRefs(rawSessionVarDefs, inputsWithDefaults);

        if (session != null && !sessionVarDefs.isEmpty()) {
            session.updateGlobalState(Map.of("_session_var_defs", sessionVarDefs));
        }

        Map<String, Object> redisSessionVars =
                loadRedisSessionVars(workflowId, conversationId, sessionVarDefs);
        // Python Start.invoke: _user_input_memory_var(inputs) reads the RAW invoke bag's
        // global_variables. Sub-workflows receive memory/userFields folded into that globals view
        // (sub_workflow._build_invoke_params); reading the userFields-only working map loses it.
        Map<String, Object> userInputMemory = FlowStartAssignmentSupport.userInputMemoryVar(in);
        Map<String, Object> memory = new LinkedHashMap<>(sessionVarDefs);
        memory.putAll(redisSessionVars);
        memory.putAll(userInputMemory);
        fillFromLiveMemory(session, assignmentInputs, memory, redisSessionVars);

        publishSessionMemory(session, configs, assignmentInputs, inputsWithDefaults, memory);
        if (!userInputMemory.isEmpty()) {
            saveRedisSessionVars(workflowId, conversationId, sessionVarDefs, userInputMemory);
        }

        Map<String, Object> assembled = assembleOutput(inputsWithDefaults, in, session);
        assembled.put("memory", memory);
        return assembled;
    }

    /**
     * Python sub-workflow Start parity: the child's {@code global_variables} carries the
     * caller's live session memory, so a memory variable the child declares but does not
     * receive in this invocation keeps its current value instead of being reset to the
     * preDefinedFields default.
     *
     * <p>Without this a child whose composite omits the {@code memory} input mapping (e.g.
     * RemittanceConfirmationWorkflow) wrote {@code MEMORY_VARIABLE.amount_ext = null} and
     * erased the amount status the transfer check reads on the next turn (dryrun case13
     * turn 5). Redis values are the fallback when the shared global state has no entry.</p>
     *
     * @param session Start node session (shared global state)
     * @param assignmentInputs preDefinedFields.inputs
     * @param memory merged memory map (mutated in place)
     * @param redisSessionVars session vars loaded from the conversation store
     */
    private static void fillFromLiveMemory(
            NodeSessionApi session,
            Object assignmentInputs,
            Map<String, Object> memory,
            Map<String, Object> redisSessionVars) {
        if (session == null) {
            return;
        }
        for (String key : FlowStartAssignmentSupport.predefinedMemoryKeys(assignmentInputs)) {
            if (memory.get(key) != null) {
                continue;
            }
            Object live = null;
            try {
                live = session.getGlobalState("MEMORY_VARIABLE." + key);
            } catch (IllegalStateException | ClassCastException
                    | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
                // mock / incomplete session: fall back to Redis
            }
            Object value = live != null ? live : redisSessionVars.get(key);
            if (value != null) {
                memory.put(key, value);
            }
        }
    }

    /**
     * Best-effort: node state userFields.memory, MEMORY_VARIABLE.*, start_user_fields.
     *
     * @param session session (nullable)
     * @param configs Start configs
     * @param assignmentInputs preDefinedFields.inputs
     * @param inputsWithDefaults filled user fields
     * @param memory merged memory map
     */
    private void publishSessionMemory(
            NodeSessionApi session,
            Map<String, Object> configs,
            Object assignmentInputs,
            Map<String, Object> inputsWithDefaults,
            Map<String, Object> memory) {
        if (session == null) {
            return;
        }
        Map<String, Object> ufWithMemory = new LinkedHashMap<>(inputsWithDefaults);
        ufWithMemory.put("memory", memory);
        // Python set_outputs({userFields: {...memory}}); NodeSessionApi has no set_outputs — best-effort
        try {
            session.updateState(Map.of("userFields", ufWithMemory));
        } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // soft
        }
        Map<String, Object> memoryGlobal = buildPredefinedMemoryGlobal(assignmentInputs, memory);
        if (!memoryGlobal.isEmpty()) {
            session.updateGlobalState(memoryGlobal);
        }
        Map<String, Object> startUserFields =
                FlowStartAssignmentSupport.startUserFieldsFromOutputs(configs);
        if (!startUserFields.isEmpty()) {
            session.updateGlobalState(Map.of("start_user_fields", startUserFields));
        }
    }

    private static Map<String, Object> buildPredefinedMemoryGlobal(
            Object assignmentInputs, Map<String, Object> memory) {
        Map<String, Object> memoryGlobal = new LinkedHashMap<>();
        Set<String> predefinedKeys = FlowStartAssignmentSupport.predefinedMemoryKeys(assignmentInputs);
        memory.forEach((k, v) -> {
            if (predefinedKeys.contains(k)) {
                memoryGlobal.put("MEMORY_VARIABLE." + k, v);
            }
        });
        return memoryGlobal;
    }

    static Map<String, Object> workingInputs(Map<String, Object> inputs) {
        Object uf = inputs.get(FlowStartAssignmentSupport.USER_FIELDS);
        if (uf instanceof Map<?, ?> m) {
            return FlowStartAssignmentSupport.stringKeyed(m);
        }
        Map<String, Object> flat = new LinkedHashMap<>(inputs);
        flat.remove(FlowStartAssignmentSupport.SYSTEM_FIELDS);
        flat.remove(FlowStartAssignmentSupport.USER_FIELDS);
        return flat;
    }

    String resolveWorkflowId(Map<String, Object> inputs, NodeSessionApi session) {
        // Python: get_workflow_param(workflow_id) → session.get_workflow_id() → global_variables.appId
        if (session != null) {
            Object gs = session.getGlobalState("workflow_id");
            if (gs != null && !String.valueOf(gs).isBlank()) {
                return String.valueOf(gs);
            }
            try {
                String wid = session.getWorkflowId();
                if (wid != null && !wid.isBlank()) {
                    return wid;
                }
                        } catch (IllegalStateException | ClassCastException
                    | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
                // mock
            }
        }
        Object fromGlobal = readGlobalVar(inputs, "appId");
        if (fromGlobal != null && !String.valueOf(fromGlobal).isBlank()) {
            return String.valueOf(fromGlobal);
        }
        // Studio host: NodeBuildContext.workflowId fallback
        if (buildWorkflowId != null && !buildWorkflowId.isBlank()) {
            return buildWorkflowId;
        }
        return "";
    }

    String resolveConversationId(Map<String, Object> inputs, NodeSessionApi session) {
        // Python: get_workflow_param(conversation_id) → session.get_session_id() → global_variables.conversationId
        if (session != null) {
            Object gs = session.getGlobalState("conversation_id");
            if (gs != null && !String.valueOf(gs).isBlank()) {
                return String.valueOf(gs);
            }
            try {
                String sid = session.getSessionId();
                if (sid != null && !sid.isBlank()) {
                    return sid;
                }
                        } catch (IllegalStateException | ClassCastException
                    | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
                // mock
            }
        }
        Object fromGlobal = readGlobalVar(inputs, "conversationId");
        if (fromGlobal != null && !String.valueOf(fromGlobal).isBlank()) {
            return String.valueOf(fromGlobal);
        }
        Object top = inputs.get("conversationId");
        return top == null ? "" : String.valueOf(top);
    }

    private static Object readGlobalVar(Map<String, Object> inputs, String key) {
        return readGlobalVarOpt(inputs, key).orElse(null);
    }

    private static Optional<Object> readGlobalVarOpt(Map<String, Object> inputs, String key) {
        Object gv = inputs.get("global_variables");
        if (gv instanceof Map<?, ?> m && m.get(key) != null) {
            return Optional.ofNullable(m.get(key));
        }
        Object uf = inputs.get(FlowStartAssignmentSupport.USER_FIELDS);
        if (uf instanceof Map<?, ?> ufm) {
            Object nested = ufm.get("global_variables");
            if (nested instanceof Map<?, ?> m2) {
                return Optional.ofNullable(m2.get(key));
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code _get_redis_session_vars}: empty store → {@code {}}; when present, fill missing keys
     * from {@code valuesDefine} defaults.
     *
     * <p>Polluted legacy values that are whole-string {@code ${…}} templates are treated as miss and
     * fall back to the already-resolved default (may be {@code null}) — never re-seed the template.
     *
     * @param workflowId workflowId
     * @param conversationId conversationId
     * @param valuesDefine valuesDefine (defaults already ref-resolved by caller)
     * @return result
     * @since 0.1.0
     */
    Map<String, Object> loadRedisSessionVars(
            String workflowId, String conversationId, Map<String, Object> valuesDefine) {
        if (blank(workflowId) || blank(conversationId) || valuesDefine == null || valuesDefine.isEmpty()) {
            return Map.of();
        }
        if (valsStore == null) {
            return Map.of();
        }
        Map<String, Object> stored =
                valsStore.getMap(FlowStartAssignmentSupport.redisKey(workflowId, conversationId));
        if (stored == null || stored.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        valuesDefine.forEach((k, def) -> out.put(k, preferStoredOrDefault(stored, k, def)));
        return out;
    }

    /**
     * Prefer Redis value unless missing or a whole-string {@code ${…}} template (legacy pollution).
     *
     * @param stored redis map
     * @param key session var id
     * @param resolvedDefault already-resolved default (may be null)
     * @return stored value or resolved default
     */
    static Object preferStoredOrDefault(Map<String, Object> stored, String key, Object resolvedDefault) {
        if (stored == null || !stored.containsKey(key)) {
            return resolvedDefault;
        }
        Object storedVal = stored.get(key);
        if (FlowStartAssignmentSupport.isRefTemplate(storedVal)) {
            return resolvedDefault;
        }
        return storedVal;
    }

    void saveRedisSessionVars(
            String workflowId,
            String conversationId,
            Map<String, Object> valuesDefine,
            Map<String, Object> memoryVars) {
        if (blank(workflowId)
                || blank(conversationId)
                || valuesDefine == null
                || valuesDefine.isEmpty()
                || valsStore == null) {
        return;
    }
        String key = FlowStartAssignmentSupport.redisKey(workflowId, conversationId);
        Map<String, Object> newVars = new LinkedHashMap<>();
        for (String k : valuesDefine.keySet()) {
            if (memoryVars.containsKey(k)) {
                newVars.put(k, memoryVars.get(k));
            }
        }
        // Python: old_values = _get_redis_session_vars(...); only merge when old_values non-empty
        Map<String, Object> oldFiltered = loadRedisSessionVars(workflowId, conversationId, valuesDefine);
        if (!oldFiltered.isEmpty()) {
            Map<String, Object> merged = new LinkedHashMap<>(oldFiltered);
            merged.putAll(newVars);
            newVars = merged;
        }
        valsStore.setMap(key, newVars, FlowStartAssignmentSupport.conversationTtlSeconds());
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> assembleOutput(
            Map<String, Object> inputsWithDefaults, Map<String, Object> rawInputs, NodeSessionApi session) {
        Map<String, Object> inputsCopy = new LinkedHashMap<>(inputsWithDefaults);
        inputsCopy.remove("sys");

        Map<String, Object> envs = readRequestVars(session);
        for (Map.Entry<String, Object> e : envs.entrySet()) {
            String k = e.getKey();
            if (!inputsCopy.containsKey(k) || inputsCopy.get(k) == null) {
                inputsCopy.put(k, e.getValue());
            }
        }

        Map<String, Object> ioState = readIoState(session);
        Map<String, Object> sys = buildSys(ioState, session, inputsCopy);
        Object resolvedQuery = resolveQuery(inputsCopy, ioState, rawInputs);

        Object dialogueHistory = ioState.get("dialogueHistory");
        if (!(dialogueHistory instanceof List<?>)) {
            dialogueHistory = List.of();
        }

        Map<String, Object> systemFields = new LinkedHashMap<>();
        systemFields.put("query", resolvedQuery);
        systemFields.put("dialogueHistory", dialogueHistory);
        systemFields.put("sys", sys);
        // L1#23: top-level history mirrors sys; missing key → empty list (oracle default).
        Object conversationHistory = sys.get("conversationHistory");
        systemFields.put(
                "conversationHistory",
                conversationHistory instanceof List<?> ? conversationHistory : List.of());

        Map<String, Object> wrap = new LinkedHashMap<>();
        wrap.put(FlowStartAssignmentSupport.SYSTEM_FIELDS, systemFields);
        // Studio runner type_convert_outputs (force_convert) rebuilds object values from the
        // declared schema — undeclared keys such as the controller history's internal
        // `agent_id` tag never reach downstream nodes (Python intent prompt parity).
        wrap.put(
                FlowStartAssignmentSupport.USER_FIELDS,
                UserFieldSchemaProjector.projectFields(inputsCopy, declaredUserFieldOutputs()));
        return wrap;
    }

    private List<?> declaredUserFieldOutputs() {
        Object userFields = config.raw().get("userFields");
        if (userFields instanceof Map<?, ?> fields && fields.get("outputs") instanceof List<?> outputs) {
            return outputs;
        }
        return List.of();
    }

    private Map<String, Object> buildSys(
            Map<String, Object> ioState, NodeSessionApi session, Map<String, Object> inputsCopy) {
        Map<String, Object> sys = new LinkedHashMap<>();
        Object ioSys = null;
        Object gv = ioState.get("global_variables");
        if (gv instanceof Map<?, ?> gvm) {
            ioSys = gvm.get("sys");
        }
        if (ioSys == null && session != null) {
            Object g = session.getGlobalState("global_variables");
            if (g instanceof Map<?, ?> gvm) {
                ioSys = gvm.get("sys");
            }
        }
        if (ioSys instanceof Map<?, ?> sm) {
            sys.putAll(DeepCopies.map(FlowStartAssignmentSupport.stringKeyed(sm)));
        }
        // L1#23 / oracle start.py:
        // sys.get("conversationHistory", []).append(...) — when the key is missing, append mutates a
        // temporary list that is discarded. Only append when the key already holds a List.
        Object historyObj = sys.get("conversationHistory");
        if (historyObj instanceof List<?>) {
            List<Object> history = new ArrayList<>();
            history.addAll((List<?>) historyObj);
            history.add(
                    Map.of(
                            "role",
                            "user",
                            "content",
                            String.valueOf(inputsCopy.getOrDefault("query", ""))));
            sys.put("conversationHistory", history);
        }
        return sys;
    }

    private Object resolveQuery(
            Map<String, Object> inputsCopy, Map<String, Object> ioState, Map<String, Object> rawInputs) {
        Object resolvedQuery = inputsCopy.getOrDefault("query", "");
        if (!blankValue(resolvedQuery)) {
            return resolvedQuery;
        }
        // Python start.py: inputs_copy.get("query") or io_state.get("query") — top-level first.
        Object ioQ = ioState.get("query");
        if (!blankValue(ioQ)) {
            return ioQ;
        }
        // Java hardening: nested Start outputs when top-level query is missing/blank.
        Optional<Object> fromStart = priorStartQuery(ioState);
        if (fromStart.isPresent()) {
            return fromStart.get();
        }
        Object rawQ = rawInputs == null ? null : rawInputs.get("query");
        return rawQ == null ? "" : rawQ;
    }

    /**
     * Prior-round query under {@code node_start.systemFields|userFields.query} in io_state.
     *
     * @param ioState session io_state map
     * @return prior non-blank query, or empty
     */
    public static Optional<Object> priorStartQuery(Map<String, Object> ioState) {
        if (ioState == null || ioState.isEmpty()) {
            return Optional.empty();
        }
        for (String startId : List.of("node_start", "node-start")) {
            Optional<Object> q = queryFromStartNode(ioState.get(startId));
            if (q.isPresent()) {
                return q;
            }
        }
        return Optional.empty();
    }

    /**
     * Read non-blank query from a Start node io_state entry.
     *
     * @param startNode Start node map under io_state
     * @return query when present and non-blank
     */
    private static Optional<Object> queryFromStartNode(Object startNode) {
        if (!(startNode instanceof Map<?, ?> startMap)) {
            return Optional.empty();
        }
        Map<String, Object> sm = FlowStartAssignmentSupport.stringKeyed(startMap);
        Optional<Object> fromSys = queryFromFieldsBag(sm.get(FlowStartAssignmentSupport.SYSTEM_FIELDS));
        if (fromSys.isPresent()) {
            return fromSys;
        }
        return queryFromFieldsBag(sm.get(FlowStartAssignmentSupport.USER_FIELDS));
    }

    private static Optional<Object> queryFromFieldsBag(Object fields) {
        if (!(fields instanceof Map<?, ?> fm)) {
            return Optional.empty();
        }
        Object q = fm.get("query");
        if (blankValue(q)) {
            return Optional.empty();
        }
        return Optional.of(q);
    }

    private static boolean blankValue(Object v) {
        if (v == null) {
            return true;
        }
        return v instanceof String s && s.isBlank();
    }

    /**
     * Python {@code get_workflow_param(session, REQUEST_VARIABLES)} — key {@code _request}.
     *
     * @param session session
     * @return result
     * @since 0.1.0
     */
    static Map<String, Object> readRequestVars(NodeSessionApi session) {
        if (session == null) {
            return Map.of();
        }
        try {
            Map<String, Object> fromScope = SubRequestScope.readRequest(session);
            if (fromScope != null && !fromScope.isEmpty()) {
                return fromScope;
            }
        } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // soft
        }
        for (String key : List.of(SubRequestScope.REQUEST_KEY, SubRequestScope.REQUEST_KEY_ALT, "REQUEST_VARIABLES")) {
            Object v = session.getGlobalState(key);
            if (v instanceof Map<?, ?> m) {
                return FlowStartAssignmentSupport.stringKeyed(m);
            }
        }
        return Map.of();
    }

    /**
     * Best-effort io_state: {@code getGlobalState("io_state")}, {@code getState}, or {@code dumpState}.
     * Python uses {@code get_state_info(session, "io_state")}.
     *
     * @param session session
     * @return result
     * @since 0.1.0
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> readIoState(NodeSessionApi session) {
        if (session == null) {
            return Map.of();
        }
        try {
            Object io = session.getGlobalState("io_state");
            if (io instanceof Map<?, ?> m) {
                return FlowStartAssignmentSupport.stringKeyed(m);
            }
            Object state = session.getState("io_state");
            if (state instanceof Map<?, ?> m2) {
                return FlowStartAssignmentSupport.stringKeyed(m2);
            }
            Map<String, Object> dump = session.dumpState();
            if (dump != null) {
                Object dumped = dump.get("io_state");
                if (dumped instanceof Map<?, ?> dm) {
                    return FlowStartAssignmentSupport.stringKeyed(dm);
                }
            }
        } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // soft
        }
        return Map.of();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
