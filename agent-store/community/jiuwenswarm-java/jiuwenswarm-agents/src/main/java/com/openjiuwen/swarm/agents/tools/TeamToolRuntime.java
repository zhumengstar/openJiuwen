/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import java.util.List;
import java.util.Map;

/**
 * Session-scoped Team operations exposed to model tools.
 *
 * <p>The execution session is supplied by Agent Core for every tool invocation.
 * Implementations must resolve it to one active Team run and must not fall back
 * to process-global state.
 */
public interface TeamToolRuntime {
    /** Confirm the already-bound Team and expose its stable identity to the model. */
    default Map<String, Object> buildTeam(String executionSessionId, TeamDraft team) {
        throw new TeamToolException("TEAM_TOOL_UNAVAILABLE", "build_team is not supported by this runtime");
    }

    /** Add one durable AI teammate through the Agent Core Team tool boundary. */
    default Map<String, Object> spawnTeammate(String executionSessionId, MemberDraft member) {
        throw new TeamToolException("TEAM_TOOL_UNAVAILABLE", "spawn_teammate is not supported by this runtime");
    }

    /** Create one or more durable task-board rows in the active Team run. */
    Map<String, Object> createTasks(String executionSessionId, List<TaskDraft> tasks);

    /** Read one task, all tasks, or the currently claimable tasks. */
    Map<String, Object> viewTasks(String executionSessionId, TaskQuery query);

    /** Update one task through the active Team run's authoritative coordinator. */
    Map<String, Object> updateTask(String executionSessionId, TaskUpdate update);

    /** List the active Team roster and runtime member states. */
    Map<String, Object> listMembers(String executionSessionId);

    /** Publish one durable point-to-point, multicast, or broadcast Team message. */
    default Map<String, Object> sendMessage(String executionSessionId, MessageDraft message) {
        throw new TeamToolException("TEAM_TOOL_UNAVAILABLE", "send_message is not supported by this runtime");
    }

    /** Input contract for {@code build_team}. */
    record TeamDraft(String displayName, String description, String leaderDisplayName,
            String leaderDescription, boolean enableHumanInTheTeam) {
        public TeamDraft {
            displayName = normalize(displayName);
            description = normalize(description);
            leaderDisplayName = normalize(leaderDisplayName);
            leaderDescription = normalize(leaderDescription);
        }
    }

    /** Input contract for the Python-compatible {@code spawn_teammate} tool. */
    record MemberDraft(String memberName, String displayName, String description,
            String prompt, String modelName) {
        public MemberDraft {
            memberName = normalize(memberName);
            displayName = normalize(displayName);
            description = normalize(description);
            prompt = normalize(prompt);
            modelName = normalize(modelName);
        }
    }

    /** Input contract for Python-compatible Team member messaging. */
    record MessageDraft(List<String> recipients, String content, String summary, boolean broadcast) {
        public MessageDraft {
            recipients = recipients == null ? List.of() : recipients.stream()
                    .map(TeamToolRuntime::normalize).filter(value -> !value.isEmpty()).distinct().toList();
            content = content == null ? "" : content.strip();
            summary = normalize(summary);
        }
    }

    /** Input contract for {@code create_task}. */
    record TaskDraft(String taskId, String title, String content, String assignee,
            List<String> dependencies) {
        public TaskDraft {
            taskId = normalize(taskId);
            title = normalize(title);
            content = content == null ? "" : content;
            assignee = normalize(assignee);
            dependencies = dependencies == null ? List.of() : List.copyOf(dependencies);
        }
    }

    /** Input contract for {@code view_task}. */
    record TaskQuery(String action, String taskId, String status) {
        public TaskQuery {
            action = normalize(action);
            taskId = normalize(taskId);
            status = normalize(status);
        }
    }

    /** Input contract for {@code update_task}. */
    record TaskUpdate(String taskId, String status, String title, String content,
            String assignee, List<String> addBlockedBy) {
        public TaskUpdate {
            taskId = normalize(taskId);
            status = normalize(status);
            title = title == null ? null : title.strip();
            content = content == null ? null : content;
            assignee = assignee == null ? null : assignee.strip();
            addBlockedBy = addBlockedBy == null ? List.of() : List.copyOf(addBlockedBy);
        }
    }

    /** Stable runtime failure returned to the model without leaking implementation details. */
    final class TeamToolException extends RuntimeException {
        private final String code;

        public TeamToolException(String code, String message) {
            super(message);
            this.code = normalize(code).isEmpty() ? "TEAM_TOOL_FAILED" : normalize(code);
        }

        public String code() {
            return code;
        }
    }

    private static String normalize(String value) {
        return value == null ? "" : value.strip();
    }
}
