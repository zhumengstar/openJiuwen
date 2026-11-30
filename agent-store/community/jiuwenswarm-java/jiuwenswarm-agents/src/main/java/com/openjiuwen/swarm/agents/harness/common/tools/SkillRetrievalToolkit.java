/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Agent-facing toolkit for installed skill retrieval.
 *
 * <p>Expose agentic installed-skill tree retrieval to agents.
 *
 * <p>Java translation of Python
 * {@code jiuwenswarm/agents/harness/common/tools/skill_retrieval_toolkits.py}.
 *
 * <p>The Python toolkit delegates to the {@code jiuwenswarm.symphony.agent}
 * module ({@code build_skill_index}, {@code skill_branch_peek},
 * {@code skill_branch_explore} and their visible-skill variants, plus
 * {@code is_agentic_retrieval_enabled}). That module is not translated to
 * Java yet, so those helpers are stubbed here: they log warnings and return
 * empty payloads. The visible-skill-name provider contract, the three tool
 * entrypoints, and {@code getTools()} registration are translated in full so
 * that once the symphony agent module is ported only the stub bodies need to
 * be replaced.
 *
 * @since 0.2.5
 */
public class SkillRetrievalToolkit {

    private static final Logger LOGGER = LoggerFactory.getLogger(SkillRetrievalToolkit.class);

    /**
     * Skill manager backend used by the toolkit.
     *
     * <p>TODO: replace with the real {@code SkillManager} once the
     * {@code jiuwenswarm.server.runtime.skill} module is translated to Java.
     * Mirrors the backend interface pattern used by
     * {@link SkillToolkit.SkillManager}.
     */
    public interface SkillManager {
    }

    /**
     * Provider of the currently visible skill names. A provider may return
     * {@code null} to indicate "no visibility filtering" (explore the full
     * installed skill tree). This mirrors the Python
     * {@code visible_skill_names} callable / set argument.
     */
    @FunctionalInterface
    public interface VisibleSkillNamesProvider {
        /**
         * Resolve the current visible skill names.
         *
         * @return the visible skill names set, or {@code null} to disable
         *         visibility filtering
         */
        Set<String> get();
    }

    private final SkillManager manager;
    private final VisibleSkillNamesProvider visibleSkillNamesProvider;

    /**
     * Construct a toolkit with no visible-skill-name filtering.
     *
     * @param manager the skill manager backend
     */
    public SkillRetrievalToolkit(SkillManager manager) {
        this(manager, (VisibleSkillNamesProvider) null);
    }

    /**
     * Construct a toolkit backed by a skill manager and an optional
     * visible-skill-name provider.
     *
     * @param manager                the skill manager backend
     * @param visibleSkillNamesProvider a supplier returning the current set
     *                                  of visible skill names, or {@code null}
     *                                  when visibility filtering is disabled
     */
    public SkillRetrievalToolkit(
            SkillManager manager,
            VisibleSkillNamesProvider visibleSkillNamesProvider) {
        this.manager = manager;
        this.visibleSkillNamesProvider = visibleSkillNamesProvider;
    }

    /**
     * Construct a toolkit backed by a skill manager and an explicit set of
     * visible skill names (convenience overload mirroring the Python
     * {@code set[str] | frozenset[str] | None} constructor argument).
     *
     * @param manager            the skill manager backend
     * @param visibleSkillNames  the visible skill names set, or {@code null}
     *                           to disable visibility filtering
     */
    public SkillRetrievalToolkit(
            SkillManager manager,
            Set<String> visibleSkillNames) {
        this(manager, visibleSkillNames == null
                ? null
                : () -> visibleSkillNames);
    }

    // ── Module-level enablement (stubbed) ───────────────────────────────

    /**
     * Return whether agentic skill retrieval is enabled.
     *
     * <p>Python delegates to {@code jiuwenswarm.symphony.agent.is_agentic_retrieval_enabled()};
     * that module is not translated yet, so this stub returns {@code false}.
     *
     * @return {@code true} when agentic skill retrieval is enabled
     */
    public static boolean isSkillRetrievalEnabled() {
        // TODO(symphony-java): translate jiuwenswarm.symphony.agent and
        // delegate to is_agentic_retrieval_enabled().
        LOGGER.warn("[SkillRetrievalToolkit] is_agentic_retrieval_enabled not yet translated; "
                + "returning false");
        return false;
    }

    // ── Tool entrypoints ───────────────────────────────────────────────

    /**
     * Build or refresh the local tree index for installed skills.
     *
     * <p>Python delegates to {@code jiuwenswarm.symphony.agent.build_skill_index};
     * that module is not translated yet, so this stub returns an empty map.
     *
     * @return the index payload map
     */
    @ToolDefinition(
            name = "skill_index_build",
            description = "Build or refresh the local tree index for installed skills. "
                    + "Do not call this proactively. First call skill_branch_explore or skill_branch_peek; "
                    + "call skill_index_build only if those tools return a failure result that explicitly "
                    + "says the index is missing or stale and instructs you to build it.")
    public Map<String, Object> skillIndexBuild() {
        // TODO(symphony-java): translate jiuwenswarm.symphony.agent and
        // delegate to build_skill_index(manager).
        LOGGER.warn("[SkillRetrievalToolkit] build_skill_index not yet translated; "
                + "returning empty payload");
        return new LinkedHashMap<>();
    }

