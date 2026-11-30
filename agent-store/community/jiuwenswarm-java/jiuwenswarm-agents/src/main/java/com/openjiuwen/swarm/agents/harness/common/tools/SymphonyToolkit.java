/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.swarm.agents.harness.common.ToolProgressContext;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Agent-facing Symphony tools.
 *
 * <p>Expose the process-local Symphony service as model-callable tools.
 *
 * <p>Java translation of Python
 * {@code jiuwenswarm/agents/harness/common/tools/symphony_toolkits.py}.
 *
 * <p>The Python toolkit delegates to {@code SwarmSymphonyService} (from
 * {@code jiuwenswarm.symphony.service}) and reads enablement via
 * {@code load_symphony_config} (from {@code jiuwenswarm.symphony.config}).
 * Neither module has been translated to Java yet, so the service lookup and
 * config load are stubbed: they log warnings and return disabled/default
 * payloads. The compact-payload helpers, followup-control logic, and
 * {@code getTools()} tool registration are translated in full so that once the
 * symphony modules are ported only the stub bodies need to be replaced.
 *
 * @since 0.2.5
 */
public class SymphonyToolkit {

    private static final Logger LOGGER = LoggerFactory.getLogger(SymphonyToolkit.class);

    private static final double DEFAULT_SERVICE_TIMEOUT_S = 1800.0;
    private static final double COMPOSE_SERVICE_TIMEOUT_S = 3300.0;

    /**
     * Functional interface mirroring Python's
     * {@code jiuwenswarm.symphony.service.ProgressCallback} — a callable that
     * receives a progress event map. The real symphony service accepts these
     * via keyword argument; the stub ignores it.
     *
     * @since 0.2.5
     */
    @FunctionalInterface
    public interface ProgressCallback {
        void onProgress(Map<String, Object> event);
    }

    /**
     * Process-local Symphony service contract.
     *
     * <p>Mirrors the subset of {@code SwarmSymphonyService} used by this
     * toolkit: {@code graph_status}, {@code refresh_graph}, and {@code plan}.
     * The real implementation lives in the not-yet-translated
     * {@code jiuwenswarm.symphony.service} module; until then a stub is
     * returned by {@link #getSwarmSymphonyService()}.
     *
     * @since 0.2.5
     */
    public interface SwarmSymphonyService {
        Map<String, Object> graphStatus();

        Map<String, Object> refreshGraph(boolean force, ProgressCallback progress);

        Map<String, Object> plan(
                String query,
                String mode,
                List<String> candidateSkillIds,
                ProgressCallback progress);
    }

    /** Injected service, or {@code null} to resolve lazily. */
    private SwarmSymphonyService service;

    /**
     * Create a toolkit with no injected service.
     */
    public SymphonyToolkit() {
        this(null);
    }

    /**
     * Create a toolkit with an optional injected service.
     *
     * @param service the process-local Symphony service, or {@code null} to
     *                resolve lazily via {@link #getSwarmSymphonyService()}
     */
    public SymphonyToolkit(SwarmSymphonyService service) {
        this.service = service;
    }

    // ── Service accessor / config (stubbed until symphony modules are translated) ──

    /**
     * Resolve the Symphony service, creating the process-local instance if
     * none was injected.
     *
     * <p>Python calls {@code get_swarm_symphony_service()} from
     * {@code jiuwenswarm.symphony.service}; that module is not translated yet,
     * so this returns a stub that logs a warning.
     *
     * @return the resolved service (stub when the symphony module is absent)
     */
    private SwarmSymphonyService getSwarmSymphonyService() {
        // TODO(symphony-java): translate jiuwenswarm.symphony.service and
        // return the real process-local SwarmSymphonyService here.
        LOGGER.warn("[SymphonyToolkit] get_swarm_symphony_service not yet translated; "
                + "returning a stub service that reports disabled payloads");
        return new StubSwarmSymphonyService();
    }

    /**
     * Resolve the timeout (seconds) for a service call.
     *
     * <p>Python's {@code _resolve_timeout_s} currently just returns the
     * default; the parameter is retained for parity in case future config
     * overrides are wired in.
     *
     * @param defaultS the default timeout in seconds
     * @return the resolved timeout in seconds
     */
    private static double resolveTimeoutS(double defaultS) {
        return defaultS;
    }

