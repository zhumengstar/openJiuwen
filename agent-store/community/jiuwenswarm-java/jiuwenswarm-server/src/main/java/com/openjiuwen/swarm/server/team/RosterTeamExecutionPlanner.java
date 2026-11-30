/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import com.openjiuwen.swarm.server.team.TeamExecutionPlanner.ExecutionPlan;
import com.openjiuwen.swarm.server.team.TeamExecutionPlanner.MemberTask;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Deterministic Team planner with an explicit per-request plan override.
 *
 * <p>Without an explicit plan only the leader receives the user turn. The
 * leader can then build the roster and create real task-board entries through
 * Team tools, matching the Python Team runner lifecycle.
 */
public final class RosterTeamExecutionPlanner implements TeamExecutionPlanner {
    public static final int DEFAULT_MAX_PARALLEL_MEMBERS = 8;
    public static final int MAX_PARALLEL_MEMBERS = 16;

    private final int maxParallelMembers;

    /** Create a planner with the default concurrency ceiling. */
    public RosterTeamExecutionPlanner() {
        this(DEFAULT_MAX_PARALLEL_MEMBERS);
    }

    /**
     * Create a planner with a bounded concurrency ceiling.
     *
     * @param maxParallelMembers maximum tasks in one turn
     */
    public RosterTeamExecutionPlanner(int maxParallelMembers) {
        if (maxParallelMembers < 1 || maxParallelMembers > MAX_PARALLEL_MEMBERS) {
            throw new IllegalArgumentException("maxParallelMembers must be between 1 and 16");
        }
        this.maxParallelMembers = maxParallelMembers;
    }

    @Override
    public ExecutionPlan plan(TeamEntityStore.TeamEntity entity, String requestId, String prompt,
            Map<String, Object> options) {
        Map<String, Map<String, Object>> roster = roster(entity);
        List<MemberTask> explicit = explicitTasks(options == null ? null : options.get("team_plan"), roster, prompt);
        List<MemberTask> tasks = explicit.isEmpty() ? leaderTurn(entity, roster, prompt)
                : orderByDependencies(explicit);
        if (tasks.size() > maxParallelMembers) {
            throw new IllegalArgumentException("team execution plan exceeds the parallel member limit");
        }
        Set<String> ids = new LinkedHashSet<>();
        for (MemberTask task : tasks) {
            if (!ids.add(task.taskId())) {
                throw new IllegalArgumentException("team execution plan contains duplicate task ids");
            }
        }
        return new ExecutionPlan(tasks);
    }

    private static List<MemberTask> orderByDependencies(List<MemberTask> tasks) {
        Map<String, MemberTask> byId = new LinkedHashMap<>();
        for (MemberTask task : tasks) {
            if (byId.putIfAbsent(task.taskId(), task) != null) {
                throw new IllegalArgumentException("team execution plan contains duplicate task ids");
            }
        }
        tasks.forEach(task -> task.dependencies().forEach(dependency -> {
            if (!byId.containsKey(dependency)) {
                throw new IllegalArgumentException("team execution plan contains an unknown dependency");
            }
        }));
        List<MemberTask> ordered = new ArrayList<>();
        Set<String> completed = new LinkedHashSet<>();
        while (ordered.size() < tasks.size()) {
            int before = ordered.size();
            for (MemberTask task : tasks) {
                if (!completed.contains(task.taskId()) && completed.containsAll(task.dependencies())) {
                    ordered.add(task);
                    completed.add(task.taskId());
                }
            }
            if (ordered.size() == before) {
                throw new IllegalArgumentException("team execution plan contains a dependency cycle");
            }
        }
        return List.copyOf(ordered);
    }

