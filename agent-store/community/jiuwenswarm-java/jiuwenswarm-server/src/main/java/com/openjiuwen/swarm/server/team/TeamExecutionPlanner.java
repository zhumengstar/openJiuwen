/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Builds one bounded, immutable execution plan from the current durable team roster. */
@FunctionalInterface
public interface TeamExecutionPlanner {
    /**
     * Plan a team turn. Explicit wire tasks take precedence over roster fan-out.
     *
     * @param entity durable team definition
     * @param requestId owning chat request
     * @param prompt user prompt
     * @param options decoded chat parameters
     * @return non-empty bounded plan
     */
    ExecutionPlan plan(TeamEntityStore.TeamEntity entity, String requestId, String prompt,
            Map<String, Object> options);

    /** Immutable turn plan. */
    record ExecutionPlan(List<MemberTask> tasks) {
        public ExecutionPlan {
            tasks = tasks == null ? List.of() : List.copyOf(tasks);
            if (tasks.isEmpty()) {
                throw new IllegalArgumentException("team execution plan has no tasks");
            }
        }
    }

    /**
     * One member invocation in a turn.
     *
     * <p>The initial leader invocation is orchestration work rather than a
     * user-visible task-board item. Explicit plans and tasks created through
     * Team tools remain visible.
     */
    record MemberTask(String taskId, String title, String content, String memberId, String role,
            String transportType, String remoteAgentName, Set<String> requiredCapabilities,
            Map<String, Object> memberConfig, List<String> dependencies, boolean taskBoardVisible) {
        public MemberTask {
            taskId = required(taskId, "taskId");
            title = required(title, "title");
            content = content == null ? "" : content;
            memberId = required(memberId, "memberId");
            role = role == null || role.isBlank() ? "teammate" : role.strip();
            transportType = transportType == null || transportType.isBlank() ? "local" : transportType.strip();
            remoteAgentName = remoteAgentName == null ? "" : remoteAgentName.strip();
            requiredCapabilities = requiredCapabilities == null ? Set.of() : Set.copyOf(requiredCapabilities);
            memberConfig = memberConfig == null ? Map.of() : Map.copyOf(memberConfig);
            dependencies = dependencies == null ? List.of() : List.copyOf(dependencies);
        }

        /** @return whether this task waits for a real human member response */
        public boolean human() {
            return "human_agent".equals(role);
        }

        private static String required(String value, String field) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(field + " is required");
            }
            return value.strip();
        }
    }
}
