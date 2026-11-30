/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.team;

import com.openjiuwen.swarm.agents.harness.team.TeamModeResolver;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamPermissionScope;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunCoordinator;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.MemberSnapshot;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.TaskSnapshot;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.TeamRunSnapshot;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.MemberDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.MessageDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskQuery;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskUpdate;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TeamDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TeamToolException;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Resolves Agent Core execution sessions to active Swarm Team runs.
 *
 * <p>All writes go through {@link TeamRunCoordinator}. The scope registry only
 * carries ephemeral routing and authorization context; it is never a second
 * task store.
 */
public final class ScopedTeamToolRuntime implements TeamToolRuntime, AutoCloseable {
    private static final Pattern SAFE_TASK_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private static final Pattern SAFE_MEMBER_ID = Pattern.compile("[a-z][a-z0-9-]{0,63}");
    private static final int MAX_MEMBER_TEXT_CHARS = 4_096;
    private static final int MAX_MEMBER_PROMPT_CHARS = 65_536;
    private static final int MAX_MESSAGE_CONTENT_CHARS = 32_768;
    private static final int MAX_MESSAGE_RECIPIENTS = 32;
    private static final int MAX_TASK_TITLE_CHARS = 256;
    private static final int MAX_TASK_CONTENT_CHARS = 65_536;
    private static final int MAX_TASK_DEPENDENCIES = 64;

    private final TeamRunCoordinator coordinator;
    private final TeamEntityStore entities;
    private final CoreTeamToolsAdapter coreTools;
    private final Map<String, ExecutionScope> scopes = new ConcurrentHashMap<>();
    private final Map<RunKey, RunLock> runLocks = new ConcurrentHashMap<>();
    private final Map<RunKey, RunListener> runListeners = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    public ScopedTeamToolRuntime(TeamRunCoordinator coordinator, TeamEntityStore entities) {
        this(coordinator, entities, new CoreTeamToolsAdapter());
    }

