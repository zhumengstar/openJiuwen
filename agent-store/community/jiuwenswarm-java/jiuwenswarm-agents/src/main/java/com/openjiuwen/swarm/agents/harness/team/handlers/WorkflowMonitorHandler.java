/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team.handlers;

import com.openjiuwen.swarm.agents.harness.team.handlers.WorkflowState.PhasePlan;
import com.openjiuwen.swarm.agents.harness.team.handlers.WorkflowState.WorkflowProgress;
import com.openjiuwen.swarm.agents.harness.team.handlers.WorkflowState.WorkflowRunState;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Handler that bridges workflow progress events to the TUI frontend.
 *
 * <p>Wraps a TeamMonitor and consumes from monitor.workflow_events(). For each
 * raw EventMessage, extracts a WorkflowProgress payload, updates WorkflowRunState
 * instances, and emits incremental {@code workflow.updated} event dicts onto an
 * internal queue.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/team/handlers/workflow_monitor_handler.py}.
 *
 * <p>Agent Core Java does not expose Python's private workflow queue, so this
 * adaptation consumes a typed {@link WorkflowEventSource}. Producers include
 * the Team coordinator and workflow engine adapters; no polling or sleep loop
 * is used.
 */
public class WorkflowMonitorHandler extends BaseMonitorHandler {

    private static final Logger LOGGER = Logger.getLogger(WorkflowMonitorHandler.class.getName());

    private final String channelId;
    private final Map<String, WorkflowRunState> runs;
    private final WorkflowCheckpointStore checkpoints;

    /**
     * Create a workflow monitor handler.
     *
     * @param monitor     typed workflow event source
     * @param sessionId   session identifier
     * @param channelId   optional channel id
     * @param initialRuns optional initial run states (run_id → run state)
     */
    public WorkflowMonitorHandler(Object monitor, String sessionId, String channelId,
            Map<String, Object> initialRuns) {
        this(requireSource(monitor), sessionId, channelId, typedRuns(initialRuns), WorkflowCheckpointStore.none());
    }

    /** Construct a fully typed workflow monitor with an explicit checkpoint owner. */
    public WorkflowMonitorHandler(WorkflowEventSource monitor, String sessionId, String channelId,
            Map<String, WorkflowRunState> initialRuns, WorkflowCheckpointStore checkpoints) {
        super(monitor, sessionId);
        this.channelId = channelId;
        this.runs = initialRuns != null ? new LinkedHashMap<>(initialRuns) : new LinkedHashMap<>();
        this.checkpoints = checkpoints == null ? WorkflowCheckpointStore.none() : checkpoints;
    }

    /**
     * Return the channel id.
     */
    public String getChannelId() {
        return channelId;
    }

    /**
     * Drain monitor.workflow_events() and process each raw EventMessage.
     *
     * <p>Each event is processed under its own try/except so a single malformed
     * event cannot terminate the whole collection loop.
     */
    @Override
    protected void collectEvents() {
        WorkflowEventSource source = (WorkflowEventSource) monitor;
        for (WorkflowProgress event : source.events()) {
            if (!isRunning()) {
                break;
            }
            try {
                processProgress(event);
            } catch (RuntimeException error) {
                LOGGER.warning("[WorkflowMonitorHandler] workflow event failed: session_id="
                        + sessionId + " error=" + error.getMessage());
            }
        }
    }

    /**
     * Process one raw EventMessage: extract progress, update state, push delta.
     *
     * @param event raw event message
     */
    public void processEvent(Object event) {
        WorkflowProgress progress = extractProgress(event);
        if (progress == null) {
            return;
        }
        processProgress(progress);
    }

    private void processProgress(WorkflowProgress progress) {
        String runId = progress.getRunId();
        if (runId == null || runId.isEmpty()) {
            LOGGER.warning("[WorkflowMonitorHandler] progress event missing run_id, "
                    + "session_id=" + sessionId + " kind=" + progress.getKind() + " — ignored");
            return;
        }

        WorkflowRunState runState = runs.computeIfAbsent(runId, ignored -> {
            WorkflowRunState created = new WorkflowRunState();
            created.setId(runId);
            return created;
        });
        Map<String, Object> delta = runState.apply(progress);
        if (delta == null) {
            return;
        }

        Map<String, Object> updatedEvent = buildUpdatedEvent(delta);
        eventQueue.putNowait(updatedEvent);
        persist();
    }

    /**
     * Persist the workflow run states.
     */
    private void persist() {
        checkpoints.save(sessionId, Map.copyOf(runs));
    }

    /**
     * Return a list of all workflow run dicts for {@code command.workflows}.
     */
    public java.util.List<Map<String, Object>> getWorkflowSnapshot() {
        java.util.List<Map<String, Object>> snapshot = new java.util.ArrayList<>();
        runs.values().forEach(run -> snapshot.add(run.toWorkflowRunDict()));
        return snapshot;
    }

    /**
     * Mark every non-terminal run as terminal and persist the result.
     *
     * @param terminalStatus the terminal status to set (e.g. "stopped")
     */
    public void finalizePendingRuns(String terminalStatus) {
        boolean changed = false;
        for (WorkflowRunState run : runs.values()) {
            changed |= run.finalizeIfRunning(terminalStatus != null ? terminalStatus : "stopped");
        }
        if (changed) {
            persist();
        }
    }

