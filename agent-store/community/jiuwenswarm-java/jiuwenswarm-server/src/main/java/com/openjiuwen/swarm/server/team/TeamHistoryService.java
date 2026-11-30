/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunCoordinator;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.MemberSnapshot;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.TaskSnapshot;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.TeamRunSnapshot;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.session.HistoryRecord;
import com.openjiuwen.swarm.common.session.SessionStore;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Read model for Team WebUI recovery and external-event publication. */
public final class TeamHistoryService {
    private static final int DEFAULT_LIMIT = 500;
    private static final int MAX_LIMIT = 1_000;
    private static final int DEFAULT_MAX_BYTES = 1024 * 1024;
    private static final int MAX_BYTES = 4 * 1024 * 1024;

    private final SessionStore sessions;
    private final TeamEntityStore entities;
    private final TeamRunCoordinator runs;
    private final TeamConversationService conversations;

    public TeamHistoryService(SessionStore sessions, TeamEntityStore entities,
            TeamRunCoordinator runs, TeamConversationService conversations) {
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.entities = Objects.requireNonNull(entities, "entities");
        this.runs = Objects.requireNonNull(runs, "runs");
        this.conversations = Objects.requireNonNull(conversations, "conversations");
    }

    public Map<String, Object> snapshot(String sessionId, String teamName) {
        TeamEntityStore.TeamEntity entity = requireEntity(teamName);
        TeamRunSnapshot snapshot = runs.snapshot(sessionId, teamName).orElse(null);
        List<Map<String, Object>> members = mergedMembers(entity, snapshot);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("session_id", sessionId);
        result.put("team_id", teamName);
        result.put("team_name", teamName);
        result.put("members", members);
        result.put("members_source", runs.isActive(sessionId, teamName) ? "live" : "db");
        result.put("tasks", visibleTasks(entity, snapshot));
        result.put("state", snapshot == null ? "idle" : snapshot.state());
        result.put("skill_revision", snapshot == null ? "" : snapshot.skillRevision());
        result.put("updated_at", snapshot == null ? entity.updatedAt() : snapshot.updatedAtEpochMillis() / 1000.0D);
        return result;
    }

    private List<Map<String, Object>> visibleTasks(TeamEntityStore.TeamEntity entity,
            TeamRunSnapshot snapshot) {
        if (snapshot == null || legacySyntheticLeaderTask(entity, snapshot)) {
            return List.of();
        }
        return snapshot.tasks().values().stream().map(this::taskMap).toList();
    }

    /**
     * Hide the single synthetic leader row written by Java builds before the
     * Team runner was aligned with Python's leader-first lifecycle. The match
     * is deliberately narrow so real tasks created by Team tools remain
     * visible.
     */
    private static boolean legacySyntheticLeaderTask(TeamEntityStore.TeamEntity entity,
            TeamRunSnapshot snapshot) {
        if (snapshot.tasks().size() != 1) {
            return false;
        }
        Map<String, Object> leader = map(entity.templateSnapshot().get("leader"));
        String leaderId = firstText(leader, "member_name", "member_id", "name");
        if (leaderId.isBlank() || entity.members().keySet().stream().anyMatch(id -> !leaderId.equals(id))) {
            return false;
        }
        Map<String, Object> effectiveLeader = entity.members().getOrDefault(leaderId, leader);
        String displayName = firstText(effectiveLeader, "display_name", "name");
        TaskSnapshot task = snapshot.tasks().values().iterator().next();
        if (!leaderId.equals(task.assignee())) {
            return false;
        }
        return "Team leader task".equals(task.title())
                || ("Task for " + leaderId).equals(task.title())
                || (!displayName.isBlank() && ("Task for " + displayName).equals(task.title()));
    }