    /**
     * Call a service operation with a timeout, mirroring Python's
     * {@code _call_service}.
     *
     * <p>The Java translation is synchronous (Python's
     * {@code asyncio.wait_for} has no direct equivalent here). Timeouts are
     * therefore not enforced at this layer; the surrounding AbilityManager
     * rail (see {@code SymphonyOrchestrationRail}) surfaces graph-build
     * timeouts instead. The timeout-based payload branches are preserved so
     * that once a real async service is wired in the behaviour matches Python.
     *
     * @param operation the service operation name ({"graph_status",
     *                  "refresh_graph", "plan"})
     * @param query     the query argument (used only for {@code plan})
     * @param mode      the optional planning mode (used only for {@code plan})
     * @param candidateSkillIds the optional candidate skill ids (used only for
     *                  {@code plan})
     * @param progress  the optional progress callback
     * @return the payload map
     */
    private Map<String, Object> callService(
            String operation,
            String query,
            String mode,
            List<String> candidateSkillIds,
            ProgressCallback progress) {
        LOGGER.info("[SymphonyToolkit] calling service: operation={}", operation);
        double defaultTimeoutS = "plan".equals(operation)
                ? COMPOSE_SERVICE_TIMEOUT_S
                : DEFAULT_SERVICE_TIMEOUT_S;
        double timeoutS = resolveTimeoutS(defaultTimeoutS);
        try {
            SwarmSymphonyService svc = this.service != null ? this.service : getSwarmSymphonyService();
            Object payload;
            switch (operation) {
                case "graph_status":
                    payload = svc.graphStatus();
                    break;
                case "refresh_graph":
                    payload = svc.refreshGraph(false, progress);
                    break;
                case "plan":
                    payload = svc.plan(query, mode, candidateSkillIds, progress);
                    break;
                default:
                    throw new IllegalArgumentException("Unknown operation: " + operation);
            }
            if (payload instanceof Map<?, ?> map) {
                return toObjectMap(map);
            }
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("success", true);
            ok.put("result", payload);
            return ok;
        } catch (Exception exc) {
            LOGGER.error("Symphony service failed: {}", operation, exc);
            Map<String, Object> failure = new LinkedHashMap<>();
            failure.put("success", false);
            failure.put("detail", "symphony." + operation + ": " + exc);
            return failure;
        }
    }