    /**
     * Lightweight preview of one or more installed-skill branch nodes.
     *
     * <p>Python delegates to {@code skill_branch_peek} or, when a
     * visible-skill set is configured, {@code skill_branch_peek_for_visible_skills};
     * that module is not translated yet, so this stub returns an empty map.
     *
     * @param nodeIds the branch node ids to preview
     * @return the peek payload map
     */
    @ToolDefinition(
            name = "skill_branch_peek",
            description = "Lightweight skill-directory preview tool for installed skills. "
                    + "Use this only when you are unsure whether a branch is worth exploring. "
                    + "It returns child branch summaries and coverage information; it does not return full leaf skill "
                    + "details, execute skills, or plan the task. Use skill_branch_explore to disclose actual "
                    + "skill entries when a branch looks relevant. If the index is missing or stale, follow the "
                    + "returned instruction to call skill_index_build once, then retry.")
    public Map<String, Object> skillBranchPeek(List<String> nodeIds) {
        Set<String> visibleSkillNames = resolveVisibleSkillNames();
        if (visibleSkillNames == null) {
            // TODO(symphony-java): translate jiuwenswarm.symphony.agent and
            // delegate to skill_branch_peek(nodeIds, manager).
            LOGGER.warn("[SkillRetrievalToolkit] skill_branch_peek not yet translated; "
                    + "returning empty payload");
            return new LinkedHashMap<>();
        }
        // TODO(symphony-java): delegate to
        // skill_branch_peek_for_visible_skills(nodeIds, manager,
        // visibleSkillNames=visibleSkillNames).
        LOGGER.warn("[SkillRetrievalToolkit] skill_branch_peek_for_visible_skills not yet translated; "
                + "returning empty payload");
        return new LinkedHashMap<>();
    }

    /**
     * Primary skill-directory browsing tool for installed skills.
     *
     * <p>Python delegates to {@code skill_branch_explore} or, when a
     * visible-skill set is configured, {@code skill_branch_explore_for_visible_skills};
     * that module is not translated yet, so this stub returns an empty map.
     *
     * @param nodeIds the branch node ids to explore
     * @return the explore payload map
     */
    @ToolDefinition(
            name = "skill_branch_explore",
            description = "Primary skill-directory browsing tool for installed skills. "
                    + "Explore one or more branch node ids to disclose the next visible skill-tree boundary. "
                    + "Use this directly with first-level category ids already shown in the system prompt, "
                    + "or with branch ids returned by previous tool results. Do not call this with ROOT; "
                    + "ROOT is already summarized in the system prompt. "
                    + "When the result contains a 'skills' section, those entries are installed skills, not branch ids; "
                    + "shortlist by Name and Description, then read a returned SKILL.md only after the skill "
                    + "looks likely useful. "
                    + "To guide Skill orchestration, pass shortlisted skill worker_id values to "
                    + "symphony_compose_graph.candidate_skill_ids. "
                    + "Do not read every skill or explore skill names as branch ids. "
                    + "This is not an execution tool or a full execution plan. If the index is missing or stale, "
                    + "follow the returned instruction to call skill_index_build once, then retry.")
    public Map<String, Object> skillBranchExplore(List<String> nodeIds) {
        Set<String> visibleSkillNames = resolveVisibleSkillNames();
        if (visibleSkillNames == null) {
            // TODO(symphony-java): translate jiuwenswarm.symphony.agent and
            // delegate to skill_branch_explore(nodeIds, manager).
            LOGGER.warn("[SkillRetrievalToolkit] skill_branch_explore not yet translated; "
                    + "returning empty payload");
            return new LinkedHashMap<>();
        }
        // TODO(symphony-java): delegate to
        // skill_branch_explore_for_visible_skills(nodeIds, manager,
        // visibleSkillNames=visibleSkillNames).
        LOGGER.warn("[SkillRetrievalToolkit] skill_branch_explore_for_visible_skills not yet translated; "
                + "returning empty payload");
        return new LinkedHashMap<>();
    }

    // ── Visible-skill-name resolution ───────────────────────────────────

    /**
     * Resolve the current visible skill names, invoking the provider when one
     * is configured. A {@code null} result means visibility filtering is
     * disabled (the full installed tree is explorable).
     *
     * @return the visible skill names, or {@code null}
     */
    private Set<String> resolveVisibleSkillNames() {
        VisibleSkillNamesProvider provider = this.visibleSkillNamesProvider;
        if (provider == null) {
            return null;
        }
        return provider.get();
    }

    // ── Tool registration ───────────────────────────────────────────────

