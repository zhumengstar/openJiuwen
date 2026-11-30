package com.openjiuwen.swarm.common;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Shared cron team round completion signals for gateway and agent server.
 *
 * <p>Mirrors {@code jiuwenswarm/common/cron_team_completion.py}.
 *
 * <p>In Python, the round state is a plain dict; in Java we use a mutable class
 * {@link CronTeamRoundState} with the same fields and semantics.
 */
public final class CronTeamCompletion {

    public static final List<String> CRON_LEADER_PLACEHOLDER_MARKERS = List.of(
            "最终报告即将生成",
            "Integration 阶段进行中",
            "整合阶段进行中"
    );

    private static final Set<String> ACTIVE_MEMBER_STATUSES = Set.of("busy", "working", "starting");
    private static final Set<String> INACTIVE_MEMBER_STATUSES = Set.of("ready", "idle", "stopped");

    private CronTeamCompletion() {
    }

    // ────────────────────────── Round state ──────────────────────────

    /**
     * Mutable round-state tracking object.
     *
     * <p>Equivalent to the dict returned by {@code new_cron_team_round_state()} in Python.
     */
    public static final class CronTeamRoundState {
        public boolean workflowStarted;
        public boolean workflowCompleted;
        public boolean leaderFinalAfterWorkflow;
        public boolean leaderFinalSeen;
        public boolean teamRoundCompleted;
        public boolean tasksEverCreated;
        public Map<String, Boolean> openTeamTasks = new LinkedHashMap<>();
        public Map<String, Boolean> activeTeamMembers = new LinkedHashMap<>();
        public String leaderText = "";
        public String workflowText = "";

        /**
         * Create a fresh round state.
         */
        public static CronTeamRoundState create() {
            return new CronTeamRoundState();
        }
    }

    // ────────────────────────── Predicates ──────────────────────────

    /**
     * Return {@code true} when the text is empty or contains a leader placeholder marker.
     */
    public static boolean isCronLeaderPlaceholderText(String text) {
        String normalized = text == null ? "" : text.strip();
        if (normalized.isEmpty()) {
            return true;
        }
        return CRON_LEADER_PLACEHOLDER_MARKERS.stream().anyMatch(normalized::contains);
    }

    /**
     * Return {@code true} when there are open team tasks.
     */
    public static boolean cronTeamRoundHasOpenTasks(CronTeamRoundState state) {
        return !state.openTeamTasks.isEmpty();
    }

    /**
     * Return {@code true} when there are active team members.
     */
    public static boolean cronTeamRoundHasActiveMembers(CronTeamRoundState state) {
        return !state.activeTeamMembers.isEmpty();
    }

    /**
     * Return {@code true} when there is leader or workflow result text.
     */
    public static boolean cronTeamRoundHasResultText(CronTeamRoundState state) {
        String leader = state.leaderText.strip();
        String workflow = state.workflowText.strip();
        return !leader.isEmpty() || !workflow.isEmpty();
    }

    /**
     * Determine whether the cron team round should end.
     *
     * @param state         the round state
     * @param chunkComplete whether a complete event chunk was received
     * @return {@code true} when the round should end
     */
    public static boolean cronTeamRoundShouldEnd(CronTeamRoundState state, boolean chunkComplete) {
        if (chunkComplete) {
            if (state.workflowCompleted && state.leaderFinalAfterWorkflow) {
                return true;
            }
            if (state.teamRoundCompleted && cronTeamRoundHasResultText(state)) {
                String leader = state.leaderText.strip();
                if (!leader.isEmpty() && isCronLeaderPlaceholderText(leader)) {
                    return false;
                }
                return true;
            }
            return harnessRoundCanEnd(state);
        }
        if (state.workflowCompleted && state.leaderFinalAfterWorkflow) {
            return true;
        }
        if (state.teamRoundCompleted && cronTeamRoundHasResultText(state)) {
            String leader = state.leaderText.strip();
            if (!leader.isEmpty() && isCronLeaderPlaceholderText(leader)) {
                return false;
            }
            return true;
        }
        return harnessRoundCanEnd(state);
    }

    /**
     * Overload with {@code chunkComplete = false}.
     */
    public static boolean cronTeamRoundShouldEnd(CronTeamRoundState state) {
        return cronTeamRoundShouldEnd(state, false);
    }

    private static boolean harnessRoundCanEnd(CronTeamRoundState state) {
        String leader = state.leaderText.strip();
        return !state.workflowStarted
                && !state.workflowCompleted
                && !cronTeamRoundHasOpenTasks(state)
                && !cronTeamRoundHasActiveMembers(state)
                && state.leaderFinalSeen
                && !leader.isEmpty()
                && !isCronLeaderPlaceholderText(leader);
    }

    /**
     * True when harness-style completion is imminent but tasks may still be delegated.
     */
    public static boolean cronSoloHarnessEndPending(CronTeamRoundState state) {
        if (state.workflowStarted || state.workflowCompleted) {
            return false;
        }
        if (state.tasksEverCreated) {
            return false;
        }
        if (cronTeamRoundHasOpenTasks(state) || cronTeamRoundHasActiveMembers(state)) {
            return false;
        }
        String leader = state.leaderText.strip();
        return state.leaderFinalSeen
                && !leader.isEmpty()
                && !isCronLeaderPlaceholderText(leader);
    }