    public Map<String, Object> members(String sessionId, String teamName) {
        TeamEntityStore.TeamEntity entity = requireEntity(teamName);
        TeamRunSnapshot snapshot = runs.snapshot(sessionId, teamName).orElse(null);
        List<Map<String, Object>> members = new ArrayList<>();
        entity.members().forEach((id, config) -> {
            if (!"human_agent".equals(firstText(config, "role"))) {
                return;
            }
            Map<String, Object> member = new LinkedHashMap<>(config);
            member.put("member_id", id);
            member.putIfAbsent("name", id);
            if (snapshot != null && snapshot.members().containsKey(id)) {
                MemberSnapshot live = snapshot.members().get(id);
                member.put("status", live.state());
                member.put("execution_status", live.state());
            } else {
                member.putIfAbsent("status", "idle");
                member.putIfAbsent("execution_status", "idle");
            }
            members.add(member);
        });
        return Map.of("session_id", sessionId, "team_id", teamName, "members", members);
    }

    public Map<String, Object> history(String sessionId, Object rawCursor, int rawLimit, int rawMaxBytes,
            String memberName) {
        int cursor = Math.max(0, integer(rawCursor, 0));
        int limit = Math.max(1, Math.min(rawLimit <= 0 ? DEFAULT_LIMIT : rawLimit, MAX_LIMIT));
        int maxBytes = Math.max(1, Math.min(rawMaxBytes <= 0 ? DEFAULT_MAX_BYTES : rawMaxBytes, MAX_BYTES));
        List<HistoryRecord> records = sessions.listHistory(sessionId).stream()
                .filter(TeamHistoryService::isTeamRecord)
                .filter(record -> memberName == null || memberName.isBlank()
                        || memberName.equals(firstText(record.eventPayload(), "member_name", "member_id")))
                .toList();
        List<Map<String, Object>> page = new ArrayList<>();
        int bytes = 0;
        int index = Math.min(cursor, records.size());
        while (index < records.size() && page.size() < limit) {
            Map<String, Object> value = records.get(index).toMap();
            int size = Json.stringify(value).getBytes(StandardCharsets.UTF_8).length;
            if (!page.isEmpty() && bytes + size > maxBytes) {
                break;
            }
            page.add(value);
            bytes += size;
            index++;
        }
        boolean hasMore = index < records.size();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("records", page);
        result.put("session_id", sessionId);
        result.put("cursor", cursor);
        result.put("next_cursor", hasMore ? index : null);
        result.put("has_more", hasMore);
        result.put("total", records.size());
        return result;
    }

    public Map<String, Object> publish(String sessionId, String teamName, String channelId,
            String requestId, Map<String, Object> event) {
        requireEntity(teamName);
        String type = firstText(event, "type");
        if (!"team.external_event".equals(type)) {
            throw new TeamControlService.TeamControlException(
                    "BAD_REQUEST", "external event type must be team.external_event");
        }
        boolean published = conversations.publishExternalEvent(sessionId, channelId, requestId, event);
        if (!published) {
            throw new TeamControlService.TeamControlException(
                    "TEAM_NOT_RUNNING", "team session has no active run");
        }
        return Map.of("published", true, "session_id", sessionId, "team_id", teamName);
    }

    /** Route a real human response into the active run and its durable event history. */
    public Map<String, Object> humanMessage(String sessionId, String teamName, String channelId,
            String requestId, String sender, String targetMemberId, String body, boolean broadcast) {
        TeamEntityStore.TeamEntity entity = requireEntity(teamName);
        String target = targetMemberId == null ? "" : targetMemberId.strip();
        if (target.isEmpty()) {
            List<String> humanMembers = entity.members().entrySet().stream()
                    .filter(entry -> "human_agent".equals(firstText(entry.getValue(), "role", "role_type")))
                    .map(Map.Entry::getKey)
                    .sorted()
                    .toList();
            if (humanMembers.size() == 1) {
                target = humanMembers.getFirst();
            }
        }
        if (!target.isEmpty()) {
            Map<String, Object> member = entity.members().get(target);
            if (member == null || !"human_agent".equals(firstText(member, "role", "role_type"))) {
                throw new TeamControlService.TeamControlException(
                        "HUMAN_MEMBER_NOT_FOUND", "target is not a human team member");
            }
        }
        boolean accepted = conversations.submitHumanMessage(sessionId, channelId, requestId,
                sender, target, body, broadcast);
        if (!accepted) {
            throw new TeamControlService.TeamControlException(
                    "HUMAN_INPUT_NOT_EXPECTED", "no matching human member task is waiting for input");
        }
        return Map.of("accepted", true, "session_id", sessionId, "team_id", teamName,
                "target_member_id", target);
    }