    /**
     * Return the skill-retrieval tools for agent registration.
     *
     * @return the list of registered tools
     */
    public List<Tool> getTools() {
        return new ArrayList<>(List.of(
                makeTool(
                        "skill_index_build",
                        "Build or refresh the local tree index for installed skills. "
                                + "Do not call this proactively. First call skill_branch_explore or skill_branch_peek; "
                                + "call skill_index_build only if those tools return a failure result that explicitly "
                                + "says the index is missing or stale and instructs you to build it.",
                        emptyObjectInputParams(),
                        inputs -> this.skillIndexBuild()),
                makeTool(
                        "skill_branch_explore",
                        "Primary skill-directory browsing tool for installed skills. "
                                + "Explore one or more branch node ids to disclose the next visible skill-tree boundary. "
                                + "Use this directly with first-level category ids already shown in the system prompt, "
                                + "or with branch ids returned by previous tool results. Do not call this with ROOT; "
                                + "ROOT is already summarized in the system prompt. "
                                + "When the result contains a 'skills' section, those entries are installed skills, not branch ids; "
                                + "shortlist by Name and Description, then read a returned SKILL.md only after the skill "
                                + "looks likely useful. "
                                + "To guide Skill orchestration, pass shortlisted skill worker_id values to "
                                + "symphony_compose_graph.candidate_skill_ids. "
                                + "Do not read every skill or explore skill names as branch ids. "
                                + "This is not an execution tool or a full execution plan. If the index is missing or stale, "
                                + "follow the returned instruction to call skill_index_build once, then retry.",
                        nodeIdsInputParams(
                                "Branch node ids to explore. Use first-level category ids from the system "
                                        + "prompt or branch ids returned by previous retrieval results. Do not use ['ROOT']."),
                        inputs -> this.skillBranchExplore(toStringList(inputs.get("node_ids")))),
                makeTool(
                        "skill_branch_peek",
                        "Lightweight skill-directory preview tool for installed skills. "
                                + "Use this only when you are unsure whether a branch is worth exploring. "
                                + "It returns child branch summaries and coverage information; it does not return full leaf skill "
                                + "details, execute skills, or plan the task. Use skill_branch_explore to disclose actual "
                                + "skill entries when a branch looks relevant. If the index is missing or stale, follow the "
                                + "returned instruction to call skill_index_build once, then retry.",
                        nodeIdsInputParams(
                                "Branch node ids to preview. Use ['ROOT'] only when you need to rediscover "
                                        + "top-level branch summaries."),
                        inputs -> this.skillBranchPeek(toStringList(inputs.get("node_ids"))))
        ));
    }

    /**
     * Wrap a function as a {@link LocalFunction} tool, matching the existing
     * toolkit registration convention (see {@link SkillToolkit#makeTool}).
     *
     * @param name         tool name
     * @param description  tool description
     * @param inputParams  input schema map
     * @param func         tool function
     * @return the wrapped tool
     */
    private static Tool makeTool(
            String name,
            String description,
            Map<String, Object> inputParams,
            java.util.function.Function<Map<String, Object>, Object> func) {
        ToolCard card = ToolCard.builder()
                .id(name)
                .name(name)
                .description(description)
                .inputParams(inputParams)
                .build();
        return new LocalFunction(card, func);
    }

    /**
     * Build the empty-object input-schema (no parameters), mirroring Python's
     * {@code {"type": "object", "properties": {}, "required": []}}.
     *
     * @return the input-params map
     */
    private static Map<String, Object> emptyObjectInputParams() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", new LinkedHashMap<>());
        params.put("required", Collections.emptyList());
        return params;
    }

    /**
     * Build the input schema for a tool that takes a {@code node_ids} string
     * array, mirroring Python's {@code node_ids} parameter.
     *
     * @param description description for the {@code node_ids} parameter
     * @return the input-params map
     */
    private static Map<String, Object> nodeIdsInputParams(String description) {
        Map<String, Object> items = new LinkedHashMap<>();
        items.put("type", "string");

        Map<String, Object> nodeIds = new LinkedHashMap<>();
        nodeIds.put("type", "array");
        nodeIds.put("items", items);
        nodeIds.put("description", description);

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("node_ids", nodeIds);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", properties);
        params.put("required", Collections.singletonList("node_ids"));
        return params;
    }

    /**
     * Coerce a tool-input value (string JSON, list, or single item) into a
     * list of strings. Mirrors the helper in {@link SymphonyToolkit} so the
     * model may pass {@code node_ids} either as a real array or a JSON string.
     *
     * @param value the raw input value
     * @return the coerced list of strings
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
                    List<?> parsed = com.openjiuwen.swarm.common.Json.MAPPER.readValue(trimmed, List.class);
                    return toStringList(parsed);
                } catch (Exception ignored) {
                    // fall through
                }
            }
            return new ArrayList<>(Collections.singletonList(s));
        }
        return new ArrayList<>(Collections.singletonList(String.valueOf(value)));
    }
}