    private static List<MemberTask> explicitTasks(Object raw, Map<String, Map<String, Object>> roster,
            String fallbackPrompt) {
        if (!(raw instanceof Iterable<?> values)) {
            return List.of();
        }
        List<MemberTask> result = new ArrayList<>();
        for (Object value : values) {
            Map<String, Object> item = map(value);
            String memberId = firstText(item, "assignee", "member_id", "member_name");
            Map<String, Object> member = roster.get(memberId);
            if (member == null) {
                throw new IllegalArgumentException("team plan assignee is not in the roster");
            }
            String title = firstText(item, "title", "name");
            String content = firstText(item, "content", "prompt", "description");
            result.add(toTask(memberId, member,
                    firstText(item, "task_id").isBlank() ? UUID.randomUUID().toString() : firstText(item, "task_id"),
                    title.isBlank() ? "Task for " + memberId : title,
                    content.isBlank() ? fallbackPrompt : content, stringList(item.get("dependencies")), true));
        }
        return result;
    }

    private static List<MemberTask> leaderTurn(TeamEntityStore.TeamEntity entity,
            Map<String, Map<String, Object>> roster, String prompt) {
        Map<String, Object> configuredLeader = map(entity.templateSnapshot().get("leader"));
        String configuredLeaderId = firstText(configuredLeader, "member_name", "member_id", "name");
        String leaderId = configuredLeaderId;
        if (leaderId.isBlank()) {
            leaderId = roster.entrySet().stream()
                    .filter(entry -> "leader".equals(role(entry.getValue())))
                    .map(Map.Entry::getKey).sorted().findFirst()
                    .orElseGet(() -> roster.entrySet().stream()
                            .filter(entry -> !"human_agent".equals(role(entry.getValue())))
                            .map(Map.Entry::getKey).sorted().findFirst().orElse("team_leader"));
        }
        Map<String, Object> leader = new LinkedHashMap<>(roster.getOrDefault(leaderId, configuredLeader));
        leader.putIfAbsent("role", "leader");
        return List.of(toTask(leaderId, leader, UUID.randomUUID().toString(),
                "Team leader turn", prompt, List.of(), false));
    }

    private static MemberTask toTask(String memberId, Map<String, Object> member, String taskId,
            String title, String content, List<String> dependencies, boolean taskBoardVisible) {
        Map<String, Object> transport = map(member.get("transport"));
        String transportType = firstText(transport, "type");
        if (transportType.isBlank()) {
            transportType = firstText(member, "transport_type", "runtime");
        }
        return new MemberTask(taskId, title, content, memberId, role(member),
                transportType.isBlank() ? "local" : transportType,
                firstText(member, "remote_agent_name", "agent_name"),
                stringSet(member.get("required_capabilities")), member, dependencies, taskBoardVisible);
    }

    private static Map<String, Map<String, Object>> roster(TeamEntityStore.TeamEntity entity) {
        Map<String, Map<String, Object>> result = new LinkedHashMap<>(entity.members());
        Map<String, Object> leader = map(entity.templateSnapshot().get("leader"));
        String leaderId = firstText(leader, "member_name", "member_id", "name");
        if (!leaderId.isBlank()) {
            Map<String, Object> config = new LinkedHashMap<>(result.getOrDefault(leaderId, leader));
            config.putIfAbsent("role", "leader");
            Object templateTransport = entity.templateSnapshot().get("transport");
            if (templateTransport != null) {
                config.putIfAbsent("transport", templateTransport);
            }
            result.put(leaderId, config);
        }
        return result;
    }

    private static String role(Map<String, Object> member) {
        String value = firstText(member, "role", "role_type");
        return value.isBlank() ? "teammate" : value;
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    private static Set<String> stringSet(Object value) {
        if (!(value instanceof Iterable<?> values)) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        values.forEach(item -> {
            if (item != null && !String.valueOf(item).isBlank()) {
                result.add(String.valueOf(item).strip());
            }
        });
        return Set.copyOf(result);
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof Iterable<?> values)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        values.forEach(item -> {
            if (item != null && !String.valueOf(item).isBlank()) {
                result.add(String.valueOf(item).strip());
            }
        });
        return List.copyOf(result);
    }

    private static String firstText(Map<String, Object> values, String... keys) {
        for (String key : keys) {
            Object value = values.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value).strip();
            }
        }
        return "";
    }
}