    ScopedTeamToolRuntime(TeamRunCoordinator coordinator, TeamEntityStore entities,
            CoreTeamToolsAdapter coreTools) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.entities = Objects.requireNonNull(entities, "entities");
        this.coreTools = Objects.requireNonNull(coreTools, "coreTools");
        this.coreTools.setAutoLaunchListener(this::notifyMemberStarted);
    }

    /** Bind the active Team turn to lifecycle callbacks driven by Agent Core tools. */
    public RunHandle bindRun(String sessionId, String teamId, RunListener listener) {
        if (closed.get()) {
            throw new IllegalStateException("Team tool runtime is closed");
        }
        RunKey key = new RunKey(required(sessionId, "sessionId"), required(teamId, "teamId"));
        RunLock runLock = retainRunLock(key);
        if (runListeners.putIfAbsent(key, Objects.requireNonNull(listener, "listener")) != null) {
            releaseRunLock(key, runLock);
            throw new IllegalStateException("Team tool run listener is already active");
        }
        TeamEntityStore.TeamEntity entity = entities.get(key.teamId);
        if (entity == null) {
            runListeners.remove(key, listener);
            releaseRunLock(key, runLock);
            throw failure("TEAM_NOT_FOUND", "Team entity is unavailable");
        }
        try {
            coreTools.synchronize(key.sessionId, entity);
            coordinator.snapshot(key.sessionId, key.teamId).ifPresent(snapshot ->
                    coreTools.synchronizeTasks(key.sessionId, entity, snapshot.tasks()));
            return new RunHandle(this, key, runLock, listener);
        } catch (RuntimeException error) {
            runListeners.remove(key, listener);
            releaseRunLock(key, runLock);
            throw error;
        }
    }

    /** Bind one Agent Runtime conversation to exactly one active Team member. */
    public ScopeHandle openScope(String executionSessionId, String sessionId, String teamId,
            String memberId, String role) {
        return openScope(executionSessionId, sessionId, teamId, memberId, role,
                TeamPermissionScope.unrestricted());
    }

    /** Bind a Team member with the permissions narrowed by the run coordinator. */
    public ScopeHandle openScope(String executionSessionId, String sessionId, String teamId,
            String memberId, String role, TeamPermissionScope permissions) {
        if (closed.get()) {
            throw new IllegalStateException("Team tool runtime is closed");
        }
        String execution = required(executionSessionId, "executionSessionId");
        RunKey key = new RunKey(required(sessionId, "sessionId"), required(teamId, "teamId"));
        RunLock runLock = retainRunLock(key);
        ExecutionScope scope = new ExecutionScope(execution, key, required(memberId, "memberId"),
                normalizeRole(role), permissions == null ? TeamPermissionScope.denyAll() : permissions, runLock);
        if (scopes.putIfAbsent(execution, scope) != null) {
            releaseRunLock(key, runLock);
            throw new IllegalStateException("Team tool execution scope is already active");
        }
        return new ScopeHandle(this, scope);
    }

    @Override
    public Map<String, Object> buildTeam(String executionSessionId, TeamDraft team) {
        ExecutionScope scope = requireLeader(executionSessionId, "build_team");
        if (team == null || team.displayName().isEmpty() || team.description().isEmpty()
                || team.leaderDisplayName().isEmpty() || team.leaderDescription().isEmpty()) {
            throw failure("INVALID_TEAM_TOOL_INPUT", "Team and leader descriptions are required");
        }
        bounded(team.displayName(), MAX_MEMBER_TEXT_CHARS, "team display name");
        bounded(team.description(), MAX_MEMBER_TEXT_CHARS, "team description");
        bounded(team.leaderDisplayName(), MAX_MEMBER_TEXT_CHARS, "leader display name");
        bounded(team.leaderDescription(), MAX_MEMBER_TEXT_CHARS, "leader description");
        synchronized (scope.runLock.monitor) {
            TeamEntityStore.TeamEntity entity = entity(scope);
            Map<String, Object> result = coreTools.invoke(scope.key.sessionId, entity, "build_team", Map.of(
                    "display_name", team.displayName(), "team_desc", team.description(),
                    "leader_display_name", team.leaderDisplayName(), "leader_desc", team.leaderDescription(),
                    "enable_hitt", team.enableHumanInTheTeam()));
            Map<String, Object> response = new LinkedHashMap<>(result);
            Map<String, Object> template = entity.templateSnapshot();
            Map<String, Object> leader = map(template.get("leader"));
            response.put("team_name", entity.teamName());
            response.put("display_name", fallbackText(firstText(template, "display_name", "team_name"),
                    entity.teamName()));
            response.put("team_desc", firstText(template, "description", "desc"));
            response.put("leader_member_name", fallbackText(
                    firstText(leader, "member_name", "member_id", "name"), scope.memberId));
            response.put("leader_display_name", fallbackText(
                    firstText(leader, "display_name", "name"), scope.memberId));
            response.put("leader_desc", firstText(leader, "description", "desc", "persona"));
            response.put("enable_hitt", Boolean.parseBoolean(
                    fallbackText(firstText(template, "enable_hitt"), "false")));
            response.put("team_mode", TeamModeResolver.resolve(entity.templateSnapshot()));
            response.put("bound", true);
            return Map.copyOf(response);
        }
    }

    @Override
    public Map<String, Object> spawnTeammate(String executionSessionId, MemberDraft member) {
        ExecutionScope scope = requireLeader(executionSessionId, "spawn_teammate");
        if (member == null || member.memberName().isEmpty() || member.displayName().isEmpty()
                || member.description().isEmpty()) {
            throw failure("INVALID_TEAM_TOOL_INPUT", "member_name, display_name, and desc are required");
        }
        if (!SAFE_MEMBER_ID.matcher(member.memberName()).matches()
                || ".".equals(member.memberName()) || "..".equals(member.memberName())) {
            throw failure("INVALID_TEAM_TOOL_INPUT", "invalid Team member ID");
        }
        bounded(member.displayName(), MAX_MEMBER_TEXT_CHARS, "member display name");
        bounded(member.description(), MAX_MEMBER_TEXT_CHARS, "member description");
        bounded(member.prompt(), MAX_MEMBER_PROMPT_CHARS, "member prompt");
        bounded(member.modelName(), MAX_MEMBER_TEXT_CHARS, "member model name");
        synchronized (scope.runLock.monitor) {
            TeamEntityStore.TeamEntity entity = entity(scope);
            String mode = TeamModeResolver.resolve(entity.templateSnapshot());
            if ("predefined".equals(mode)) {
                throw failure("TEAM_ROSTER_LOCKED", "predefined Team mode does not allow dynamic members");
            }
            if (roster(scope).containsKey(member.memberName())) {
                throw failure("TEAM_MEMBER_EXISTS", "Team member already exists");
            }
            Map<String, Object> coreInput = new LinkedHashMap<>();
            coreInput.put("member_name", member.memberName());
            coreInput.put("display_name", member.displayName());
            coreInput.put("desc", member.description());
            if (!member.prompt().isEmpty()) {
                coreInput.put("prompt", member.prompt());
            }
            if (!member.modelName().isEmpty()) {
                coreInput.put("model_name", member.modelName());
            }
            coreTools.invoke(scope.key.sessionId, entity, "spawn_member", coreInput);

            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("member_name", member.memberName());
            metadata.put("display_name", member.displayName());
            metadata.put("description", member.description());
            metadata.put("desc", member.description());
            metadata.put("role", "teammate");
            metadata.put("role_type", "teammate");
            metadata.put("transport_type", "local");
            if (!member.prompt().isEmpty()) {
                metadata.put("prompt", member.prompt());
            }
            if (!member.modelName().isEmpty()) {
                metadata.put("model_name", member.modelName());
            }
            TeamEntityStore.TeamEntity updated;
            try {
                updated = entities.addMember(entity.teamName(), member.memberName(), metadata);
            } catch (TeamEntityStore.TeamEntityStoreError error) {
                coreTools.release(scope.key.sessionId, entity.teamName());
                if ("CONFLICT".equals(error.getCode())) {
                    throw failure("TEAM_MEMBER_EXISTS", "Team member already exists");
                }
                throw failure("TEAM_MEMBER_PERSIST_FAILED", "Unable to persist Team member");
            }
            coreTools.synchronize(scope.key.sessionId, updated);
            return Map.of("member_name", member.memberName(), "display_name", member.displayName(),
                    "team_name", entity.teamName(), "team_mode", mode, "status", "unstarted");
        }
    }

    @Override
    public Map<String, Object> createTasks(String executionSessionId, List<TaskDraft> drafts) {
        ExecutionScope scope = requireLeader(executionSessionId, "create_task");
        if (drafts == null || drafts.isEmpty() || drafts.size() > 32) {
            throw failure("INVALID_TEAM_TOOL_INPUT", "tasks must contain between 1 and 32 items");
        }
        synchronized (scope.runLock.monitor) {
            TeamRunSnapshot snapshot = snapshot(scope);
            Set<String> memberIds = roster(scope).keySet();
            Map<String, TaskDraft> normalized = new LinkedHashMap<>();
            for (TaskDraft draft : drafts) {
                if (draft == null) {
                    throw failure("INVALID_TEAM_TOOL_INPUT", "task must not be null");
                }
                String id = draft.taskId().isEmpty() ? UUID.randomUUID().toString() : safeTaskId(draft.taskId());
                if (normalized.containsKey(id) || snapshot.tasks().containsKey(id)) {
                    throw failure("TEAM_TASK_EXISTS", "team task already exists");
                }
                if (draft.title().isEmpty() || draft.content().isEmpty()) {
                    throw failure("INVALID_TEAM_TOOL_INPUT", "task title and content are required");
                }
                bounded(draft.title(), MAX_TASK_TITLE_CHARS, "task title");
                bounded(draft.content(), MAX_TASK_CONTENT_CHARS, "task content");
                if (draft.dependencies().size() > MAX_TASK_DEPENDENCIES) {
                    throw failure("INVALID_TEAM_TOOL_INPUT", "too many task dependencies");
                }
                validateAssignee(draft.assignee(), memberIds);
                normalized.put(id, new TaskDraft(id, draft.title(), draft.content(), draft.assignee(),
                        normalizedIds(draft.dependencies())));
            }
            List<TaskDraft> ordered = dependencyOrder(snapshot.tasks().keySet(), normalized);
            coreTools.synchronizeTasks(scope.key.sessionId, entity(scope), snapshot.tasks());
            List<Map<String, Object>> coreTasks = ordered.stream().map(ScopedTeamToolRuntime::coreTaskMap).toList();
            coreTools.invoke(scope.key.sessionId, entity(scope), "create_task", Map.of("tasks", coreTasks));
            Map<String, TaskSnapshot> created = new LinkedHashMap<>();
            for (TaskDraft draft : ordered) {
                created.put(draft.taskId(), coordinator.createTask(scope.key.sessionId, scope.key.teamId,
                        draft.taskId(), draft.title(), draft.content(), draft.assignee(), draft.dependencies()));
            }
            List<Map<String, Object>> result = normalized.keySet().stream().map(created::get)
                    .map(ScopedTeamToolRuntime::taskMap).toList();
            notifyTasksAvailable(scope.key, List.copyOf(created.values()));
            return Map.of("tasks", result, "count", result.size());
        }
    }

    @Override
    public Map<String, Object> viewTasks(String executionSessionId, TaskQuery query) {
        ExecutionScope scope = requireAllowedScope(executionSessionId, "view_task");
        TaskQuery safeQuery = query == null ? new TaskQuery("list", "", "") : query;
        TeamRunSnapshot snapshot = snapshot(scope);
        String action = safeQuery.action().isEmpty() ? "list" : safeQuery.action();
        if ("get".equals(action)) {
            TaskSnapshot task = snapshot.tasks().get(safeTaskId(safeQuery.taskId()));
            if (task == null) {
                throw failure("TEAM_TASK_NOT_FOUND", "team task was not found");
            }
            return taskMap(task);
        }
        if (!Set.of("list", "claimable").contains(action)) {
            throw failure("INVALID_TEAM_TOOL_INPUT", "unsupported task query action");
        }
        List<Map<String, Object>> tasks = snapshot.tasks().values().stream()
                .filter(task -> safeQuery.status().isEmpty() || safeQuery.status().equals(task.status()))
                .filter(task -> !"claimable".equals(action) || "pending".equals(task.status()))
                .sorted(Comparator.comparing(TaskSnapshot::taskId)).map(ScopedTeamToolRuntime::taskMap).toList();
        return Map.of("tasks", tasks, "count", tasks.size());
    }

    @Override
    public Map<String, Object> updateTask(String executionSessionId, TaskUpdate update) {
        ExecutionScope scope = requireLeader(executionSessionId, "update_task");
        if (update == null || update.taskId().isEmpty()) {
            throw failure("INVALID_TEAM_TOOL_INPUT", "task_id is required");
        }
        synchronized (scope.runLock.monitor) {
            TeamRunSnapshot snapshot = snapshot(scope);
            if ("*".equals(update.taskId())) {
                if (!"cancelled".equals(update.status())) {
                    throw failure("INVALID_TEAM_TOOL_INPUT", "wildcard update only supports cancellation");
                }
                coreTools.invoke(scope.key.sessionId, entity(scope), "update_task",
                        Map.of("task_id", "*", "status", "cancelled"));
                int count = 0;
                for (TaskSnapshot task : snapshot.tasks().values()) {
                    if (!Set.of("completed", "cancelled").contains(task.status())) {
                        coordinator.transitionTask(scope.key.sessionId, scope.key.teamId,
                                task.taskId(), "cancelled");
                        count++;
                    }
                }
                notifyTaskBoardChanged(scope.key);
                return Map.of("cancelled_count", count, "status", "cancelled");
            }
            String taskId = safeTaskId(update.taskId());
            TaskSnapshot current = snapshot.tasks().get(taskId);
            if (current == null) {
                throw failure("TEAM_TASK_NOT_FOUND", "team task was not found");
            }
            if (isHumanMember(scope, current.assignee())) {
                throw failure("TEAM_TASK_LOCKED", "human member tasks cannot be changed by a model");
            }
            if (!update.status().isEmpty()) {
                if (!"cancelled".equals(update.status())) {
                    throw failure("INVALID_TEAM_TOOL_INPUT", "only cancellation is supported by update_task");
                }
                coreTools.invoke(scope.key.sessionId, entity(scope), "update_task",
                        Map.of("task_id", taskId, "status", "cancelled"));
                TaskSnapshot cancelled = coordinator.transitionTask(scope.key.sessionId, scope.key.teamId,
                        taskId, "cancelled");
                notifyTaskBoardChanged(scope.key);
                return taskMap(cancelled);
            }
            if (update.title() == null && update.content() == null && update.assignee() == null
                    && update.addBlockedBy().isEmpty()) {
                throw failure("INVALID_TEAM_TOOL_INPUT", "at least one task update is required");
            }
            if (update.title() != null) {
                bounded(update.title(), MAX_TASK_TITLE_CHARS, "task title");
            }
            if (update.content() != null) {
                bounded(update.content(), MAX_TASK_CONTENT_CHARS, "task content");
            }
            if (update.addBlockedBy().size() > MAX_TASK_DEPENDENCIES) {
                throw failure("INVALID_TEAM_TOOL_INPUT", "too many task dependencies");
            }
            Set<String> memberIds = roster(scope).keySet();
            if (update.assignee() != null) {
                validateAssignee(update.assignee(), memberIds);
            }
            List<String> additions = normalizedIds(update.addBlockedBy());
            validateUpdatedDependencies(taskId, additions, snapshot.tasks());
            Map<String, Object> coreInput = coreUpdateInput(taskId, update, false);
            if (coreInput.size() > 1) {
                coreTools.invoke(scope.key.sessionId, entity(scope), "update_task", coreInput);
            }
            if (update.assignee() != null && !update.assignee().equals(current.assignee())
                    && !coreTools.reassignTask(scope.key.sessionId, entity(scope), taskId, update.assignee())) {
                throw failure("TEAM_CORE_TOOL_REJECTED", "Agent Core Team task reassignment was rejected");
            }
            TaskSnapshot changed = coordinator.updateTask(scope.key.sessionId, scope.key.teamId, taskId,
                    update.title(), update.content(), update.assignee(), additions);
            notifyTasksAvailable(scope.key, List.of(changed));
            return Map.of("task", taskMap(changed), "updated", true);
        }
    }

    @Override
    public Map<String, Object> listMembers(String executionSessionId) {
        ExecutionScope scope = requireLeader(executionSessionId, "list_members");
        TeamRunSnapshot snapshot = snapshot(scope);
        List<Map<String, Object>> members = new ArrayList<>();
        roster(scope).entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            Map<String, Object> configured = entry.getValue();
            MemberSnapshot runtime = snapshot.members().get(entry.getKey());
            Map<String, Object> member = new LinkedHashMap<>();
            member.put("member_name", entry.getKey());
            member.put("display_name", firstText(configured, "display_name", "name", "member_name"));
            member.put("role", normalizedMemberRole(firstText(configured, "role", "role_type")));
            member.put("status", runtime == null ? "unstarted" : runtime.state());
            member.put("transport", runtime == null
                    ? configuredTransport(configured) : runtime.transport());
            members.add(Map.copyOf(member));
        });
        return Map.of("members", List.copyOf(members), "count", members.size());
    }

    @Override
    public Map<String, Object> sendMessage(String executionSessionId, MessageDraft message) {
        ExecutionScope scope = requireAllowedScope(executionSessionId, "send_message");
        if (message == null || message.content().isEmpty()) {
            throw failure("INVALID_TEAM_TOOL_INPUT", "message content is required");
        }
        bounded(message.content(), MAX_MESSAGE_CONTENT_CHARS, "message content");
        if (!message.broadcast() && (message.recipients().isEmpty()
                || message.recipients().size() > MAX_MESSAGE_RECIPIENTS)) {
            throw failure("INVALID_TEAM_TOOL_INPUT", "message must have between 1 and 32 recipients");
        }
        Map<String, Map<String, Object>> roster = roster(scope);
        List<String> recipients = message.broadcast()
                ? roster.keySet().stream().filter(memberId -> !scope.memberId.equals(memberId)).sorted().toList()
                : message.recipients().stream().map(recipient -> resolveRecipient(scope, recipient, roster)).toList();
        if (message.broadcast() && recipients.isEmpty()) {
            throw failure("TEAM_MEMBER_NOT_FOUND", "Team has no broadcast recipients");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", message.broadcast() ? "team.message.broadcast"
                : recipients.size() == 1 ? "team.message.p2p" : "team.message.multicast");
        payload.put("message_id", UUID.randomUUID().toString());
        payload.put("from_member", scope.memberId);
        payload.put("content", message.content());
        payload.put("summary", message.summary());
        payload.put("broadcast", message.broadcast());
        payload.put("recipients", recipients);
        if (recipients.size() == 1) {
            payload.put("to_member", recipients.getFirst());
        }
        TeamEntityStore.TeamEntity entity = entity(scope);
        Map<String, Object> coreResult = coreTools.sendMessage(scope.key.sessionId, entity,
                scope.memberId, recipients, message.content(), message.broadcast());
        coordinator.publishTeamMessage(scope.key.sessionId, scope.key.teamId,
                executionSessionId, scope.memberId, payload);
        notifyMessagesAvailable(scope.key, scope.memberId, recipients);
        return Map.of("type", message.broadcast() ? "broadcast"
                        : recipients.size() == 1 ? "message" : "multicast",
                "from", scope.memberId, "recipients", recipients,
                "summary", message.summary(), "message_ids", coreResult.get("message_ids"),
                "queued", true, "delivery_status", "mailbox_queued");
    }

    /** Exposed for lifecycle tests and diagnostics without returning scope contents. */
    public boolean hasScope(String executionSessionId) {
        return scopes.containsKey(executionSessionId);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        scopes.clear();
        runListeners.clear();
        runLocks.clear();
        coreTools.close();
    }

    List<CoreTeamToolsAdapter.MailboxMessage> drainMailbox(String sessionId, String teamId, String memberId) {
        TeamEntityStore.TeamEntity entity = entities.get(teamId);
        return entity == null ? List.of() : coreTools.drainMailbox(sessionId, entity, memberId);
    }

    boolean claimTask(String sessionId, String teamId, String memberId, String taskId) {
        TeamEntityStore.TeamEntity entity = entities.get(teamId);
        return entity != null && coreTools.claimTask(sessionId, entity, memberId, taskId);
    }

    boolean startMember(String sessionId, String teamId, String memberId) {
        TeamEntityStore.TeamEntity entity = entities.get(teamId);
        return entity != null && coreTools.startMember(sessionId, entity, memberId);
    }

    boolean completeTask(String sessionId, String teamId, String memberId, String taskId) {
        TeamEntityStore.TeamEntity entity = entities.get(teamId);
        return entity != null && coreTools.completeTask(sessionId, entity, memberId, taskId);
    }

    private ExecutionScope requireLeader(String executionSessionId, String operation) {
        ExecutionScope scope = requireAllowedScope(executionSessionId, operation);
        if (!"leader".equals(scope.role)) {
            throw failure("TEAM_TOOL_FORBIDDEN", operation + " requires the Team leader role");
        }
        return scope;
    }

    private ExecutionScope requireAllowedScope(String executionSessionId, String operation) {
        ExecutionScope scope = requireScope(executionSessionId);
        if (!scope.permissions.tools().contains("*") && !scope.permissions.tools().contains(operation)) {
            throw failure("TEAM_TOOL_FORBIDDEN", operation + " is outside the delegated Team tool scope");
        }
        return scope;
    }

    private ExecutionScope requireScope(String executionSessionId) {
        ExecutionScope scope = scopes.get(required(executionSessionId, "executionSessionId"));
        if (scope == null) {
            throw failure("TEAM_CONTEXT_UNAVAILABLE", "Team tools require an active Team member execution");
        }
        return scope;
    }

    private TeamRunSnapshot snapshot(ExecutionScope scope) {
        return coordinator.snapshot(scope.key.sessionId, scope.key.teamId)
                .orElseThrow(() -> failure("TEAM_CONTEXT_UNAVAILABLE", "active Team run is unavailable"));
    }

    private TeamEntityStore.TeamEntity entity(ExecutionScope scope) {
        TeamEntityStore.TeamEntity entity = entities.get(scope.key.teamId);
        if (entity == null) {
            throw failure("TEAM_NOT_FOUND", "Team entity is unavailable");
        }
        return entity;
    }

    private Map<String, Map<String, Object>> roster(ExecutionScope scope) {
        TeamEntityStore.TeamEntity entity = entity(scope);
        Map<String, Map<String, Object>> roster = new LinkedHashMap<>(entity.members());
        Map<String, Object> leader = map(entity.templateSnapshot().get("leader"));
        String leaderId = firstText(leader, "member_name", "member_id", "name");
        if (!leaderId.isEmpty()) {
            Map<String, Object> value = new LinkedHashMap<>(roster.getOrDefault(leaderId, leader));
            value.putIfAbsent("role", "leader");
            roster.put(leaderId, Map.copyOf(value));
        }
        roster.putIfAbsent(scope.memberId, Map.of("role", scope.role, "display_name", scope.memberId));
        return Map.copyOf(roster);
    }

    private boolean isHumanMember(ExecutionScope scope, String memberId) {
        if (memberId == null || memberId.isBlank()) {
            return false;
        }
        return "human_agent".equals(normalizedMemberRole(firstText(roster(scope).getOrDefault(memberId, Map.of()),
                "role", "role_type")));
    }

    private String resolveRecipient(ExecutionScope scope, String recipient,
            Map<String, Map<String, Object>> roster) {
        String value = required(recipient, "message recipient");
        if ("user".equals(value)) {
            return value;
        }
        if ("leader".equals(value)) {
            String leader = firstText(map(entity(scope).templateSnapshot().get("leader")),
                    "member_name", "member_id", "name");
            if (!leader.isEmpty()) {
                return leader;
            }
        }
        if (!roster.containsKey(value)) {
            throw failure("TEAM_MEMBER_NOT_FOUND", "message recipient is not in the Team roster");
        }
        return value;
    }

    private void closeScope(ExecutionScope scope) {
        if (!scope.closed.compareAndSet(false, true)) {
            return;
        }
        scopes.remove(scope.executionSessionId, scope);
        releaseRunLock(scope.key, scope.runLock);
    }

    private RunLock retainRunLock(RunKey key) {
        return runLocks.compute(key, (ignored, current) -> {
            RunLock value = current == null ? new RunLock() : current;
            value.references.incrementAndGet();
            return value;
        });
    }

    private void closeRun(RunKey key, RunLock runLock, RunListener listener) {
        runListeners.remove(key, listener);
        releaseRunLock(key, runLock);
    }

    private void notifyMemberStarted(String sessionId, String teamId, String memberId) {
        RunListener listener = runListeners.get(new RunKey(sessionId, teamId));
        if (listener != null) {
            listener.onMemberStarted(memberId);
        }
    }

    private void notifyTasksAvailable(RunKey key, List<TaskSnapshot> tasks) {
        RunListener listener = runListeners.get(key);
        if (listener != null) {
            listener.onTasksAvailable(tasks);
        }
    }

    private void notifyTaskBoardChanged(RunKey key) {
        RunListener listener = runListeners.get(key);
        if (listener != null) {
            listener.onTaskBoardChanged();
        }
    }

    private void notifyMessagesAvailable(RunKey key, String sender, List<String> recipients) {
        RunListener listener = runListeners.get(key);
        if (listener != null) {
            listener.onMessagesAvailable(sender, recipients);
        }
    }

    private void releaseRunLock(RunKey key, RunLock runLock) {
        if (runLock.references.decrementAndGet() == 0) {
            runLocks.remove(key, runLock);
            coreTools.release(key.sessionId, key.teamId);
        }
    }

    private static List<TaskDraft> dependencyOrder(Set<String> existing, Map<String, TaskDraft> drafts) {
        Set<String> known = new LinkedHashSet<>(existing);
        known.addAll(drafts.keySet());
        drafts.values().forEach(draft -> draft.dependencies().forEach(dependency -> {
            if (!known.contains(dependency)) {
                throw failure("TEAM_TASK_DEPENDENCY_NOT_FOUND", "team task dependency does not exist");
            }
            if (draft.taskId().equals(dependency)) {
                throw failure("TEAM_TASK_DEPENDENCY_CYCLE", "team task cannot depend on itself");
            }
        }));
        List<TaskDraft> ordered = new ArrayList<>();
        Set<String> available = new LinkedHashSet<>(existing);
        while (ordered.size() < drafts.size()) {
            int before = ordered.size();
            for (TaskDraft draft : drafts.values()) {
                if (!available.contains(draft.taskId()) && available.containsAll(draft.dependencies())) {
                    ordered.add(draft);
                    available.add(draft.taskId());
                }
            }
            if (ordered.size() == before) {
                throw failure("TEAM_TASK_DEPENDENCY_CYCLE", "team task dependencies contain a cycle");
            }
        }
        return List.copyOf(ordered);
    }

    private static void validateUpdatedDependencies(String taskId, List<String> additions,
            Map<String, TaskSnapshot> tasks) {
        for (String dependency : additions) {
            if (taskId.equals(dependency)) {
                throw failure("TEAM_TASK_DEPENDENCY_CYCLE", "team task cannot depend on itself");
            }
            if (!tasks.containsKey(dependency)) {
                throw failure("TEAM_TASK_DEPENDENCY_NOT_FOUND", "team task dependency does not exist");
            }
            if (dependsOn(dependency, taskId, tasks, new LinkedHashSet<>())) {
                throw failure("TEAM_TASK_DEPENDENCY_CYCLE", "team task dependencies contain a cycle");
            }
        }
    }

    private static boolean dependsOn(String current, String target, Map<String, TaskSnapshot> tasks,
            Set<String> visited) {
        if (!visited.add(current)) {
            return false;
        }
        TaskSnapshot task = tasks.get(current);
        if (task == null) {
            return false;
        }
        return task.dependencies().stream().anyMatch(dependency -> target.equals(dependency)
                || dependsOn(dependency, target, tasks, visited));
    }

    private static void validateAssignee(String assignee, Set<String> memberIds) {
        if (assignee != null && !assignee.isBlank() && !memberIds.contains(assignee)) {
            throw failure("TEAM_MEMBER_NOT_FOUND", "task assignee is not in the Team roster");
        }
    }

    private static List<String> normalizedIds(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String value : values) {
            result.add(safeTaskId(value));
        }
        return List.copyOf(result);
    }

    private static String safeTaskId(String value) {
        String id = required(value, "taskId");
        if (!SAFE_TASK_ID.matcher(id).matches() || ".".equals(id) || "..".equals(id)) {
            throw failure("INVALID_TEAM_TOOL_INPUT", "invalid team task ID");
        }
        return id;
    }

    private static Map<String, Object> taskMap(TaskSnapshot task) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("task_id", task.taskId());
        result.put("title", task.title());
        result.put("content", task.content());
        result.put("status", task.status());
        result.put("assignee", task.assignee());
        result.put("dependencies", task.dependencies());
        result.put("updated_at", task.updatedAtEpochMillis());
        return Map.copyOf(result);
    }

    private static Map<String, Object> coreTaskMap(TaskDraft task) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("task_id", task.taskId());
        result.put("title", task.title());
        result.put("content", task.content());
        result.put("dependencies", task.dependencies());
        return Map.copyOf(result);
    }

    private static Map<String, Object> coreUpdateInput(String taskId, TaskUpdate update, boolean includeAssignee) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("task_id", taskId);
        if (update.title() != null) {
            input.put("title", update.title());
        }
        if (update.content() != null) {
            input.put("content", update.content());
        }
        if (includeAssignee && update.assignee() != null) {
            input.put("assignee", update.assignee());
        }
        if (!update.addBlockedBy().isEmpty()) {
            input.put("add_blocked_by", update.addBlockedBy());
        }
        return Map.copyOf(input);
    }

    private static String configuredTransport(Map<String, Object> member) {
        Map<String, Object> transport = map(member.get("transport"));
        String value = firstText(transport, "type");
        return value.isEmpty() ? firstText(member, "transport_type", "runtime") : value;
    }

    private static String normalizeRole(String role) {
        String value = normalizedMemberRole(role);
        return "team_leader".equals(value) ? "leader" : value;
    }

    private static String normalizedMemberRole(String role) {
        return role == null || role.isBlank() ? "teammate" : role.strip().toLowerCase(java.util.Locale.ROOT);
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

    private static String fallbackText(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(String.valueOf(key), item));
        return Map.copyOf(result);
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value.strip();
    }

    private static void bounded(String value, int maximum, String name) {
        if (value != null && value.length() > maximum) {
            throw failure("INVALID_TEAM_TOOL_INPUT", name + " exceeds the supported size");
        }
    }

    private static TeamToolException failure(String code, String message) {
        return new TeamToolException(code, message);
    }

    /** Idempotent execution-scope lease. */
    public static final class ScopeHandle implements AutoCloseable {
        private final ScopedTeamToolRuntime owner;
        private final ExecutionScope scope;

        private ScopeHandle(ScopedTeamToolRuntime owner, ExecutionScope scope) {
            this.owner = owner;
            this.scope = scope;
        }

        @Override
        public void close() {
            owner.closeScope(scope);
        }
    }

    /** Lifecycle callbacks for one active Team conversation. */
    public interface RunListener {
        default void onMemberStarted(String memberId) {
        }

        default void onTasksAvailable(List<TaskSnapshot> tasks) {
        }

        default void onTaskBoardChanged() {
        }

        default void onMessagesAvailable(String sender, List<String> recipients) {
        }
    }

    /** Idempotent lease retaining Agent Core's Team backend for a complete turn. */
    public static final class RunHandle implements AutoCloseable {
        private final ScopedTeamToolRuntime owner;
        private final RunKey key;
        private final RunLock runLock;
        private final RunListener listener;
        private final AtomicBoolean closed = new AtomicBoolean();

        private RunHandle(ScopedTeamToolRuntime owner, RunKey key, RunLock runLock, RunListener listener) {
            this.owner = owner;
            this.key = key;
            this.runLock = runLock;
            this.listener = listener;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                owner.closeRun(key, runLock, listener);
            }
        }
    }

    private record RunKey(String sessionId, String teamId) {
    }

    private static final class RunLock {
        private final Object monitor = new Object();
        private final AtomicInteger references = new AtomicInteger();
    }

    private static final class ExecutionScope {
        private final String executionSessionId;
        private final RunKey key;
        private final String memberId;
        private final String role;
        private final TeamPermissionScope permissions;
        private final RunLock runLock;
        private final AtomicBoolean closed = new AtomicBoolean();

        private ExecutionScope(String executionSessionId, RunKey key, String memberId,
                String role, TeamPermissionScope permissions, RunLock runLock) {
            this.executionSessionId = executionSessionId;
            this.key = key;
            this.memberId = memberId;
            this.role = role;
            this.permissions = permissions;
            this.runLock = runLock;
        }
    }
}
