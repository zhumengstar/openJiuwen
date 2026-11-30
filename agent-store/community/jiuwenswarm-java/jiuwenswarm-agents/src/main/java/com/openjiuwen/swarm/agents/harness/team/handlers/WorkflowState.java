/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team.handlers;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Workflow state models — aggregate state for a single workflow run.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/team/handlers/workflow_state.py}.
 *
 * <p>This file bundles several tightly-coupled types that the Python original
 * keeps in one module:
 * <ul>
 *   <li>{@link PhasePlan} — one phase entry from the script META {@code phases} list</li>
 *   <li>{@link WorkflowProgress} — incoming workflow progress event data</li>
 *   <li>{@link WorkflowAgentActivity} — a single activity entry for a workflow agent</li>
 *   <li>{@link WorkflowAgentState} — state of a single agent within a workflow phase</li>
 *   <li>{@link WorkflowPhaseState} — state of a single phase within a workflow run</li>
 *   <li>{@link WorkflowRunState} — complete state of a single workflow run</li>
 * </ul>
 *
 * <p>{@code PhasePlan} and {@link WorkflowProgress} mirror the Python workflow
 * event fields. Agent Core Java exposes only a generic Team event schema, so
 * these DTOs remain Swarm-owned typed projections at that adapter boundary.
 */
public final class WorkflowState {

    private WorkflowState() {
    }

    // Fallback names when an event carries no phase / label — placeholder
    // values, not real author-written ones. Kind-aware so a label-less human()
    // node surfaces as "unnamed human" instead of the misleading "agent".
    static final String UNNAMED_PHASE = "unnamed phase";
    static final String UNNAMED_HUMAN = "unnamed human";
    static final String UNNAMED_AGENT = "unnamed agent";

    private static final Logger LOGGER =
            Logger.getLogger(WorkflowState.class.getName());

    // -------------------------------------------------------------------------
    // Slug helper — for ID generation
    // -------------------------------------------------------------------------

    private static final Pattern NON_ALNUM_RE = Pattern.compile("[^a-z0-9]+");
    private static final Pattern MULTI_DASH_RE = Pattern.compile("-{2,}");

    /**
     * Convert a name string to a lowercase slug with single dashes.
     *
     * @param name the name to slugify
     * @return a lowercase slug; {@code "anon"} when the result would be empty
     */
    static String slugify(String name) {
        if (name == null) {
            return "anon";
        }
        String s = NON_ALNUM_RE.matcher(name.toLowerCase(Locale.ROOT).trim()).replaceAll("-");
        s = MULTI_DASH_RE.matcher(s).replaceAll("-");
        s = stripTrailingDash(stripLeadingDash(s));
        return s.isEmpty() ? "anon" : s;
    }

    private static String stripLeadingDash(String s) {
        while (s.startsWith("-")) {
            s = s.substring(1);
        }
        return s;
    }