    // ────────────────────────── Event application ──────────────────────────

    /**
     * Update round completion state from a team stream event.
     *
     * @param state the round state
     * @param event the event map
     */
    @SuppressWarnings("unchecked")
    public static void applyCronTeamRoundEvent(CronTeamRoundState state, Map<String, ?> event) {
        String eventType = strOrEmpty(event.get("event_type")).strip();
        switch (eventType) {
            case "workflow.updated" -> {
                Object workflow = event.get("workflow");
                if (workflow instanceof Map<?, ?> wf) {
                    state.workflowStarted = true;
                    String status = strOrEmpty(wf.get("status")).strip().toLowerCase();
                    if ("completed".equals(status)) {
                        state.workflowCompleted = true;
                    }
                    String wfText = extractWorkflowSummary(event);
                    if (!wfText.isEmpty()) {
                        state.workflowText = wfText;
                    }
                }
            }
            case "chat.final" -> {
                if (!isCronLeaderFinalEvent(event)) {
                    return;
                }
                Object content = event.get("content");
                if (content instanceof String s && !s.strip().isEmpty() && !isCronLeaderPlaceholderText(s)) {
                    state.leaderText = s.strip();
                    if (state.workflowCompleted) {
                        state.leaderFinalAfterWorkflow = true;
                    } else if (!cronTeamRoundHasOpenTasks(state) && !cronTeamRoundHasActiveMembers(state)) {
                        state.leaderFinalSeen = true;
                    }
                }
            }
            case "team.task" -> {
                Object nested = event.get("event");
                if (nested instanceof Map<?, ?> n) {
                    applyTeamTaskEvent(state, (Map<String, ?>) n);
                }
            }
            case "team.member" -> {
                Object nested = event.get("event");
                if (nested instanceof Map<?, ?> n) {
                    applyTeamMemberEvent(state, (Map<String, ?>) n);
                }
            }
            case "team.completed" -> state.teamRoundCompleted = true;
            case "chat.error" -> {
                Object error = event.get("error");
                if (error instanceof String s && !s.strip().isEmpty()) {
                    state.leaderText = s.strip();
                }
                state.leaderFinalSeen = true;
                state.openTeamTasks.clear();
                state.activeTeamMembers.clear();
            }
            default -> { }
        }
    }

    /**
     * Only the team leader's chat.final counts toward cron completion.
     */
    private static boolean isCronLeaderFinalEvent(Map<String, ?> event) {
        String eventType = strOrEmpty(event.get("event_type")).strip();
        if (!"chat.final".equals(eventType)) {
            return false;
        }
        String role = strOrEmpty(event.get("role")).strip().toLowerCase();
        if ("teammate".equals(role)) {
            return false;
        }
        String memberName = strOrEmpty(event.get("member_name")).strip();
        return memberName.isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static void applyTeamTaskEvent(CronTeamRoundState state, Map<String, ?> nested) {
        String taskType = strOrEmpty(nested.get("type")).strip();
        String taskId = strOrEmpty(nested.get("task_id")).strip();
        if (taskId.isEmpty()) {
            return;
        }
        if (taskType.endsWith(".created")) {
            state.tasksEverCreated = true;
            state.openTeamTasks.put(taskId, true);
            // Leader may emit an interim chat.final before task.created events land.
            // Clear the harness completion latch so cron waits for the post-delegation final.
            state.leaderFinalSeen = false;
        } else if (taskType.endsWith(".completed")) {
            state.openTeamTasks.remove(taskId);
        }
    }

    @SuppressWarnings("unchecked")
    private static void applyTeamMemberEvent(CronTeamRoundState state, Map<String, ?> nested) {
        String memberType = strOrEmpty(nested.get("type")).strip();
        if (!"team.member.status_changed".equals(memberType)) {
            return;
        }
        String memberId = strOrEmpty(nested.get("member_id")).strip();
        if (memberId.isEmpty()) {
            return;
        }
        String newStatus = strOrEmpty(nested.get("new_status")).strip().toLowerCase();
        if (ACTIVE_MEMBER_STATUSES.contains(newStatus)) {
            state.activeTeamMembers.put(memberId, true);
        } else if (INACTIVE_MEMBER_STATUSES.contains(newStatus)) {
            state.activeTeamMembers.remove(memberId);
        }
    }

    private static String extractWorkflowSummary(Map<String, ?> event) {
        Object workflow = event.get("workflow");
        if (!(workflow instanceof Map<?, ?> wf)) {
            return "";
        }
        Object summary = wf.get("summary");
        if (summary instanceof String s && !s.strip().isEmpty()) {
            return s.strip();
        }
        Object result = wf.get("result");
        if (result instanceof String s && !s.strip().isEmpty()) {
            return s.strip();
        }
        return "";
    }

    private static String strOrEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