    /**
     * Build the disabled-payload returned when Symphony is disabled by config.
     *
     * @param method the logical method name
     * @return the disabled payload map
     */
    private static Map<String, Object> disabledPayload(String method) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", false);
        payload.put("disabled", true);
        payload.put("method", method);
        payload.put("detail", "Symphony is disabled by config: symphony.enabled=false");
        return payload;
    }

    // ── Tool entrypoints ───────────────────────────────────────────────

    /**
     * Read whether the Skill Graph exists or is stale before composing Skill
     * execution.
     *
     * @return the graph-status payload map
     */
    @ToolDefinition(
            name = "symphony_read_graph",
            description = "Read whether the Skill Graph exists or is stale before composing Skill execution.")
    public Map<String, Object> graphStatus() {
        if (!isEnabled(null)) {
            return disabledPayload("symphony_read_graph");
        }
        return callService("graph_status", null, null, null, null);
    }

    /**
     * Extract installed Skill features and refresh the Skill Graph.
     *
     * @return the refresh-graph payload map
     */
    @ToolDefinition(
            name = "symphony_refresh_graph",
            description = "Extract installed Skill features and refresh the Skill Graph. "
                    + "If a result reports graph_build_timeout or manual_graph_build, "
                    + "do not call this tool or symphony_compose_graph again in this round.")
    public Map<String, Object> refreshGraph() {
        if (!isEnabled(null)) {
            return disabledPayload("symphony_refresh_graph");
        }
        ProgressCallback progress = currentToolProgress();
        return callService("refresh_graph", null, null, null, progress);
    }

    /**
     * Compose the skill execution graph for a user task.
     *
     * @param query            the original user task
     * @param mode             optional planning mode ("fast" or "beam")
     * @param candidateSkillIds optional identifiers or exact names of relevant
     *                         installed Skills
     * @return the composed-plan payload map
     */
    @ToolDefinition(
            name = "symphony_compose_graph",
            description = "MUST call before executing Skills or answering when any trigger condition "
                    + "is true: the user explicitly requests using, selecting, combining, or "
                    + "orchestrating Skills (including skill(s) or 技能); the task requires two "
                    + "or more specialized capabilities or an ordered toolchain; or you have "
                    + "identified, inspected, selected, invoked, or recommended an installed Skill. "
                    + "Calling skill_branch_explore requires a follow-up call to this tool before "
                    + "executing any Skill or returning a final answer. Select only the few relevant "
                    + "Skills from exploration and pass their exact identifiers or names as "
                    + "candidate_skill_ids; never pass every explored Skill. If no candidate can be "
                    + "selected confidently, call this tool with the original query and omit "
                    + "candidate_skill_ids. "
                    + "This is the skill-orchestration entrypoint: it reads the graph, refreshes a stale "
                    + "or missing graph, then composes the skill execution graph from the provided "
                    + "candidates or a default graph subgraph. If no suitable candidates or a missing "
                    + "capability is reported, use search_skill to discover external skills; when "
                    + "installing a discovered skill is appropriate, call install_skill, then call "
                    + "symphony_refresh_graph and retry this tool with the original query. "
                    + "After it returns, present its content result directly to the user; "
                    + "do not call individual skill tools just to manually recreate the plan. "
                    + "If a result reports graph_build_timeout or manual_graph_build, do not "
                    + "call this tool or symphony_refresh_graph again in this round. "
                    + "Skip only when none of the three trigger conditions is true and "
                    + "skill_branch_explore was not called in the current round.")
    public Map<String, Object> plan(String query, String mode, List<String> candidateSkillIds) {
        if (!isEnabled(null)) {
            return compactPlanPayload(disabledPayload("symphony_compose_graph"));
        }
        String queryText = query == null ? "" : query.strip();
        String modeText = mode == null ? "" : mode.strip();
        List<String> normalizedCandidateSkillIds = normalizeCandidateSkillIds(candidateSkillIds);
        ProgressCallback progress = currentToolProgress();
        Map<String, Object> payload = callService(
                "plan",
                queryText,
                modeText.isEmpty() ? null : modeText,
                normalizedCandidateSkillIds,
                progress);
        if (payload instanceof Map) {
            attachFollowupControl(payload);
            return compactPlanPayload(payload);
        }
        return payload;
    }

    // ── Enablement (stubbed until symphony config is translated) ──────────

    /**
     * Determine whether Symphony is enabled.
     *
     * <p>Python calls {@code load_symphony_config()} from
     * {@code jiuwenswarm.symphony.config} and reads {@code .enabled}; that
     * module is not translated yet, so this is a stub that logs a warning and
     * returns {@code false}. The {@code config} argument is retained for
     * parity with the Python signature.
     *
     * @param config optional config base map; ignored by the stub
     * @return {@code true} if Symphony is enabled (always {@code false} for now)
     */
    public static boolean isEnabled(Map<String, Object> config) {
        // TODO(symphony-java): translate jiuwenswarm.symphony.config and call
        // loadSymphonyConfig(config).isEnabled() here. Until then, disable
        // Symphony so the tool entrypoints return disabled payloads.
        LOGGER.warn("[SymphonyToolkit] load_symphony_config not yet translated "
                + "(config={}); Symphony tools disabled", config);
        return false;
    }

    // ── Tool registration ───────────────────────────────────────────────

    /**
     * Return the Symphony tools for model registration.
     *
     * <p>When Symphony is disabled an empty list is returned, mirroring Python.
     *
     * @return the list of registered tools
     */
    public List<Tool> getTools() {
        return getTools(null);
    }

    /**
     * Return the Symphony tools for model registration, using the provided
     * config base to determine enablement.
     *
     * @param config optional config base map
     * @return the list of registered tools (empty when disabled)
     */
    public List<Tool> getTools(Map<String, Object> config) {
        if (!isEnabled(config)) {
            return Collections.emptyList();
        }

        List<Tool> tools = new ArrayList<>(3);

        // symphony_read_graph
        tools.add(makeTool(
                "symphony_read_graph",
                "Read whether the Skill Graph exists or is stale before composing Skill execution.",
                readGraphInputParams(),
                inputs -> this.graphStatus(),
                false));

        // symphony_refresh_graph
        tools.add(makeTool(
                "symphony_refresh_graph",
                "Extract installed Skill features and refresh the Skill Graph. "
                        + "If a result reports graph_build_timeout or manual_graph_build, "
                        + "do not call this tool or symphony_compose_graph again in this round.",
                emptyObjectInputParams(),
                inputs -> this.refreshGraph(),
                true));

        // symphony_compose_graph
        tools.add(makeTool(
                "symphony_compose_graph",
                "MUST call before executing Skills or answering when any trigger condition "
                        + "is true: the user explicitly requests using, selecting, combining, or "
                        + "orchestrating Skills (including skill(s) or 技能); the task requires two "
                        + "or more specialized capabilities or an ordered toolchain; or you have "
                        + "identified, inspected, selected, invoked, or recommended an installed Skill. "
                        + "Calling skill_branch_explore requires a follow-up call to this tool before "
                        + "executing any Skill or returning a final answer. Select only the few relevant "
                        + "Skills from exploration and pass their exact identifiers or names as "
                        + "candidate_skill_ids; never pass every explored Skill. If no candidate can be "
                        + "selected confidently, call this tool with the original query and omit "
                        + "candidate_skill_ids. "
                        + "This is the skill-orchestration entrypoint: it reads the graph, refreshes a stale "
                        + "or missing graph, then composes the skill execution graph from the provided "
                        + "candidates or a default graph subgraph. If no suitable candidates or a missing "
                        + "capability is reported, use search_skill to discover external skills; when "
                        + "installing a discovered skill is appropriate, call install_skill, then call "
                        + "symphony_refresh_graph and retry this tool with the original query. "
                        + "After it returns, present its content result directly to the user; "
                        + "do not call individual skill tools just to manually recreate the plan. "
                        + "If a result reports graph_build_timeout or manual_graph_build, do not "
                        + "call this tool or symphony_refresh_graph again in this round. "
                        + "Skip only when none of the three trigger conditions is true and "
                        + "skill_branch_explore was not called in the current round.",
                composeGraphInputParams(),
                inputs -> {
                    Object query = inputs == null ? null : inputs.get("query");
                    Object mode = inputs == null ? null : inputs.get("mode");
                    Object candidateSkillIds = inputs == null ? null : inputs.get("candidate_skill_ids");
                    List<String> ids = toStringList(candidateSkillIds);
                    String queryStr = query == null ? null : String.valueOf(query);
                    String modeStr = mode == null ? null : String.valueOf(mode);
                    return this.plan(queryStr, modeStr, ids);
                },
                true));

        return tools;
    }

    /**
     * Build a {@link LocalFunction} tool from a name, description, schema, and
     * function, mirroring Python's {@code make_tool}.
     *
     * @param name                the tool name
     * @param description         the tool description
     * @param inputParams         the JSON-schema-like input parameters map
     * @param func                the function receiving the parsed inputs
     * @param usesInternalTimeout whether to attach the resilience/no-timeout
     *                            property (mirrors Python's
     *                            {@code uses_internal_timeout})
     * @return the constructed tool
     */
    private static Tool makeTool(
            String name,
            String description,
            Map<String, Object> inputParams,
            java.util.function.Function<Map<String, Object>, Object> func,
            boolean usesInternalTimeout) {
        Map<String, Object> properties = new LinkedHashMap<>();
        if (usesInternalTimeout) {
            Map<String, Object> resilience = new LinkedHashMap<>();
            resilience.put("timeout_s", null);
            properties.put("resilience", resilience);
        }
        ToolCard card = ToolCard.builder()
                .id(name)
                .name(name)
                .description(description)
                .inputParams(inputParams)
                .properties(properties)
                .build();
        return new LocalFunction(card, func);
    }

    private static Map<String, Object> emptyObjectInputParams() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", new LinkedHashMap<>());
        return params;
    }

    private static Map<String, Object> readGraphInputParams() {
        return emptyObjectInputParams();
    }

    private static Map<String, Object> composeGraphInputParams() {
        Map<String, Object> properties = new LinkedHashMap<>();

        Map<String, Object> queryParam = new LinkedHashMap<>();
        queryParam.put("type", "string");
        queryParam.put("description", "The original user task to complete with skill capabilities.");
        properties.put("query", queryParam);

        Map<String, Object> modeParam = new LinkedHashMap<>();
        modeParam.put("type", "string");
        modeParam.put("enum", List.of("fast", "beam"));
        modeParam.put("description",
                "Optional planning mode. Use fast for simple tasks, "
                        + "short execution chains, or when candidate skills are "
                        + "already clear; fast is the default. Use beam for "
                        + "complex multi-step tasks, tasks with multiple possible "
                        + "skill paths, or when prerequisite skills need to be "
                        + "discovered through bidirectional search.");
        properties.put("mode", modeParam);

        Map<String, Object> candidateParam = new LinkedHashMap<>();
        candidateParam.put("type", "array");
        Map<String, Object> items = new LinkedHashMap<>();
        items.put("type", "string");
        candidateParam.put("items", items);
        candidateParam.put("description",
                "Optional identifiers or exact names of the installed Skills "
                        + "you consider most relevant to the user's task. When relevant "
                        + "Skills have already been identified, provide them here so "
                        + "the orchestration tool uses them and their eligible neighbors as seeds.");
        properties.put("candidate_skill_ids", candidateParam);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", properties);
        params.put("required", Collections.singletonList("query"));
        return params;
    }

    // ── Compact-plan payload helpers ─────────────────────────────────────

    /**
     * Build a compact representation of the plan payload, mirroring Python's
     * {@code _compact_plan_payload}.
     *
     * @param payload the raw service payload
     * @return the compact payload
     */
    private Map<String, Object> compactPlanPayload(Map<String, Object> payload) {
        Map<String, Object> planningPayload = planningPayload(payload);
        Map<String, Object> compact = new LinkedHashMap<>();
        compact.put("success", payload.getOrDefault("success", true));

        for (String key : new String[]{
                "disabled",
                "content",
                "direct_display",
                "continue_after_display",
                "followup_action",
                "timed_out",
                "retryable",
                "operation",
                "timeout_s"}) {
            if (payload.containsKey(key)) {
                compact.put(key, payload.get(key));
            }
        }

        for (String key : new String[]{"detail", "error"}) {
            Object value = payload.get(key);
            if (!isEmptyValue(value)) {
                compact.put(key, value);
            }
        }
        if (!asBool(compact.get("success"))) {
            Object reason = payload.get("reason");
            if (!isEmptyValue(reason)) {
                compact.put("reason", reason);
            }
        }

        Object graphStatus = payload.get("graph_status");
        Object graphBuild = payload.get("graph_build");
        if (!asBool(compact.get("success")) && graphStatus instanceof Map<?, ?>) {
            compact.put("graph_status", compactGraphStatus(toObjectMap((Map<?, ?>) graphStatus)));
        }
        if (graphBuild instanceof Map<?, ?> graphBuildMap
                && (!asBool(compact.get("success")) || asBool(graphBuildMap.get("rebuilt")))) {
            compact.put("graph_build", compactGraphBuild(toObjectMap(graphBuildMap)));
        }

        Object beamSearch = planningPayload.get("beam_search");
        if (beamSearch instanceof Map<?, ?>) {
            compact.put("beam_search", compactBeamSearch(toObjectMap((Map<?, ?>) beamSearch)));
        }

        for (String key : new String[]{"plan_id", "dynamic_graph_enabled"}) {
            Object value = planningPayload.get(key);
            if (isEmptyValue(value)) {
                value = payload.get(key);
            }
            if (!isEmptyValue(value)) {
                compact.put(key, value);
            }
        }

        Map<String, Object> plan = compactPlan(primaryPlan(planningPayload));
        if (!plan.isEmpty()) {
            compact.put("plan", plan);
        }

        return compact;
    }

    private static Map<String, Object> compactGraphStatus(Map<String, Object> status) {
        return copyCompactFields(status, new String[]{
                "success",
                "exists",
                "stale",
                "skill_count",
                "changed_count",
                "added_count",
                "removed_count",
                "resume_available",
                "detail",
                "reason"});
    }

    private static Map<String, Object> compactGraphBuild(Map<String, Object> update) {
        Map<String, Object> compact = copyCompactFields(update, new String[]{
                "rebuilt",
                "success",
                "skill_count",
                "reused_count",
                "extracted_count",
                "removed_count",
                "edge_count",
                "diagnostics_count",
                "relation_reused_count",
                "relation_resolved_count",
                "version",
                "graph_created_at",
                "llm_total_tokens",
                "reason",
                "detail"});
        compact.putIfAbsent("rebuilt", true);
        if (asBool(compact.get("rebuilt"))) {
            Map<String, Object> progress = compactBuildProgress(update.get("build_progress"));
            if (!progress.isEmpty()) {
                compact.put("build_progress", progress);
            }
            int totalTokens = llmTotalTokens(update.get("llm_token_usage"));
            if (totalTokens > 0 && !Boolean.FALSE.equals(update.get("success"))) {
                compact.put("llm_total_tokens", totalTokens);
            }
        }
        return compact;
    }

    private static int llmTotalTokens(Object tokenUsage) {
        if (!(tokenUsage instanceof Map<?, ?>)) {
            return 0;
        }
        Object total = ((Map<?, ?>) tokenUsage).get("total");
        if (!(total instanceof Map<?, ?>)) {
            return 0;
        }
        try {
            Object totalTokens = ((Map<?, ?>) total).get("total_tokens");
            int value = totalTokens == null ? 0 : Integer.parseInt(String.valueOf(totalTokens));
            return Math.max(0, value);
        } catch (NumberFormatException nfe) {
            return 0;
        }
    }

    private static Map<String, Object> compactBuildProgress(Object progress) {
        if (!(progress instanceof Map<?, ?>)) {
            return new LinkedHashMap<>();
        }
        return copyCompactFields(toObjectMap((Map<?, ?>) progress), new String[]{
                "stage", "label", "percent", "status", "current", "total"});
    }

    private static Map<String, Object> compactBeamSearch(Map<String, Object> payload) {
        Map<String, Object> compact = copyCompactFields(payload, new String[]{
                "language", "round_index"});
        Object graph = payload.get("graph");
        if (graph instanceof Map<?, ?>) {
            compact.put("graph", compactBeamGraph(toObjectMap((Map<?, ?>) graph)));
        }
        return compact;
    }

    private static Map<String, Object> compactBeamGraph(Map<String, Object> graph) {
        Map<String, Object> compact = new LinkedHashMap<>();
        Object nodes = graph.get("nodes");
        if (nodes instanceof List<?> nodeList) {
            List<Map<String, Object>> compactNodes = new ArrayList<>();
            for (Object node : nodeList) {
                if (node instanceof Map<?, ?>) {
                    compactNodes.add(compactBeamNode(toObjectMap((Map<?, ?>) node)));
                }
            }
            compact.put("nodes", compactNodes);
        }
        Object edges = graph.get("edges");
        if (edges instanceof List<?> edgeList) {
            List<Map<String, Object>> compactEdges = new ArrayList<>();
            for (Object edge : edgeList) {
                if (edge instanceof Map<?, ?>) {
                    compactEdges.add(compactBeamEdge(toObjectMap((Map<?, ?>) edge)));
                }
            }
            compact.put("edges", compactEdges);
        }
        return compact;
    }

    private static Map<String, Object> compactBeamNode(Map<String, Object> node) {
        return copyCompactFields(node, new String[]{"id", "label", "status", "seed"});
    }

    private static Map<String, Object> compactBeamEdge(Map<String, Object> edge) {
        return copyCompactFields(edge, new String[]{"source", "target", "status"});
    }

    private static Map<String, Object> compactPlan(Map<String, Object> plan) {
        if (plan == null || plan.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> compact = copyCompactFields(plan, new String[]{"title", "status", "reason"});
        Object steps = plan.get("steps");
        if (steps instanceof List<?> stepList) {
            List<Map<String, Object>> compactSteps = new ArrayList<>();
            int index = 1;
            for (Object step : stepList) {
                if (step instanceof Map<?, ?>) {
                    compactSteps.add(compactPlanStep(toObjectMap((Map<?, ?>) step), index));
                    index++;
                }
            }
            compact.put("steps", compactSteps);
        }
        Object edges = plan.get("can_feed_edges");
        if (edges instanceof List<?> edgeList) {
            List<Map<String, Object>> compactEdges = new ArrayList<>();
            for (Object edge : edgeList) {
                if (edge instanceof Map<?, ?>) {
                    compactEdges.add(compactCanFeedEdge(toObjectMap((Map<?, ?>) edge)));
                }
            }
            compact.put("can_feed_edges", compactEdges);
        }
        Object missingInputs = plan.get("missing_inputs");
        if (missingInputs instanceof List<?>) {
            compact.put("missing_inputs", missingInputs);
        }
        return compact;
    }

    private static Map<String, Object> compactPlanStep(Map<String, Object> step, int index) {
        Map<String, Object> compact = copyCompactFields(step, new String[]{"step", "skill_id", "reason"});
        compact.putIfAbsent("step", index);
        Object name = step.get("name");
        if (isEmptyValue(name)) {
            name = step.get("skill_name");
        }
        if (!isEmptyValue(name)) {
            compact.put("name", name);
        }
        return compact;
    }

    private static Map<String, Object> compactCanFeedEdge(Map<String, Object> edge) {
        Map<String, Object> compact = new LinkedHashMap<>();
        Object source = edge.get("source_id");
        if (isEmptyValue(source)) {
            source = edge.get("source");
        }
        if (!isEmptyValue(source)) {
            compact.put("source_id", source);
        }
        Object target = edge.get("target_id");
        if (isEmptyValue(target)) {
            target = edge.get("target");
        }
        if (!isEmptyValue(target)) {
            compact.put("target_id", target);
        }
        Object method = edge.get("method");
        if (!isEmptyValue(method)) {
            compact.put("method", method);
        }
        Object reason = edge.get("reason");
        if (!isEmptyValue(reason)) {
            compact.put("reason", reason);
        }
        return compact;
    }

    private static Map<String, Object> primaryPlan(Map<String, Object> payload) {
        for (String key : new String[]{"recommended_plans", "plans"}) {
            Object plans = payload.get(key);
            if (plans instanceof List<?> planList) {
                for (Object plan : planList) {
                    if (plan instanceof Map<?, ?>) {
                        return toObjectMap((Map<?, ?>) plan);
                    }
                }
            }
        }
        return new LinkedHashMap<>();
    }

    private static Map<String, Object> planningPayload(Map<String, Object> payload) {
        Object result = payload.get("result");
        return result instanceof Map<?, ?> ? toObjectMap((Map<?, ?>) result) : payload;
    }

    /**
     * Determine whether external Skill discovery is needed, mirroring Python's
     * {@code _needs_external_skill_discovery}.
     *
     * @param payload the raw service payload
     * @return {@code true} if external skill discovery is needed
     */
    private static boolean needsExternalSkillDiscovery(Map<String, Object> payload) {
        Map<String, Object> planningPayload = planningPayload(payload);
        Map<String, Object> plan = primaryPlan(planningPayload);
        String status = String.valueOf(
                firstNonEmpty(
                        plan.get("status"),
                        planningPayload.get("status"),
                        payload.get("status"),
                        "")).strip().toLowerCase();
        Object missingInputs = firstNonEmpty(
                plan.get("missing_inputs"),
                planningPayload.get("missing_inputs"));
        List<?> missingInputsList = missingInputs instanceof List<?> ? (List<?>) missingInputs : null;
        if ("needs_input".equals(status) || (missingInputsList != null && !missingInputsList.isEmpty())) {
            return false;
        }
        if ("no_plan".equals(status)) {
            return true;
        }
        List<?> steps = plan.get("steps") instanceof List<?> ? (List<?>) plan.get("steps") : null;
        Object executionGraph = planningPayload.get("execution_graph");
        if (!(executionGraph instanceof Map<?, ?>)) {
            executionGraph = payload.get("execution_graph");
        }
        List<?> graphNodes = (executionGraph instanceof Map<?, ?>)
                ? (((Map<?, ?>) executionGraph).get("nodes") instanceof List<?> nodes
                        ? nodes
                        : null)
                : null;
        boolean noSteps = steps == null || steps.isEmpty();
        boolean noNodes = graphNodes == null || graphNodes.isEmpty();
        return noSteps && noNodes;
    }

    /**
     * Attach followup control fields to the payload, mirroring Python's
     * {@code _attach_followup_control}.
     *
     * @param payload the payload to mutate
     */
    private static void attachFollowupControl(Map<String, Object> payload) {
        if ("graph_build_timeout".equals(payload.get("reason"))) {
            payload.put("continue_after_display", false);
            if ("external_skill_discovery".equals(payload.get("followup_action"))) {
                payload.remove("followup_action");
            }
            return;
        }
        if (needsExternalSkillDiscovery(payload)) {
            payload.put("continue_after_display", true);
            payload.put("followup_action", "external_skill_discovery");
            return;
        }
        payload.putIfAbsent("continue_after_display", false);
    }

    private static String failureDetail(Map<String, Object> payload, String fallback) {
        Object value = firstNonEmpty(
                payload.get("detail"),
                payload.get("reason"),
                payload.get("error"),
                fallback);
        return String.valueOf(value).strip();
    }

    // ── Module-level helpers (translated from the file's free functions) ──

    /**
     * Copy a subset of fields from {@code payload} into a new map, skipping
     * {@code null}, empty-string, empty-list, and empty-map values, mirroring
     * Python's {@code _copy_compact_fields}.
     *
     * @param payload the source map
     * @param keys    the keys to copy
     * @return a new compact map
     */
    private static Map<String, Object> copyCompactFields(Map<String, Object> payload, String[] keys) {
        Map<String, Object> compact = new LinkedHashMap<>();
        for (String key : keys) {
            if (!payload.containsKey(key)) {
                continue;
            }
            Object value = payload.get(key);
            if (isEmptyValue(value)) {
                continue;
            }
            compact.put(key, value);
        }
        return compact;
    }

    /**
     * Normalize a candidate-skill-ids value into a deduplicated list of
     * non-blank strings, mirroring Python's {@code _normalize_candidate_skill_ids}.
     *
     * @param values the raw value (a list, a single string, or {@code null})
     * @return the normalized list, or {@code null} when the input is {@code null}
     */
    private static List<String> normalizeCandidateSkillIds(Object values) {
        if (values == null) {
            return null;
        }
        if (!(values instanceof List<?>)) {
            return new ArrayList<>();
        }
        List<String> output = new ArrayList<>();
        Set<String> seen = new java.util.LinkedHashSet<>();
        for (Object value : (List<?>) values) {
            String skillId = value == null ? "" : String.valueOf(value).strip();
            if (skillId.isEmpty() || seen.contains(skillId)) {
                continue;
            }
            seen.add(skillId);
            output.add(skillId);
        }
        return output;
    }

    // ── Small generic helpers ────────────────────────────────────────────

    /**
     * Retrieve the current thread-local tool-progress callback, or
     * {@code null}.
     */
    private static ProgressCallback currentToolProgress() {
        ToolProgressContext.ToolProgressCallback callback = ToolProgressContext.currentToolProgress();
        if (callback == null) {
            return null;
        }
        return callback::onProgress;
    }

    private static boolean isEmptyValue(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof String s) {
            return s.isEmpty();
        }
        if (value instanceof List<?> l) {
            return l.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return m.isEmpty();
        }
        return false;
    }

    private static Object firstNonEmpty(Object... values) {
        for (Object v : values) {
            if (!isEmptyValue(v)) {
                return v;
            }
        }
        return values.length > 0 ? values[values.length - 1] : null;
    }

    private static boolean asBool(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value == null) {
            return false;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    /**
     * Coerce a wildcard map into a {@code Map<String, Object>} by stringifying
     * keys, preserving order.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> toObjectMap(Map<?, ?> map) {
        if (map instanceof Map<?, ?> && !map.isEmpty()) {
            Object firstKey = map.keySet().iterator().next();
            if (firstKey instanceof String) {
                return (Map<String, Object>) map;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : map.entrySet()) {
            result.put(String.valueOf(e.getKey()), e.getValue());
        }
        return result;
    }

    /**
     * Coerce a tool-input value (string JSON, list, or single item) into a
     * list of strings.
     */
    private static List<String> toStringList(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof List<?> list) {
            List<String> result = new ArrayList<>();
            for (Object item : list) {
                result.add(item == null ? "" : String.valueOf(item));
            }
            return result;
        }
        if (value instanceof String s) {
            if (s.isBlank()) {
                return null;
            }
            // The runner may pass JSON-encoded arrays as strings.
            String trimmed = s.strip();
            if (trimmed.startsWith("[")) {
                try {
                    List<?> parsed = Json.MAPPER.readValue(trimmed, List.class);
                    return toStringList(parsed);
                } catch (Exception ignored) {
                    // fall through
                }
            }
            return new ArrayList<>(Collections.singletonList(s));
        }
        return new ArrayList<>(Collections.singletonList(String.valueOf(value)));
    }

    // ── Stub service (used until jiuwenswarm.symphony.service is translated) ──

    /**
     * Stub {@link SwarmSymphonyService} used while the symphony service module
     * is not yet translated.
     *
     * <p>Every operation logs a warning and returns a disabled-style payload so
     * callers see consistent "disabled by config" semantics.
     */
    private static final class StubSwarmSymphonyService implements SwarmSymphonyService {
        @Override
        public Map<String, Object> graphStatus() {
            LOGGER.warn("[SymphonyToolkit] SwarmSymphonyService.graph_status stubbed; "
                    + "returning disabled payload");
            return disabledPayload("symphony_read_graph");
        }

        @Override
        public Map<String, Object> refreshGraph(boolean force, ProgressCallback progress) {
            LOGGER.warn("[SymphonyToolkit] SwarmSymphonyService.refresh_graph stubbed; "
                    + "returning disabled payload");
            return disabledPayload("symphony_refresh_graph");
        }

        @Override
        public Map<String, Object> plan(
                String query,
                String mode,
                List<String> candidateSkillIds,
                ProgressCallback progress) {
            LOGGER.warn("[SymphonyToolkit] SwarmSymphonyService.plan stubbed; "
                    + "returning disabled payload");
            return disabledPayload("symphony_compose_graph");
        }
    }

    // ── Accessors ────────────────────────────────────────────────────────

    /**
     * Return the injected Symphony service, or {@code null}.
     *
     * @return the injected service, or {@code null}
     */
    public SwarmSymphonyService getService() {
        return service;
    }

    /**
     * Inject a Symphony service.
     *
     * @param service the service, or {@code null} to resolve lazily
     */
    public void setService(SwarmSymphonyService service) {
        this.service = service;
    }
}