    private static String stripTrailingDash(String s) {
        while (s.endsWith("-")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    // -------------------------------------------------------------------------
    // PhasePlan — mirrors WorkflowProgressTeamEvent fields
    // -------------------------------------------------------------------------

    /**
     * One phase entry from the script's META {@code phases} list.
     *
     * <p>Mirrors agent-core {@code PhasePlan} (dataclass). Normalized by the
     * engine before emitting {@code WORKFLOW_STARTED}, so downstream receives
     * uniform structured entries — no {@code instanceof} checks needed.
     */
    public static final class PhasePlan {
        private String title;
        private String description;

        public PhasePlan() {
        }

        public PhasePlan(String title, String description) {
            this.title = title;
            this.description = description;
        }

        public String getTitle() {
            return title;
        }

        public void setTitle(String title) {
            this.title = title;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
        }
    }

    // -------------------------------------------------------------------------
    // WorkflowProgress — incoming event data
    // -------------------------------------------------------------------------

    /**
     * Incoming workflow progress event data.
     *
     * <p>Field mapping from agent-core {@code WorkflowProgressTeamEvent}:
     * {@code kind}, {@code run_id}, {@code workflow_name}, {@code description},
     * {@code phase}, {@code label}, {@code prompt}, {@code model},
     * {@code outcome}, {@code text} (free narration text; term phrase on
     * {@code workflow_started}/{@code completed}), {@code correlation_id}
     * (session turn id on {@code AGENT_STARTED} for agent_session /
     * human_session / human; NOT plain agent()), {@code node_type}
     * (AGENT_STARTED only: agent/agent_session/human/human_session; sole
     * source of node kind — kind derives: node_type in {human, human_session}
     * -> human), {@code agent_id} (AGENT_*: deterministic resume-stable node
     * id), {@code answer} (HUMAN_REPLIED: the person's raw reply text).
     */
    public static final class WorkflowProgress {
        private String kind;
        private String runId;
        private String workflowName;
        private String description;
        private String phase;
        private String label;
        private String prompt;
        private String model;
        private String outcome;
        private String text;
        private List<PhasePlan> phases;
        private String correlationId;
        private String nodeType;
        private String agentId;
        private String answer;
        private Integer tokens;
        private Map<String, Object> budget;
        private String phaseType;
        private String nestedPhase;
        private String parentPhase;

        public WorkflowProgress() {
        }

        public String getKind() {
            return kind;
        }

        public void setKind(String kind) {
            this.kind = kind;
        }

        public String getRunId() {
            return runId;
        }

        public void setRunId(String runId) {
            this.runId = runId;
        }

        public String getWorkflowName() {
            return workflowName;
        }

        public void setWorkflowName(String workflowName) {
            this.workflowName = workflowName;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
        }

        public String getPhase() {
            return phase;
        }

        public void setPhase(String phase) {
            this.phase = phase;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(String label) {
            this.label = label;
        }

        public String getPrompt() {
            return prompt;
        }

        public void setPrompt(String prompt) {
            this.prompt = prompt;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public String getOutcome() {
            return outcome;
        }

        public void setOutcome(String outcome) {
            this.outcome = outcome;
        }

        public String getText() {
            return text;
        }

        public void setText(String text) {
            this.text = text;
        }

        public List<PhasePlan> getPhases() {
            return phases;
        }

        public void setPhases(List<PhasePlan> phases) {
            this.phases = phases;
        }

        public String getCorrelationId() {
            return correlationId;
        }

        public void setCorrelationId(String correlationId) {
            this.correlationId = correlationId;
        }

        public String getNodeType() {
            return nodeType;
        }

        public void setNodeType(String nodeType) {
            this.nodeType = nodeType;
        }

        public String getAgentId() {
            return agentId;
        }

        public void setAgentId(String agentId) {
            this.agentId = agentId;
        }

        public String getAnswer() {
            return answer;
        }

        public void setAnswer(String answer) {
            this.answer = answer;
        }

        public Integer getTokens() {
            return tokens;
        }

        public void setTokens(Integer tokens) {
            this.tokens = tokens;
        }

        public Map<String, Object> getBudget() {
            return budget;
        }

        public void setBudget(Map<String, Object> budget) {
            this.budget = budget;
        }

        public String getPhaseType() {
            return phaseType;
        }

        public void setPhaseType(String phaseType) {
            this.phaseType = phaseType;
        }

        public String getNestedPhase() {
            return nestedPhase;
        }

        public void setNestedPhase(String nestedPhase) {
            this.nestedPhase = nestedPhase;
        }

        public String getParentPhase() {
            return parentPhase;
        }

        public void setParentPhase(String parentPhase) {
            this.parentPhase = parentPhase;
        }
    }

    // -------------------------------------------------------------------------
    // WorkflowAgentActivity
    // -------------------------------------------------------------------------

    /**
     * A single activity entry for a workflow agent.
     *
     * <p>Agent lifecycle (started/completed/failed) is already captured by
     * {@code status} / {@code startedAt} / {@code completedAt} /
     * {@code outcome} / {@code error} / {@code durationMs} on
     * {@link WorkflowAgentState} itself, so no status-type activity is
     * written. Tool-call activity ({@code type="tool_call"} /
     * {@code "tool_result"}) requires upstream structured data which is not
     * yet available. {@code activity} on {@link WorkflowAgentState} is
     * always empty.
     *
     * <p>Human nodes never produce activity (their question/answer live on
     * {@code humanPrompt} / {@code humanReply}); only agent nodes' tool_call /
     * tool_result activity is recorded here.
     */
    public static final class WorkflowAgentActivity {
        private String timestamp; // required — every entry must be timestamped
        private String type;      // "tool_call" | "tool_result" (pending upstream)
        private String content = "";
        // reserved — tool calls require upstream WorkflowProgressEvent extension
        private String toolName;
        private String toolCallId;
        private String toolResultPreview;

        public WorkflowAgentActivity() {
        }

        public WorkflowAgentActivity(String timestamp, String type) {
            this.timestamp = timestamp;
            this.type = type;
        }

        public String getTimestamp() {
            return timestamp;
        }

        public void setTimestamp(String timestamp) {
            this.timestamp = timestamp;
        }

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }

        public String getContent() {
            return content;
        }

        public void setContent(String content) {
            this.content = content;
        }

        public String getToolName() {
            return toolName;
        }

        public void setToolName(String toolName) {
            this.toolName = toolName;
        }

        public String getToolCallId() {
            return toolCallId;
        }

        public void setToolCallId(String toolCallId) {
            this.toolCallId = toolCallId;
        }

        public String getToolResultPreview() {
            return toolResultPreview;
        }

        public void setToolResultPreview(String toolResultPreview) {
            this.toolResultPreview = toolResultPreview;
        }

        /**
         * Serialize to a map for event payload (excludes null-valued fields).
         *
         * @return a non-null map; never includes keys whose value is null
         */
        public Map<String, Object> toDict() {
            Map<String, Object> m = new LinkedHashMap<>();
            putIfNotNull(m, "timestamp", timestamp);
            putIfNotNull(m, "type", type);
            putIfNotNull(m, "content", content);
            putIfNotNull(m, "tool_name", toolName);
            putIfNotNull(m, "tool_call_id", toolCallId);
            putIfNotNull(m, "tool_result_preview", toolResultPreview);
            return m;
        }
    }

    // -------------------------------------------------------------------------
    // WorkflowAgentState
    // -------------------------------------------------------------------------

    /**
     * State of a single agent within a workflow phase.
     */
    public static final class WorkflowAgentState {
        private String id;
        private String name;
        private String status = "running"; // running/completed/failed/waiting_for_human
        private String model;
        private String prompt;
        private List<WorkflowAgentActivity> activity = new ArrayList<>();
        private String outcome;
        private String error;
        private String startedAt;
        private String completedAt;
        // reserved — pending upstream token accounting
        private Integer tokenCount;
        private Integer durationMs;
        private String kind = "agent"; // "agent" | "human"
        private String nodeType;
        private String correlationId;
        private String humanPrompt;
        private String humanReply;

        public WorkflowAgentState() {
        }

        public WorkflowAgentState(String id, String name) {
            this.id = id;
            this.name = name;
        }

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getStatus() {
            return status;
        }

        public void setStatus(String status) {
            this.status = status;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public String getPrompt() {
            return prompt;
        }

        public void setPrompt(String prompt) {
            this.prompt = prompt;
        }

        public List<WorkflowAgentActivity> getActivity() {
            return activity;
        }

        public void setActivity(List<WorkflowAgentActivity> activity) {
            this.activity = activity;
        }

        public String getOutcome() {
            return outcome;
        }

        public void setOutcome(String outcome) {
            this.outcome = outcome;
        }

        public String getError() {
            return error;
        }

        public void setError(String error) {
            this.error = error;
        }

        public String getStartedAt() {
            return startedAt;
        }

        public void setStartedAt(String startedAt) {
            this.startedAt = startedAt;
        }

        public String getCompletedAt() {
            return completedAt;
        }

        public void setCompletedAt(String completedAt) {
            this.completedAt = completedAt;
        }

        public Integer getTokenCount() {
            return tokenCount;
        }

        public void setTokenCount(Integer tokenCount) {
            this.tokenCount = tokenCount;
        }

        public Integer getDurationMs() {
            return durationMs;
        }

        public void setDurationMs(Integer durationMs) {
            this.durationMs = durationMs;
        }

        public String getKind() {
            return kind;
        }

        public void setKind(String kind) {
            this.kind = kind;
        }

        public String getNodeType() {
            return nodeType;
        }

        public void setNodeType(String nodeType) {
            this.nodeType = nodeType;
        }

        public String getCorrelationId() {
            return correlationId;
        }

        public void setCorrelationId(String correlationId) {
            this.correlationId = correlationId;
        }

        public String getHumanPrompt() {
            return humanPrompt;
        }

        public void setHumanPrompt(String humanPrompt) {
            this.humanPrompt = humanPrompt;
        }

        public String getHumanReply() {
            return humanReply;
        }

        public void setHumanReply(String humanReply) {
            this.humanReply = humanReply;
        }

        /**
         * Serialize to a map for event payload (excludes null-valued fields).
         *
         * @return a non-null map; never includes keys whose value is null
         */
        public Map<String, Object> toDict() {
            Map<String, Object> m = new LinkedHashMap<>();
            putIfNotNull(m, "id", id);
            putIfNotNull(m, "name", name);
            putIfNotNull(m, "status", status);
            putIfNotNull(m, "model", model);
            putIfNotNull(m, "prompt", prompt);
            if (activity != null && !activity.isEmpty()) {
                m.put("activity", activityList(activity));
            }
            putIfNotNull(m, "outcome", outcome);
            putIfNotNull(m, "error", error);
            putIfNotNull(m, "started_at", startedAt);
            putIfNotNull(m, "completed_at", completedAt);
            putIfNotNull(m, "token_count", tokenCount);
            putIfNotNull(m, "duration_ms", durationMs);
            putIfNotNull(m, "kind", kind);
            putIfNotNull(m, "node_type", nodeType);
            putIfNotNull(m, "correlation_id", correlationId);
            putIfNotNull(m, "human_prompt", humanPrompt);
            putIfNotNull(m, "human_reply", humanReply);
            return m;
        }

        private static List<Map<String, Object>> activityList(List<WorkflowAgentActivity> list) {
            List<Map<String, Object>> out = new ArrayList<>(list.size());
            for (WorkflowAgentActivity a : list) {
                out.add(a.toDict());
            }
            return out;
        }
    }

    // -------------------------------------------------------------------------
    // WorkflowPhaseState
    // -------------------------------------------------------------------------

    /**
     * State of a single phase within a workflow run.
     */
    public static final class WorkflowPhaseState {
        private String id;
        private String name;
        private String description;
        private String status = "running"; // running/completed/failed/planned
        private int agentCount = 0;
        private int completedAgentCount = 0;
        private List<WorkflowAgentState> agents = new ArrayList<>();
        private String phaseType;
        private String parentPhase;

        public WorkflowPhaseState() {
        }

        public WorkflowPhaseState(String id, String name) {
            this.id = id;
            this.name = name;
        }

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
        }

        public String getStatus() {
            return status;
        }

        public void setStatus(String status) {
            this.status = status;
        }

        public int getAgentCount() {
            return agentCount;
        }

        public void setAgentCount(int agentCount) {
            this.agentCount = agentCount;
        }

        public int getCompletedAgentCount() {
            return completedAgentCount;
        }

        public void setCompletedAgentCount(int completedAgentCount) {
            this.completedAgentCount = completedAgentCount;
        }

        public List<WorkflowAgentState> getAgents() {
            return agents;
        }

        public void setAgents(List<WorkflowAgentState> agents) {
            this.agents = agents;
        }

        public String getPhaseType() {
            return phaseType;
        }

        public void setPhaseType(String phaseType) {
            this.phaseType = phaseType;
        }

        public String getParentPhase() {
            return parentPhase;
        }

        public void setParentPhase(String parentPhase) {
            this.parentPhase = parentPhase;
        }

        /**
         * Serialize to a map for event payload (excludes null-valued fields).
         */
        public Map<String, Object> toDict() {
            Map<String, Object> m = new LinkedHashMap<>();
            putIfNotNull(m, "id", id);
            putIfNotNull(m, "name", name);
            putIfNotNull(m, "description", description);
            putIfNotNull(m, "status", status);
            m.put("agent_count", agentCount);
            m.put("completed_agent_count", completedAgentCount);
            if (agents != null) {
                List<Map<String, Object>> agentList = new ArrayList<>(agents.size());
                for (WorkflowAgentState a : agents) {
                    agentList.add(a.toDict());
                }
                m.put("agents", agentList);
            } else {
                m.put("agents", new ArrayList<Map<String, Object>>());
            }
            putIfNotNull(m, "phase_type", phaseType);
            putIfNotNull(m, "parent_phase", parentPhase);
            return m;
        }
    }

    // -------------------------------------------------------------------------
    // _BackfillTerminalCtx — inputs for WorkflowRunState._backfillTerminal
    // -------------------------------------------------------------------------

    /**
     * Inputs for {@link WorkflowRunState#backfillTerminal(BackfillTerminalCtx)}.
     */
    static final class BackfillTerminalCtx {
        final WorkflowPhaseState phase;
        final WorkflowAgentState agent;
        final WorkflowProgress progress;
        final String status;
        final String outcome;
        final String error;

        BackfillTerminalCtx(WorkflowPhaseState phase, WorkflowAgentState agent,
                            WorkflowProgress progress, String status,
                            String outcome, String error) {
            this.phase = phase;
            this.agent = agent;
            this.progress = progress;
            this.status = status;
            this.outcome = outcome;
            this.error = error;
        }
    }

    // -------------------------------------------------------------------------
    // WorkflowRunState — complete state of a single workflow run
    // -------------------------------------------------------------------------

    /**
     * Complete state of a single workflow run.
     *
     * <p>Maintains aggregate state, provides {@link #apply(WorkflowProgress)}
     * -> delta for incremental push, and {@link #toWorkflowRunDict()} for
     * full snapshots.
     */
    public static final class WorkflowRunState {
        private String id = "";
        private String name = "";
        private String summary = "";
        private String status = "running"; // running/completed/failed/stopped
        private int agentCount = 0;
        private int completedAgentCount = 0;
        private String startedAt;
        private String completedAt;
        private String script;
        private String result;
        private String error;
        private List<String> logs = new ArrayList<>();
        private List<WorkflowPhaseState> phases = new ArrayList<>();

        // reserved — pending upstream token accounting
        private Integer tokenCount;
        private Integer durationMs;
        private Integer estimatedTokenCount;
        private Map<String, Object> budget;

        // Private mutable state for ID generation sequencing (not serialized)
        private int phaseCounter = 0; // Global phase counter (1-based)
        private final Map<String, Integer> agentSlugCounter = new LinkedHashMap<>();
        // Last phase entered via agent events (not serialized). Drives phase sealing:
        // when the next agent event carries a different phase name, the previous
        // phase is finalized. See switchToPhase.
        private WorkflowPhaseState lastPhase;

        private static final Logger LOG =
                Logger.getLogger(WorkflowRunState.class.getName());

        /** Kinds that have a dedicated handler. */
        private static final Map<String, String> KIND_HANDLERS;
        static {
            Map<String, String> h = new LinkedHashMap<>();
            h.put("workflow_started", "_on_workflow_started");
            h.put("phase", "_on_phase");
            h.put("agent_started", "_on_agent_started");
            h.put("agent_completed", "_on_agent_completed");
            h.put("agent_failed", "_on_agent_failed");
            h.put("human_prompt", "_on_human_prompt");
            h.put("human_replied", "_on_human_replied");
            h.put("workflow_completed", "_on_workflow_completed");
            h.put("workflow_failed", "_on_workflow_failed");
            h.put("log", "_on_log");
            KIND_HANDLERS = Collections.unmodifiableMap(h);
        }

        /** Terminal statuses for a run / agent. */
        static final Set<String> TERMINAL_STATUSES =
                Set.of("completed", "failed", "stopped");

        /** Non-terminal statuses that mark an agent as still in-flight at teardown. */
        private static final Set<String> AGENT_INFLIGHT_STATUSES =
                Set.of("running", "waiting_for_human");

        /** Statuses that block the label-fallback locator. */
        private static final Set<String> AGENT_NON_LOCATABLE_STATUSES =
                Set.of("completed", "failed", "stopped", "waiting_for_human");

        // -----------------------------------------------------------------
        // Public accessors
        // -----------------------------------------------------------------

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getSummary() {
            return summary;
        }

        public void setSummary(String summary) {
            this.summary = summary;
        }

        public String getStatus() {
            return status;
        }

        public void setStatus(String status) {
            this.status = status;
        }

        public int getAgentCount() {
            return agentCount;
        }

        public void setAgentCount(int agentCount) {
            this.agentCount = agentCount;
        }

        public int getCompletedAgentCount() {
            return completedAgentCount;
        }

        public void setCompletedAgentCount(int completedAgentCount) {
            this.completedAgentCount = completedAgentCount;
        }

        public String getStartedAt() {
            return startedAt;
        }

        public void setStartedAt(String startedAt) {
            this.startedAt = startedAt;
        }

        public String getCompletedAt() {
            return completedAt;
        }

        public void setCompletedAt(String completedAt) {
            this.completedAt = completedAt;
        }

        public String getScript() {
            return script;
        }

        public void setScript(String script) {
            this.script = script;
        }

        public String getResult() {
            return result;
        }

        public void setResult(String result) {
            this.result = result;
        }

        public String getError() {
            return error;
        }

        public void setError(String error) {
            this.error = error;
        }

        public List<String> getLogs() {
            return logs;
        }

        public void setLogs(List<String> logs) {
            this.logs = logs;
        }

        public List<WorkflowPhaseState> getPhases() {
            return phases;
        }

        public void setPhases(List<WorkflowPhaseState> phases) {
            this.phases = phases;
        }

        public Integer getTokenCount() {
            return tokenCount;
        }

        public void setTokenCount(Integer tokenCount) {
            this.tokenCount = tokenCount;
        }

        public Integer getDurationMs() {
            return durationMs;
        }

        public void setDurationMs(Integer durationMs) {
            this.durationMs = durationMs;
        }

        public Integer getEstimatedTokenCount() {
            return estimatedTokenCount;
        }

        public void setEstimatedTokenCount(Integer estimatedTokenCount) {
            this.estimatedTokenCount = estimatedTokenCount;
        }

        public Map<String, Object> getBudget() {
            return budget;
        }

        public void setBudget(Map<String, Object> budget) {
            this.budget = budget;
        }

        /**
         * Return whether the workflow has reached a terminal status.
         */
        public boolean isTerminal() {
            return isTerminalStatus(status);
        }

        // -----------------------------------------------------------------
        // Static helpers
        // -----------------------------------------------------------------

        static boolean isTerminalStatus(String status) {
            return TERMINAL_STATUSES.contains(status);
        }

        /**
         * Return current local time as timezone-aware ISO 8601 string.
         *
         * <p>Matches agent-core memory/timestamp convention:
         * {@code datetime.now(timezone.utc).astimezone()} so the offset is
         * inline (e.g. {@code +08:00} on China hosts) rather than bare UTC.
         */
        static String nowIso() {
            ZonedDateTime zoned = Instant.now().atZone(ZoneId.systemDefault());
            return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(zoned);
        }

        /**
         * Calculate duration in milliseconds between two ISO timestamps.
         */
        static int calcDurationMs(String startedAt, String completedAt) {
            try {
                ZonedDateTime start = parseIso(startedAt);
                ZonedDateTime end = parseIso(completedAt);
                long millis = end.toInstant().toEpochMilli() - start.toInstant().toEpochMilli();
                return (int) millis;
            } catch (DateTimeParseException e) {
                LOG.warning("[WorkflowRunState] calc_duration_ms parse failed: start="
                        + startedAt + " end=" + completedAt + " err=" + e.getMessage());
                return 0;
            }
        }

        private static ZonedDateTime parseIso(String ts) {
            if (ts == null) {
                throw new DateTimeParseException("null timestamp", "", 0);
            }
            try {
                return ZonedDateTime.parse(ts, DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            } catch (DateTimeParseException e) {
                // Fall back to LocalDateTime without offset (treat as system default zone)
                LocalDateTime ldt = LocalDateTime.parse(ts, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
                return ldt.atZone(ZoneId.systemDefault());
            }
        }

        /**
         * Fallback locator: last same-label agent not yet terminal.
         *
         * <p>Main path resolves by {@code agentId} / {@code correlationId}
         * (see {@link #resolveAgent}); this only handles legacy events
         * without those ids. Returning the last non-terminal match (rather
         * than the first) lands a late completion on the currently-running
         * instance — e.g. the 2nd iteration of a same-label loop, not the
         * already-completed 1st.
         */
        static WorkflowAgentState findAgentInPhase(WorkflowPhaseState phase, String agentLabel) {
            WorkflowAgentState lastRunning = null;
            for (WorkflowAgentState agent : phase.getAgents()) {
                if (agent.getName().equals(agentLabel)
                        && !AGENT_NON_LOCATABLE_STATUSES.contains(agent.getStatus())) {
                    lastRunning = agent;
                }
            }
            return lastRunning;
        }

        /**
         * Last same-label agent sealed {@code completed} without an outcome yet.
         *
         * <p>Phase switches and workflow teardown can mark still-running agents
         * as {@code completed} before {@code agent_completed} arrives. When
         * {@code agentId} is missing or mismatched, fall back to the most
         * recent outcome-less completed instance with the same label.
         */
        static WorkflowAgentState findCompletedAgentNeedingOutcome(
                WorkflowPhaseState phase, String agentLabel) {
            List<WorkflowAgentState> agents = phase.getAgents();
            for (int i = agents.size() - 1; i >= 0; i--) {
                WorkflowAgentState agent = agents.get(i);
                if (agent.getName().equals(agentLabel)
                        && "completed".equals(agent.getStatus())
                        && (agent.getOutcome() == null || agent.getOutcome().isEmpty())) {
                    return agent;
                }
            }
            return null;
        }

        // -----------------------------------------------------------------
        // apply / finalize_if_running
        // -----------------------------------------------------------------

        /**
         * Apply a progress event, update state, return incremental delta map.
         *
         * @return the delta map, or {@code null} if no push is needed
         *         (e.g. log, or unknown kind)
         */
        public Map<String, Object> apply(WorkflowProgress progress) {
            String kind = progress.getKind();
            String handler = KIND_HANDLERS.get(kind);
            if (handler == null) {
                return null;
            }
            switch (handler) {
                case "_on_workflow_started":
                    return onWorkflowStarted(progress);
                case "_on_phase":
                    return onPhase(progress);
                case "_on_agent_started":
                    return onAgentStarted(progress);
                case "_on_agent_completed":
                    return onAgentCompleted(progress);
                case "_on_agent_failed":
                    return onAgentFailed(progress);
                case "_on_human_prompt":
                    return onHumanPrompt(progress);
                case "_on_human_replied":
                    return onHumanReplied(progress);
                case "_on_workflow_completed":
                    return onWorkflowCompleted(progress);
                case "_on_workflow_failed":
                    return onWorkflowFailed(progress);
                case "_on_log":
                    return onLog(progress);
                default:
                    return null;
            }
        }

        /**
         * Force a non-terminal run to a terminal status. Returns {@code true} if changed.
         *
         * <p>Used when the owning team runtime is torn down without a
         * {@code workflow_completed} / {@code workflow_failed} event (e.g.
         * session cancel or stop). Without this, a run left in
         * {@code running} would persist that status to the checkpoint
         * forever — no further events will ever arrive, so a restored
         * snapshot would show a perpetually-running workflow.
         */
        public boolean finalizeIfRunning(String terminalStatus) {
            if (isTerminal()) {
                return false;
            }
            finalizeWorkflow(terminalStatus, null, null);
            return true;
        }

        // -----------------------------------------------------------------
        // Terminal stamping helpers
        // -----------------------------------------------------------------

        /** Set workflow to a terminal status with completion timestamp and duration. */
        void stampWorkflowTerminal(String status) {
            this.status = status;
            this.completedAt = nowIso();
            if (startedAt != null) {
                this.durationMs = calcDurationMs(startedAt, completedAt);
            }
        }

        /**
         * Finalize any still-running agents in {@code phase} to {@code terminalStatus}.
         *
         * <p>A node left {@code waiting_for_human} at teardown (the run was
         * torn down while a human_session turn was pending) is also closed —
         * otherwise the frontend would spin forever on a reply that will
         * never arrive.
         *
         * <p>Counters are derived, so after stamping we refresh the phase
         * card — otherwise the teardown / phase-seal path (which does not
         * go through {@link #bumpCompletion}) would leave
         * {@code completedAgentCount} stale.
         */
        void finalizeRunningAgents(WorkflowPhaseState phase, String terminalStatus) {
            for (WorkflowAgentState agent : phase.getAgents()) {
                if (AGENT_INFLIGHT_STATUSES.contains(agent.getStatus())) {
                    stampAgentTerminal(agent, terminalStatus);
                }
            }
            refreshPhaseCounts(phase);
        }

        /**
         * Mark all running phases and their running agents as terminal.
         *
         * <p>Only {@code running} phases are affected. A {@code planned} phase
         * that never started (no agent ever entered it) is left untouched on
         * purpose — by design an unexecuted/skipped phase stays
         * {@code planned} in the terminal snapshot rather than being forced
         * to a terminal status.
         */
        void finalizeRunningPhases(String terminalStatus) {
            for (WorkflowPhaseState phase : phases) {
                if ("running".equals(phase.getStatus())) {
                    phase.setStatus(terminalStatus);
                }
                finalizeRunningAgents(phase, terminalStatus);
            }
        }

        /**
         * Transition workflow to terminal status, finalize phases/agents, return delta.
         */
        Map<String, Object> finalizeWorkflow(
                String status, String result, String error) {
            stampWorkflowTerminal(status);
            if (result != null) {
                this.result = result;
            }
            if (error != null) {
                this.error = error;
            }
            finalizeRunningPhases(status);
            // Re-aggregate parent cards after all leaf/child phases were finalized —
            // finalizeRunningAgents refreshed each card, but parent totals are a
            // derived sum over children and must be recomputed here so the terminal
            // delta's parent done/total matches its children.
            for (WorkflowPhaseState phase : phases) {
                if (phase.getParentPhase() != null
                        && "child".equals(phase.getPhaseType())) {
                    WorkflowPhaseState parent = findParentAuthorPhase(phase.getParentPhase());
                    if (parent != null) {
                        refreshParentCounts(parent);
                    }
                }
            }
            refreshRunAgentCounts();
            return buildTerminalDelta();
        }

        // -----------------------------------------------------------------
        // ID generation
        // -----------------------------------------------------------------

        /**
         * Generate a phase ID: slug for first phase, slug+global_seq for subsequent.
         *
         * <p>First phase gets just its slug as ID. Subsequent phases get slug +
         * global sequence number appended, ensuring uniqueness across different
         * phase names.
         */
        String generatePhaseId(String phaseName) {
            String slug = slugify(phaseName);
            phaseCounter += 1;
            return slug + "-" + phaseCounter;
        }

        /**
         * Generate an agent ID: slugified label + per-slug sequence number.
         *
         * <p>Per-slug counter is always appended, so same-name agents within
         * a phase get incrementing sequence numbers.
         */
        String generateAgentId(String agentLabel) {
            String slug = slugify(agentLabel);
            int counter = agentSlugCounter.getOrDefault(slug, 0) + 1;
            agentSlugCounter.put(slug, counter);
            return slug + "-" + counter;
        }

        // -----------------------------------------------------------------
        // Phase lookup
        // -----------------------------------------------------------------

        /** Find a phase by its name string. */
        WorkflowPhaseState findPhaseByName(String phaseName) {
            for (WorkflowPhaseState phase : phases) {
                if (phase.getName().equals(phaseName)) {
                    return phase;
                }
            }
            return null;
        }

        /** Find a child phase (phaseType="child") by name. */
        WorkflowPhaseState findChildPhaseByName(String name) {
            for (WorkflowPhaseState ph : phases) {
                if ("child".equals(ph.getPhaseType()) && ph.getName().equals(name)) {
                    return ph;
                }
            }
            return null;
        }

        /**
         * Return the author phase with the given name, or the last non-child phase.
         *
         * @param name the author-phase name to look for; if {@code null}, return
         *             the last non-child phase (or {@code null} when none)
         */
        WorkflowPhaseState findParentAuthorPhase(String name) {
            if (name != null) {
                for (WorkflowPhaseState ph : phases) {
                    if (!"child".equals(ph.getPhaseType()) && ph.getName().equals(name)) {
                        return ph;
                    }
                }
                return null;
            }
            for (int i = phases.size() - 1; i >= 0; i--) {
                WorkflowPhaseState ph = phases.get(i);
                if (!"child".equals(ph.getPhaseType())) {
                    return ph;
                }
            }
            return null;
        }

        // -----------------------------------------------------------------
        // Phase switching
        // -----------------------------------------------------------------

        /**
         * Enter {@code phaseName} (running), sealing the previous phase on change.
         *
         * <p>Driven by the {@code phase} field of agent events. When
         * {@code phaseName} differs from {@code lastPhase.name}, the previous
         * phase — if still {@code running} — is finalized to
         * {@code completed} together with its still-running agents.
         *
         * <p>Same-name phase cards are reused (one card per phase name, not
         * per iteration): the found card is flipped back to {@code running}
         * regardless of its prior status (planned/running/completed/failed)
         * so the state may jump forward and back across iterations. Agents
         * and counters keep accumulating on that same card.
         *
         * @return a result holding the target phase and the sealed phase (or null)
         */
        SwitchResult switchToPhase(String phaseName) {
            WorkflowPhaseState target = findPhaseByName(phaseName);
            if (target == null) {
                String phaseId = generatePhaseId(phaseName);
                target = new WorkflowPhaseState();
                target.setId(phaseId);
                target.setName(phaseName);
                target.setStatus("running");
                phases.add(target);
                LOG.warning("[WF_DBG WorkflowRunState] phase " + phaseName
                        + " not in plan, created on the fly");
            } else {
                // Reuse the same-name card; flip it back to running so the state may
                // jump (e.g. completed -> running on a later iteration). Agents and
                // counters keep accumulating on this card.
                target.setStatus("running");
            }

            WorkflowPhaseState sealed = null;
            WorkflowPhaseState prev = lastPhase;
            boolean canSealPrev = prev != null
                    && prev != target
                    && !prev.getName().equals(phaseName)
                    && "running".equals(prev.getStatus());
            if (canSealPrev) {
                prev.setStatus("completed");
                finalizeRunningAgents(prev, "completed");
                sealed = prev;
                LOG.info("[WF_DBG WorkflowRunState] phase " + prev.getName()
                        + " -> completed (sealed on switch to " + phaseName + ")");
            }

            lastPhase = target;
            return new SwitchResult(target, sealed);
        }

        /** Result of {@link #switchToPhase(String)}: target + sealed-or-null. */
        static final class SwitchResult {
            final WorkflowPhaseState target;
            final WorkflowPhaseState sealed;

            SwitchResult(WorkflowPhaseState target, WorkflowPhaseState sealed) {
                this.target = target;
                this.sealed = sealed;
            }
        }

        // -----------------------------------------------------------------
        // Agent resolution
        // -----------------------------------------------------------------

        /**
         * Locate an agent node by priority: agentId -> correlationId -> label fallback.
         *
         * <ol>
         *   <li>{@code agentId} — exact match across all phases
         *       (AGENT_COMPLETED / AGENT_FAILED). The only sound way to
         *       disambiguate same-label nodes in for-loops, multi-turn
         *       sessions, and parallel.</li>
         *   <li>{@code correlationId} — cross-phase match (HUMAN_PROMPT /
         *       HUMAN_REPLIED carry no phase, so this scans every phase).</li>
         *   <li>Fallback — label + last non-terminal instance within the named
         *       phase, then every phase. Only for legacy events without ids.</li>
         * </ol>
         *
         * @return a result holding the phase and agent (each may be null)
         */
        AgentResult resolveAgent(String phaseName, String agentLabel,
                                 String agentId, String correlationId) {
            if (agentId != null) {
                for (WorkflowPhaseState phase : phases) {
                    for (WorkflowAgentState agent : phase.getAgents()) {
                        if (agent.getId().equals(agentId)) {
                            return new AgentResult(phase, agent);
                        }
                    }
                }
            }
            if (correlationId != null) {
                for (WorkflowPhaseState phase : phases) {
                    for (WorkflowAgentState agent : phase.getAgents()) {
                        if (correlationId.equals(agent.getCorrelationId())) {
                            return new AgentResult(phase, agent);
                        }
                    }
                }
            }
            WorkflowPhaseState phase = findPhaseByName(phaseName);
            if (phase != null) {
                WorkflowAgentState agent = findAgentInPhase(phase, agentLabel);
                if (agent != null) {
                    return new AgentResult(phase, agent);
                }
            }
            for (WorkflowPhaseState candidate : phases) {
                WorkflowAgentState agent = findAgentInPhase(candidate, agentLabel);
                if (agent != null) {
                    return new AgentResult(candidate, agent);
                }
            }
            return new AgentResult(null, null);
        }

        /**
         * Resolve the node targeted by a terminal agent_completed / agent_failed.
         *
         * <p>Tries the normal id/label path first. When a late
         * {@code agent_completed} carries an outcome but primary resolve
         * misses (phase seal already stamped the node completed, and agentId
         * may be absent/mismatched), falls back to
         * {@link #resolveSealedAgentForOutcomeBackfill}.
         */
        AgentResult resolveAgentForFinalize(WorkflowProgress progress,
                                            String status, String outcome) {
            String phaseName = progress.getPhase() != null ? progress.getPhase() : UNNAMED_PHASE;
            String agentLabel = progress.getLabel() != null ? progress.getLabel() : "";
            AgentResult res = resolveAgent(
                    phaseName, agentLabel,
                    progress.getAgentId(), progress.getCorrelationId());
            boolean needOutcomeBackfill = (res.phase == null || res.agent == null)
                    && "completed".equals(status)
                    && outcome != null;
            if (needOutcomeBackfill) {
                res = resolveSealedAgentForOutcomeBackfill(phaseName, agentLabel);
            }
            return res;
        }

        /**
         * Find a phase-sealed completed node still missing an outcome.
         *
         * <p>Used when primary {@link #resolveAgent} misses because phase
         * switch / teardown already stamped the node {@code completed} (so
         * the non-terminal label fallback skips it) and {@code agentId} is
         * absent or mismatched. Prefers the named phase, then scans every
         * phase.
         */
        AgentResult resolveSealedAgentForOutcomeBackfill(
                String phaseName, String agentLabel) {
            WorkflowPhaseState phase = findPhaseByName(phaseName);
            if (phase != null) {
                WorkflowAgentState agent = findCompletedAgentNeedingOutcome(phase, agentLabel);
                if (agent != null) {
                    return new AgentResult(phase, agent);
                }
            }
            for (WorkflowPhaseState candidate : phases) {
                WorkflowAgentState agent = findCompletedAgentNeedingOutcome(candidate, agentLabel);
                if (agent != null) {
                    return new AgentResult(candidate, agent);
                }
            }
            return new AgentResult(null, null);
        }

        /** Result of an agent lookup: phase + agent, each possibly null. */
        static final class AgentResult {
            final WorkflowPhaseState phase;
            final WorkflowAgentState agent;

            AgentResult(WorkflowPhaseState phase, WorkflowAgentState agent) {
                this.phase = phase;
                this.agent = agent;
            }
        }

        // -----------------------------------------------------------------
        // Agent terminal stamping / finalization
        // -----------------------------------------------------------------

        /** Set agent to a terminal status with completion timestamp and duration. */
        void stampAgentTerminal(WorkflowAgentState agent, String terminalStatus) {
            agent.setStatus(terminalStatus);
            agent.setCompletedAt(nowIso());
            if (agent.getStartedAt() != null) {
                agent.setDurationMs(calcDurationMs(agent.getStartedAt(), agent.getCompletedAt()));
            }
        }

        /**
         * Resolve agent from progress, mark terminal, bump counters, return phase delta.
         *
         * @return the phase delta map, or {@code null} when the agent could
         *         not be resolved
         */
        Map<String, Object> finalizeAgent(WorkflowProgress progress,
                                          String status, String outcome, String error) {
            applyNestedPhase(progress, "finalize");
            AgentResult res = resolveAgentForFinalize(progress, status, outcome);
            if (res.phase == null || res.agent == null) {
                LOG.warning("[WF_DBG WorkflowRunState] finalize " + status
                        + " dropped: phase=" + progress.getPhase()
                        + " label=" + progress.getLabel()
                        + " agent_id=" + progress.getAgentId());
                return null;
            }

            if (isTerminalStatus(res.agent.getStatus())) {
                return backfillTerminal(new BackfillTerminalCtx(
                        res.phase, res.agent, progress, status, outcome, error));
            }

            stampAgentTerminal(res.agent, status);
            if (outcome != null) {
                res.agent.setOutcome(outcome);
            }
            if (error != null) {
                res.agent.setError(error);
            }

            bumpCompletion(res.phase, progress, res.agent);
            int outcomeLen = (outcome instanceof String) ? outcome.length() : 0;
            LOG.info("[WF_DBG WorkflowRunState] agent " + res.agent.getName()
                    + " -> " + status + ", phase=" + res.phase.getName()
                    + " outcome_len=" + outcomeLen);
            return sealChildAndPropagate(res.phase);
        }

        // -----------------------------------------------------------------
        // Counters / refresh
        // -----------------------------------------------------------------

        /**
         * Run-level totals from real agents only — not parent aggregate fields.
         *
         * <p>{@code completedAgentCount} counts all terminal agents
         * ({@code completed} / {@code failed} / {@code stopped}), not just
         * {@code completed} — aligned with phase-level
         * {@link #refreshPhaseCounts(WorkflowPhaseState)} and the phase-seal
         * check {@link #allAgentsTerminal(WorkflowPhaseState)}.
         *
         * @return a {@code [completed, total]} pair
         */
        int[] leafAgentCounts() {
            int total = 0;
            int completed = 0;
            for (WorkflowPhaseState phase : phases) {
                total += phase.getAgents().size();
                for (WorkflowAgentState a : phase.getAgents()) {
                    if (isTerminalStatus(a.getStatus())) {
                        completed += 1;
                    }
                }
            }
            return new int[]{completed, total};
        }

        /**
         * True when every agent on the phase has reached a terminal status.
         */
        static boolean allAgentsTerminal(WorkflowPhaseState phase) {
            if (phase.getAgents() == null || phase.getAgents().isEmpty()) {
                return false;
            }
            for (WorkflowAgentState a : phase.getAgents()) {
                if (!isTerminalStatus(a.getStatus())) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Recompute a phase card's counters from its agent list (derived).
         *
         * <p>{@code agentCount} is the total number of agent instances on the
         * card; {@code completedAgentCount} is the number that reached a
         * terminal status. Derived, not incrementally maintained, so the
         * teardown path (which stamps terminal status without bumping a
         * counter) is reflected here automatically.
         */
        void refreshPhaseCounts(WorkflowPhaseState phase) {
            int total = phase.getAgents() != null ? phase.getAgents().size() : 0;
            int completed = 0;
            if (phase.getAgents() != null) {
                for (WorkflowAgentState a : phase.getAgents()) {
                    if (isTerminalStatus(a.getStatus())) {
                        completed += 1;
                    }
                }
            }
            phase.setAgentCount(total);
            phase.setCompletedAgentCount(completed);
        }

        /** Write de-duplicated run totals (for deltas / snapshots). */
        void refreshRunAgentCounts() {
            int[] ct = leafAgentCounts();
            this.completedAgentCount = ct[0];
            this.agentCount = ct[1];
        }

        /**
         * Recompute a parent phase's counts from its direct agents + child cards.
         *
         * <p>Direct agents (author-phase agents like the final merge agent)
         * plus every child phase's {@code agentCount} /
         * {@code completedAgentCount}. Derived, not accumulated, so
         * concurrent out-of-order agent events can't corrupt the parent's
         * totals the way scattered {@code += 1} did.
         */
        void refreshParentCounts(WorkflowPhaseState parent) {
            refreshPhaseCounts(parent);
            for (WorkflowPhaseState child : phases) {
                if ("child".equals(child.getPhaseType())
                        && parent.getName().equals(child.getParentPhase())) {
                    parent.setAgentCount(parent.getAgentCount()
                            + (child.getAgentCount() > 0 ? child.getAgentCount() : 0));
                    parent.setCompletedAgentCount(parent.getCompletedAgentCount()
                            + (child.getCompletedAgentCount() > 0
                                ? child.getCompletedAgentCount() : 0));
                }
            }
        }

        /**
         * Backfill outcome / error / counters for a late terminal event.
         *
         * @return the phase delta map, or {@code null} when no update occurred
         */
        Map<String, Object> backfillTerminal(BackfillTerminalCtx ctx) {
            WorkflowPhaseState phase = ctx.phase;
            WorkflowAgentState agent = ctx.agent;
            WorkflowProgress progress = ctx.progress;
            String status = ctx.status;
            String outcome = ctx.outcome;
            String error = ctx.error;
            if ("completed".equals(status) && "completed".equals(agent.getStatus())) {
                boolean updated = false;
                if (outcome != null && (agent.getOutcome() == null || agent.getOutcome().isEmpty())) {
                    agent.setOutcome(outcome);
                    updated = true;
                }
                if (error != null && (agent.getError() == null || agent.getError().isEmpty())) {
                    agent.setError(error);
                    updated = true;
                }
                if (updated) {
                    if (progress.getTokens() != null) {
                        agent.setTokenCount(progress.getTokens());
                    }
                    if (progress.getBudget() != null) {
                        this.budget = progress.getBudget();
                    }
                    refreshPhaseCounts(phase);
                    refreshRunAgentCounts();
                    this.tokenCount = sumAgentTokens();
                    return buildPhaseDelta(phase);
                }
                return null;
            }
            if ("failed".equals(status) && "failed".equals(agent.getStatus())) {
                if (error != null && (agent.getError() == null || agent.getError().isEmpty())) {
                    agent.setError(error);
                    refreshPhaseCounts(phase);
                    refreshRunAgentCounts();
                    return buildPhaseDelta(phase);
                }
            }
            return null;
        }

        /** Sum every agent's tokenCount across all phases (null-safe, 0 default). */
        private int sumAgentTokens() {
            int sum = 0;
            for (WorkflowPhaseState ph : phases) {
                for (WorkflowAgentState a : ph.getAgents()) {
                    if (a.getTokenCount() != null) {
                        sum += a.getTokenCount();
                    }
                }
            }
            return sum;
        }

        /**
         * Refresh phase counters, write tokens / budget, refresh run totals.
         */
        void bumpCompletion(WorkflowPhaseState phase, WorkflowProgress progress,
                            WorkflowAgentState agent) {
            if (progress.getTokens() != null) {
                agent.setTokenCount(progress.getTokens());
            }
            if (progress.getBudget() != null) {
                this.budget = progress.getBudget();
            }
            this.tokenCount = sumAgentTokens();
            if (progress.getTokens() != null && progress.getTokens() > 0) {
                LOG.fine("[WF_DBG tok] agent=" + agent.getName()
                        + " tokens=" + progress.getTokens()
                        + " run_sum=" + this.tokenCount);
            }
            refreshPhaseCounts(phase);
            if ("child".equals(phase.getPhaseType()) && phase.getParentPhase() != null) {
                WorkflowPhaseState parent = findParentAuthorPhase(phase.getParentPhase());
                if (parent != null) {
                    refreshParentCounts(parent);
                    LOG.fine("[WF_DBG parent] parent=" + parent.getName()
                            + " completed=" + parent.getCompletedAgentCount()
                            + "/" + parent.getAgentCount()
                            + " (refreshed after child=" + phase.getName() + " done)");
                }
            }
            refreshRunAgentCounts();
        }

        /**
         * Seal child phase when all its agents are done, then try sealing parent.
         */
        Map<String, Object> sealChildAndPropagate(WorkflowPhaseState phase) {
            if ("child".equals(phase.getPhaseType()) && allAgentsTerminal(phase)) {
                phase.setStatus("completed");
                LOG.info("[WF_DBG child] sealed child phase=" + phase.getName()
                        + " (all agents done)");
                WorkflowPhaseState parent = propagateChildCompletionToParent(phase);
                if (parent != null) {
                    // Parent just sealed — push parent + child together.
                    return buildPhasesDelta(java.util.Arrays.asList(parent, phase));
                }
            }
            if ("child".equals(phase.getPhaseType()) && phase.getParentPhase() != null) {
                WorkflowPhaseState parent = findParentAuthorPhase(phase.getParentPhase());
                if (parent != null) {
                    return buildPhasesDelta(java.util.Arrays.asList(parent, phase));
                }
            }
            return buildPhaseDelta(phase);
        }

        /**
         * If all child phases under the same parent are done, seal the parent.
         *
         * @return the sealed parent phase, or {@code null}
         */
        WorkflowPhaseState propagateChildCompletionToParent(WorkflowPhaseState childPhase) {
            String parentName = childPhase.getParentPhase();
            List<WorkflowPhaseState> siblings = new ArrayList<>();
            for (WorkflowPhaseState ph : phases) {
                if ("child".equals(ph.getPhaseType())
                        && java.util.Objects.equals(ph.getParentPhase(), parentName)) {
                    siblings.add(ph);
                }
            }
            if (siblings.isEmpty()) {
                return null;
            }
            boolean allTerminal = true;
            for (WorkflowPhaseState ph : siblings) {
                if (!allAgentsTerminal(ph)) {
                    allTerminal = false;
                    break;
                }
            }
            if (allTerminal) {
                WorkflowPhaseState parent = parentName != null
                        ? findParentAuthorPhase(parentName)
                        : findParentAuthorPhase(null);
                if (parent != null && "running".equals(parent.getStatus())) {
                    parent.setStatus("completed");
                    finalizeRunningAgents(parent, "completed");
                    // Parent totals are a derived sum over its child cards — refresh
                    // after sealing so its completedAgentCount reflects the just-sealed
                    // children, not only its own (possibly empty) direct-agent list.
                    refreshParentCounts(parent);
                    LOG.info("[WF_DBG child] sealed parent phase=" + parent.getName()
                            + " (all sibling child phases done)");
                    return parent;
                }
            }
            return null;
        }

        // -----------------------------------------------------------------
        // nested_phase override (shared)
        // -----------------------------------------------------------------

        /**
         * If {@code progress.nestedPhase} is set, replace {@code progress.phase}.
         */
        static void applyNestedPhase(WorkflowProgress progress, String caller) {
            if (progress.getNestedPhase() != null) {
                LOG.fine("[WF_DBG nested] " + caller + " phase replaced: "
                        + progress.getPhase() + " -> " + progress.getNestedPhase());
                progress.setPhase(progress.getNestedPhase());
            }
        }

        // -----------------------------------------------------------------
        // Kind handlers
        // -----------------------------------------------------------------

        /**
         * Create new WorkflowRunState on workflow_started.
         *
         * <p>When {@code progress.phases} is present (from script META, already
         * normalized to {@link PhasePlan} by the engine), pre-create every step
         * as {@code planned} so the first delta shows the full phase list on
         * the frontend.
         */
        Map<String, Object> onWorkflowStarted(WorkflowProgress progress) {
            this.id = progress.getRunId();
            this.name = progress.getWorkflowName() != null ? progress.getWorkflowName() : "workflow";
            this.summary = progress.getDescription() != null ? progress.getDescription() : "";
            this.status = "running";
            this.startedAt = nowIso();

            List<PhasePlan> plans = progress.getPhases();
            if (plans != null) {
                for (PhasePlan phasePlan : plans) {
                    String phaseId = generatePhaseId(phasePlan.getTitle());
                    WorkflowPhaseState ps = new WorkflowPhaseState();
                    ps.setId(phaseId);
                    ps.setName(phasePlan.getTitle());
                    ps.setDescription(phasePlan.getDescription());
                    ps.setStatus("planned");
                    this.phases.add(ps);
                }
            }

            return buildTopLevelDelta();
        }

        /**
         * Handle a child-phase declaration: register a new child card under a parent.
         */
        Map<String, Object> onChildPhaseDeclared(WorkflowProgress progress) {
            String parentName = progress.getParentPhase();
            WorkflowPhaseState parent = parentName != null
                    ? findParentAuthorPhase(parentName)
                    : findParentAuthorPhase(null);
            if (parent == null && parentName != null) {
                List<String> names = new ArrayList<>();
                for (WorkflowPhaseState p : phases) {
                    names.add(p.getName());
                }
                LOG.warning("[WF_DBG child] parent_phase=" + parentName
                        + " NOT FOUND in phases=" + names);
            }
            if (parent != null && "planned".equals(parent.getStatus())) {
                parent.setStatus("running");
            }
            WorkflowPhaseState phase = new WorkflowPhaseState();
            phase.setId(generatePhaseId(progress.getPhase()));
            phase.setName(progress.getPhase());
            phase.setPhaseType("child");
            phase.setParentPhase(parentName);
            phase.setStatus("running");
            phases.add(phase);
            String parentStatus = parent != null ? parent.getStatus() : null;
            LOG.info("[WF_DBG child] run=" + this.id + " card=" + phase.getName()
                    + " parent=" + parentName + " parent_status=" + parentStatus);
            if (parent != null) {
                return buildPhasesDelta(java.util.Arrays.asList(parent, phase));
            }
            return buildPhaseDelta(phase);
        }

        /**
         * Handle phase event: fork to child card builder when phaseType="child".
         */
        Map<String, Object> onPhase(WorkflowProgress progress) {
            applyNestedPhase(progress, "on_phase");
            if ("child".equals(progress.getPhaseType())) {
                return onChildPhaseDeclared(progress);
            }
            LOG.info("[WF_DBG WorkflowRunState] id=" + this.id
                    + " name=" + this.name + " phase event: "
                    + (progress.getPhase() != null ? progress.getPhase() : UNNAMED_PHASE)
                    + " (ignored, state unchanged)");
            return null;
        }

        /**
         * Add a new agent, entering its phase and sealing the previous one.
         */
        Map<String, Object> onAgentStarted(WorkflowProgress progress) {
            applyNestedPhase(progress, "agent_started");

            // Resolve label
            String label;
            if (progress.getLabel() != null && !progress.getLabel().isEmpty()) {
                label = progress.getLabel();
            } else if ("human".equals(progress.getNodeType())
                    || "human_session".equals(progress.getNodeType())) {
                label = UNNAMED_HUMAN;
            } else {
                label = UNNAMED_AGENT;
            }

            // Resolve agent id
            String aid;
            if (progress.getAgentId() == null || progress.getAgentId().isEmpty()) {
                LOG.warning("[WF_DBG WorkflowRunState] agent_started missing agent_id for "
                        + label + "; generated slug may not match later agent_completed");
                aid = generateAgentId(label);
            } else {
                aid = progress.getAgentId();
            }

            // Build agent state
            WorkflowAgentState agentState = new WorkflowAgentState();
            agentState.setId(aid);
            agentState.setName(label);
            agentState.setStatus("running");
            agentState.setPrompt(progress.getPrompt());
            agentState.setModel(progress.getModel());
            agentState.setStartedAt(nowIso());
            boolean isHuman = "human".equals(progress.getNodeType())
                    || "human_session".equals(progress.getNodeType());
            agentState.setKind(isHuman ? "human" : "agent");
            agentState.setNodeType(progress.getNodeType());
            agentState.setCorrelationId(progress.getCorrelationId());

            WorkflowPhaseState childPhase = findChildPhaseByName(
                    progress.getPhase() != null ? progress.getPhase() : UNNAMED_PHASE);
            if (childPhase != null) {
                return attachChild(childPhase, agentState, label);
            }

            SwitchResult sw = switchToPhase(
                    progress.getPhase() != null ? progress.getPhase() : UNNAMED_PHASE);
            WorkflowPhaseState targetPhase = sw.target;
            WorkflowPhaseState sealedPhase = sw.sealed;
            targetPhase.getAgents().add(agentState);
            refreshPhaseCounts(targetPhase);
            if (sealedPhase != null) {
                refreshPhaseCounts(sealedPhase);
            }
            refreshRunAgentCounts();
            LOG.info("[WF_DBG WorkflowRunState] agent " + label
                    + " -> running, phase=" + targetPhase.getName());
            if (sealedPhase != null) {
                return buildPhasesDelta(java.util.Arrays.asList(sealedPhase, targetPhase));
            }
            return buildPhaseDelta(targetPhase);
        }

        /** Attach a new agent to an existing child phase, reactivating as needed. */
        private Map<String, Object> attachChild(WorkflowPhaseState childPhase,
                                                WorkflowAgentState agentState, String label) {
            childPhase.getAgents().add(agentState);
            if (isTerminalStatus(childPhase.getStatus())) {
                childPhase.setStatus("running");
                LOG.info("[WF_DBG child] reactivated child phase=" + childPhase.getName()
                        + " (new agent arrived)");
            }
            refreshPhaseCounts(childPhase);
            WorkflowPhaseState parent = null;
            if (childPhase.getParentPhase() != null) {
                parent = findParentAuthorPhase(childPhase.getParentPhase());
                if (parent != null) {
                    if (isTerminalStatus(parent.getStatus())) {
                        parent.setStatus("running");
                        LOG.info("[WF_DBG parent] reactivated parent=" + parent.getName()
                                + " (new agent on child=" + childPhase.getName() + ")");
                    }
                    refreshParentCounts(parent);
                    LOG.fine("[WF_DBG parent] parent=" + parent.getName()
                            + " agent_count=" + parent.getAgentCount()
                            + " (refreshed after child=" + childPhase.getName() + " start)");
                }
            }
            refreshRunAgentCounts();
            LOG.fine("[WF_DBG WorkflowRunState] agent " + label
                    + " -> running, child_phase=" + childPhase.getName());
            if (parent != null) {
                return buildPhasesDelta(java.util.Arrays.asList(parent, childPhase));
            }
            return buildPhaseDelta(childPhase);
        }

        /** Mark an agent as completed with outcome. */
        Map<String, Object> onAgentCompleted(WorkflowProgress progress) {
            return finalizeAgent(progress, "completed", progress.getOutcome(), null);
        }

        /** Mark an agent as failed with error. */
        Map<String, Object> onAgentFailed(WorkflowProgress progress) {
            String error = progress.getText() != null ? progress.getText()
                    : (progress.getOutcome() != null ? progress.getOutcome() : "agent failed");
            return finalizeAgent(progress, "failed", null, error);
        }

        /**
         * A human turn is now waiting for the person's reply.
         *
         * <p>Resolve the node by {@code correlationId} (HUMAN_PROMPT carries
         * no phase), stamp it {@code waiting_for_human} and store the question.
         * No activity is appended — the question/answer live on the node itself.
         */
        Map<String, Object> onHumanPrompt(WorkflowProgress progress) {
            AgentResult res = resolveAgent(
                    progress.getPhase() != null ? progress.getPhase() : UNNAMED_PHASE,
                    progress.getLabel() != null ? progress.getLabel() : "",
                    null, progress.getCorrelationId());
            if (res.phase == null || res.agent == null) {
                return null;
            }
            res.agent.setStatus("waiting_for_human");
            res.agent.setCorrelationId(progress.getCorrelationId());
            res.agent.setHumanPrompt(progress.getPrompt());
            LOG.info("[WF_DBG WorkflowRunState] agent " + res.agent.getName()
                    + " -> waiting_for_human, phase=" + res.phase.getName());
            return buildPhaseDelta(res.phase);
        }

        /**
         * The person replied to a pending human turn — clear waiting, store answer.
         */
        Map<String, Object> onHumanReplied(WorkflowProgress progress) {
            AgentResult res = resolveAgent(
                    progress.getPhase() != null ? progress.getPhase() : UNNAMED_PHASE,
                    progress.getLabel() != null ? progress.getLabel() : "",
                    null, progress.getCorrelationId());
            if (res.phase == null || res.agent == null) {
                return null;
            }
            res.agent.setStatus("running");
            res.agent.setHumanReply(progress.getAnswer());
            LOG.info("[WF_DBG WorkflowRunState] agent " + res.agent.getName()
                    + " -> replied, phase=" + res.phase.getName());
            return buildPhaseDelta(res.phase);
        }

        /**
         * Mark workflow as completed (terminal state) and finalize all running phases/agents.
         */
        Map<String, Object> onWorkflowCompleted(WorkflowProgress progress) {
            return finalizeWorkflow("completed",
                    progress.getText() != null ? progress.getText() : "", null);
        }

        /**
         * Mark workflow as failed (terminal state) and finalize all running phases/agents.
         */
        Map<String, Object> onWorkflowFailed(WorkflowProgress progress) {
            if (progress.getBudget() != null) {
                this.budget = progress.getBudget();
                Object exhausted = this.budget != null ? this.budget.get("exhausted") : null;
                Object spent = this.budget != null ? this.budget.get("spent") : null;
                Object total = this.budget != null ? this.budget.get("total") : null;
                LOG.warning("[WF_DBG budget] run=" + this.id + " exhausted=" + exhausted
                        + " spent=" + spent + "/" + total);
            }
            String error = progress.getText() != null ? progress.getText()
                    : (progress.getOutcome() != null ? progress.getOutcome() : "workflow failed");
            return finalizeWorkflow("failed", null, error);
        }

        /**
         * Append log text to top-level {@code logs} and emit delta with logs.
         *
         * <p>Log text is stored at the workflow level only — not routed to any
         * agent or phase activity. The returned delta includes {@code logs}
         * at the same level as {@code phases} so the frontend receives log
         * updates via the {@code workflow.updated} event.
         */
        Map<String, Object> onLog(WorkflowProgress progress) {
            String logText = progress.getText() != null ? progress.getText() : "";
            this.logs.add(logText);
            return buildLogDelta(logText);
        }

        // -----------------------------------------------------------------
        // Delta builders
        // -----------------------------------------------------------------

        /**
         * Build delta with incremental log entry — mirrors {@link #buildPhasesDelta}.
         *
         * <p>Only the newly appended log text is included in {@code logs},
         * not the full history.
         */
        Map<String, Object> buildLogDelta(String logText) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", this.id);
            m.put("name", this.name);
            m.put("status", this.status);
            m.put("agent_count", this.agentCount);
            m.put("completed_agent_count", this.completedAgentCount);
            m.put("started_at", this.startedAt);
            m.put("token_count", this.tokenCount);
            m.put("budget", this.budget);
            m.put("logs", Collections.singletonList(logText));
            return m;
        }

        /**
         * Build delta with workflow top-level fields and pre-populated phases.
         */
        Map<String, Object> buildTopLevelDelta() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", this.id);
            m.put("name", this.name);
            m.put("summary", this.summary);
            m.put("status", this.status);
            m.put("agent_count", this.agentCount);
            m.put("completed_agent_count", this.completedAgentCount);
            m.put("started_at", this.startedAt);
            m.put("token_count", this.tokenCount);
            m.put("budget", this.budget);
            m.put("phases", phaseDicts(this.phases));
            m.put("logs", new ArrayList<>(this.logs));
            return m;
        }

        /**
         * Build delta containing only one changed phase (with all its agents).
         */
        Map<String, Object> buildPhaseDelta(WorkflowPhaseState phase) {
            return buildPhasesDelta(java.util.Collections.singletonList(phase));
        }

        /**
         * Build delta containing multiple changed phases (each with all its agents).
         */
        Map<String, Object> buildPhasesDelta(List<WorkflowPhaseState> phases) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", this.id);
            m.put("name", this.name);
            m.put("status", this.status);
            m.put("agent_count", this.agentCount);
            m.put("completed_agent_count", this.completedAgentCount);
            m.put("started_at", this.startedAt);
            m.put("token_count", this.tokenCount);
            m.put("budget", this.budget);
            m.put("phases", phaseDicts(phases));
            return m;
        }

        /**
         * Build terminal delta (status=completed/failed) with all phases.
         */
        Map<String, Object> buildTerminalDelta() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", this.id);
            result.put("name", this.name);
            result.put("summary", this.summary);
            result.put("status", this.status);
            result.put("agent_count", this.agentCount);
            result.put("completed_agent_count", this.completedAgentCount);
            result.put("started_at", this.startedAt);
            result.put("completed_at", this.completedAt);
            result.put("duration_ms", this.durationMs);
            result.put("token_count", this.tokenCount);
            result.put("budget", this.budget);
            if (this.error != null && !this.error.isEmpty()) {
                result.put("error", this.error);
            }
            if (this.result != null && !this.result.isEmpty()) {
                result.put("result", this.result);
            }
            // Terminal delta includes all phases for completeness
            result.put("phases", phaseDicts(this.phases));
            result.put("logs", new ArrayList<>(this.logs));
            return result;
        }

        /**
         * Return complete WorkflowRun dict for command.workflows snapshot.
         *
         * <p>Structure matches the workflow.updated event's workflow field
         * but includes ALL phases and ALL agents (not just deltas).
         */
        public Map<String, Object> toWorkflowRunDict() {
            refreshRunAgentCounts();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", this.id);
            result.put("name", this.name);
            result.put("summary", this.summary);
            result.put("status", this.status);
            result.put("agent_count", this.agentCount);
            result.put("completed_agent_count", this.completedAgentCount);
            result.put("started_at", this.startedAt);
            result.put("phases", phaseDicts(this.phases));
            result.put("logs", new ArrayList<>(this.logs));
            if (this.completedAt != null && !this.completedAt.isEmpty()) {
                result.put("completed_at", this.completedAt);
            }
            if (this.durationMs != null) {
                result.put("duration_ms", this.durationMs);
            }
            if (this.error != null && !this.error.isEmpty()) {
                result.put("error", this.error);
            }
            if (this.result != null && !this.result.isEmpty()) {
                result.put("result", this.result);
            }
            // reserved fields — pending upstream token accounting
            result.put("token_count", this.tokenCount);
            result.put("estimated_token_count", this.estimatedTokenCount);
            result.put("budget", this.budget);
            return result;
        }

        // -----------------------------------------------------------------
        // Private serialization helpers
        // -----------------------------------------------------------------

        private static List<Map<String, Object>> phaseDicts(List<WorkflowPhaseState> phases) {
            List<Map<String, Object>> out = new ArrayList<>(phases.size());
            for (WorkflowPhaseState p : phases) {
                out.add(p.toDict());
            }
            return out;
        }
    }

    // -------------------------------------------------------------------------
    // Shared serialization helper for the inner POJOs
    // -------------------------------------------------------------------------

    private static void putIfNotNull(Map<String, Object> m, String key, Object value) {
        if (value != null) {
            m.put(key, value);
        }
    }
}