    private TeamEntityStore.TeamEntity requireEntity(String teamName) {
        TeamEntityStore.TeamEntity entity = entities.get(teamName);
        if (entity == null) {
            throw new TeamControlService.TeamControlException("TEAM_NOT_FOUND", "team entity is missing");
        }
        return entity;
    }

    private List<Map<String, Object>> mergedMembers(TeamEntityStore.TeamEntity entity,
            TeamRunSnapshot snapshot) {
        Map<String, Map<String, Object>> roster = new LinkedHashMap<>(entity.members());
        Map<String, Object> leader = map(entity.templateSnapshot().get("leader"));
        String leaderId = firstText(leader, "member_name", "member_id", "name");
        if (!leaderId.isBlank()) {
            Map<String, Object> leaderEntry = new LinkedHashMap<>(roster.getOrDefault(leaderId, leader));
            leaderEntry.putIfAbsent("role", "leader");
            roster.put(leaderId, java.util.Collections.unmodifiableMap(new LinkedHashMap<>(leaderEntry)));
        }
        List<Map<String, Object>> members = new ArrayList<>();
        roster.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            String id = entry.getKey();
            Map<String, Object> config = entry.getValue();
            Map<String, Object> member = new LinkedHashMap<>(config);
            member.putIfAbsent("member_id", id);
            member.putIfAbsent("name", id);
            member.putIfAbsent("status", "idle");
            member.putIfAbsent("execution_status", member.get("status"));
            if (snapshot != null && snapshot.members().containsKey(id)) {
                member.putAll(memberMap(snapshot.members().get(id)));
            }
            String displayName = firstText(config, "display_name", "name");
            if (!displayName.isBlank()) member.put("name", displayName);
            members.add(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(member)));
        });
        if (snapshot != null) {
            snapshot.members().entrySet().stream().filter(entry -> !roster.containsKey(entry.getKey()))
                    .sorted(Map.Entry.comparingByKey()).map(entry -> memberMap(entry.getValue()))
                    .forEach(members::add);
        }
        return List.copyOf(members);
    }

    private Map<String, Object> memberMap(MemberSnapshot snapshot) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("member_id", snapshot.memberId());
        result.put("name", snapshot.memberId());
        result.put("status", snapshot.state());
        result.put("execution_status", snapshot.state());
        result.put("transport", snapshot.transport());
        result.put("remote_agent_name", snapshot.remoteAgentName());
        result.put("last_sequence", snapshot.lastSequence());
        return result;
    }

    private Map<String, Object> taskMap(TaskSnapshot snapshot) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("task_id", snapshot.taskId());
        result.put("title", snapshot.title());
        result.put("content", snapshot.content());
        // The Python WebUI task board has no failed state. Keep it blocked,
        // while retaining the execution failure for diagnostics and recovery.
        result.put("status", "failed".equals(snapshot.status()) ? "blocked" : snapshot.status());
        result.put("execution_status", snapshot.status());
        result.put("assignee", snapshot.assignee());
        result.put("dependencies", snapshot.dependencies());
        result.put("updated_at", snapshot.updatedAtEpochMillis() / 1000.0D);
        return result;
    }

    private static boolean isTeamRecord(HistoryRecord record) {
        return "teammate".equals(record.role()) || record.eventType().startsWith("team.");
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

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(String.valueOf(key), item));
        return Map.copyOf(result);
    }

    private static int integer(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(value == null ? "" : String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