    /**
     * Return a shallow copy of in-memory workflow run states.
     */
    public Map<String, WorkflowRunState> getRunStates() {
        return new LinkedHashMap<>(runs);
    }

    /**
     * Extract a WorkflowProgress payload from a raw EventMessage.
     */
    @SuppressWarnings("unchecked")
    private WorkflowProgress extractProgress(Object event) {
        if (event == null) {
            return null;
        }
        if (event instanceof WorkflowProgress progress) {
            return progress;
        }
        // Try get_payload() / payload field
        Object payload = null;
        try {
            java.lang.reflect.Method getPayload = event.getClass().getMethod("getPayload");
            payload = getPayload.invoke(event);
        } catch (Exception ignored) {
            // Try field access
            try {
                java.lang.reflect.Field field = event.getClass().getDeclaredField("payload");
                field.setAccessible(true);
                payload = field.get(event);
            } catch (Exception ignored2) {
                // fall through
            }
        }
        if (payload == null) {
            return null;
        }
        if (payload instanceof Map<?, ?> map) {
            return fromMap((Map<String, Object>) map);
        }
        return fromBean(payload);
    }

    /**
     * Build the {@code workflow.updated} event dict.
     */
    private Map<String, Object> buildUpdatedEvent(Map<String, Object> delta) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", "workflow.updated");
        event.put("session_id", sessionId);
        event.put("workflow", delta);
        return event;
    }

    private static WorkflowEventSource requireSource(Object source) {
        if (source instanceof WorkflowEventSource typed) {
            return typed;
        }
        throw new IllegalArgumentException("monitor must implement WorkflowEventSource");
    }

    private static Map<String, WorkflowRunState> typedRuns(Map<String, Object> values) {
        Map<String, WorkflowRunState> result = new LinkedHashMap<>();
        if (values != null) {
            values.forEach((key, value) -> {
                if (value instanceof WorkflowRunState state) {
                    result.put(key, state);
                }
            });
        }
        return result;
    }

    private static WorkflowProgress fromMap(Map<String, Object> value) {
        WorkflowProgress progress = new WorkflowProgress();
        progress.setKind(text(value, "kind"));
        progress.setRunId(text(value, "run_id", "runId"));
        progress.setWorkflowName(text(value, "workflow_name", "workflowName"));
        progress.setDescription(text(value, "description"));
        progress.setPhase(text(value, "phase"));
        progress.setLabel(text(value, "label"));
        progress.setPrompt(text(value, "prompt"));
        progress.setModel(text(value, "model"));
        progress.setOutcome(text(value, "outcome"));
        progress.setText(text(value, "text"));
        progress.setCorrelationId(text(value, "correlation_id", "correlationId"));
        progress.setNodeType(text(value, "node_type", "nodeType"));
        progress.setAgentId(text(value, "agent_id", "agentId"));
        progress.setAnswer(text(value, "answer"));
        progress.setPhaseType(text(value, "phase_type", "phaseType"));
        progress.setNestedPhase(text(value, "nested_phase", "nestedPhase"));
        progress.setParentPhase(text(value, "parent_phase", "parentPhase"));
        if (value.get("tokens") instanceof Number number) {
            progress.setTokens(number.intValue());
        }
        if (value.get("budget") instanceof Map<?, ?> budget) {
            Map<String, Object> copy = new LinkedHashMap<>();
            budget.forEach((key, item) -> copy.put(String.valueOf(key), item));
            progress.setBudget(copy);
        }
        progress.setPhases(phasePlans(value.get("phases")));
        return progress;
    }

    private static WorkflowProgress fromBean(Object value) {
        Map<String, Object> fields = new LinkedHashMap<>();
        for (String name : List.of("kind", "runId", "workflowName", "description", "phase", "label", "prompt",
                "model", "outcome", "text", "phases", "correlationId", "nodeType", "agentId", "answer",
                "tokens", "budget", "phaseType", "nestedPhase", "parentPhase")) {
            try {
                java.lang.reflect.Method getter = value.getClass().getMethod("get"
                        + Character.toUpperCase(name.charAt(0)) + name.substring(1));
                fields.put(name, getter.invoke(value));
            } catch (ReflectiveOperationException ignored) {
                // Optional workflow payload fields are decoded independently.
            }
        }
        return fields.isEmpty() ? null : fromMap(fields);
    }

    private static List<PhasePlan> phasePlans(Object value) {
        if (!(value instanceof Iterable<?> values)) {
            return null;
        }
        List<PhasePlan> result = new ArrayList<>();
        for (Object item : values) {
            if (item instanceof PhasePlan plan) {
                result.add(plan);
            } else if (item instanceof Map<?, ?> map) {
                PhasePlan plan = new PhasePlan();
                Map<String, Object> copy = new LinkedHashMap<>();
                map.forEach((key, nested) -> copy.put(String.valueOf(key), nested));
                plan.setTitle(text(copy, "title", "name"));
                plan.setDescription(text(copy, "description", "desc"));
                result.add(plan);
            }
        }
        return result;
    }

    private static String text(Map<String, Object> values, String... keys) {
        for (String key : keys) {
            Object value = values.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value).strip();
            }
        }
        return null;
    }
}
