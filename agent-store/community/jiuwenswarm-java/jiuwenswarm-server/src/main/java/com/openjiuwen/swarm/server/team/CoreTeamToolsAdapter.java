/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import com.openjiuwen.agentteams.messager.InProcessMessager;
import com.openjiuwen.agentteams.messager.MessagerTransportConfig;
import com.openjiuwen.agentteams.schema.team.TeamMemberSpec;
import com.openjiuwen.agentteams.schema.team.TeamRole;
import com.openjiuwen.agentteams.tools.TeamBackend;
import com.openjiuwen.agentteams.tools.TeamMessage;
import com.openjiuwen.agentteams.tools.TeamMessageManager;
import com.openjiuwen.agentteams.tools.TeamTaskManager;
import com.openjiuwen.agentteams.tools.TeamTools;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.harness.tools.ToolOutput;
import com.openjiuwen.swarm.agents.harness.team.TeamModeResolver;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TeamToolException;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.TaskSnapshot;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Session-isolated adapter from Swarm Team state to Agent Core Team tools. */
final class CoreTeamToolsAdapter implements AutoCloseable {
    private static final Object CORE_STATE_MONITOR = new Object();
    private static final long LIFECYCLE_TIMEOUT_SECONDS = 10L;

    private final Map<RunKey, BackendHandle> backends = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object lifecycleMonitor = new Object();
    private final String namespace = UUID.randomUUID().toString().substring(0, 8);
    private volatile AutoLaunchListener autoLaunchListener = (sessionId, teamId, memberId) -> { };

    void setAutoLaunchListener(AutoLaunchListener listener) {
        autoLaunchListener = listener == null ? (sessionId, teamId, memberId) -> { } : listener;
    }

    Map<String, Object> invoke(String sessionId, TeamEntityStore.TeamEntity entity,
            String toolName, Map<String, Object> inputs) {
        synchronized (lifecycleMonitor) {
            ensureOpen();
            RunKey key = new RunKey(sessionId, entity.teamName());
            BackendHandle handle = backends.computeIfAbsent(key, ignored -> createHandle(key, entity));
            synchronized (CORE_STATE_MONITOR) {
                handle.backend.setTeamSessionId(key.sessionId);
                synchronize(handle.backend, entity);
                Tool tool = coreTools(handle.backend, entity).stream()
                        .filter(candidate -> toolName.equals(candidate.getCard().getName()))
                        .findFirst()
                        .orElseThrow(() -> failure("TEAM_TOOL_UNAVAILABLE", "Agent Core Team tool is unavailable"));
                return invokeTool(tool, inputs == null ? Map.of() : inputs);
            }
        }
    }

    void synchronize(String sessionId, TeamEntityStore.TeamEntity entity) {
        synchronized (lifecycleMonitor) {
            if (closed.get()) {
                return;
            }
            RunKey key = new RunKey(sessionId, entity.teamName());
            BackendHandle handle = backends.computeIfAbsent(key, ignored -> createHandle(key, entity));
            synchronized (CORE_STATE_MONITOR) {
                handle.backend.setTeamSessionId(key.sessionId);
                synchronize(handle.backend, entity);
            }
        }
    }

    void release(String sessionId, String teamId) {
        synchronized (lifecycleMonitor) {
            BackendHandle handle = backends.remove(new RunKey(sessionId, teamId));
            if (handle != null) {
                synchronized (CORE_STATE_MONITOR) {
                    handle.close();
                }
            }
        }
    }

    List<MailboxMessage> drainMailbox(String sessionId, TeamEntityStore.TeamEntity entity, String memberId) {
        synchronized (lifecycleMonitor) {
            ensureOpen();
            RunKey key = new RunKey(sessionId, entity.teamName());
            BackendHandle handle = backends.computeIfAbsent(key, ignored -> createHandle(key, entity));
            synchronized (CORE_STATE_MONITOR) {
                handle.backend.setTeamSessionId(key.sessionId);
                synchronize(handle.backend, entity);
                TeamMessageManager messages = new TeamMessageManager(handle.backend.getTeamName(), memberId,
                        handle.backend.getDb(), handle.backend.getMessager(), key.sessionId);
                List<TeamMessage> unread = new ArrayList<>();
                unread.addAll(messages.getMessages(memberId, true));
                unread.addAll(messages.getBroadcastMessages(true));
                unread.sort(java.util.Comparator.comparingLong(TeamMessage::getTimestamp));
                List<MailboxMessage> result = unread.stream().map(message -> new MailboxMessage(
                        message.getMessageId(), message.getFromMemberName(), message.getContent(),
                        message.isBroadcast(), message.getTimestamp())).toList();
                unread.forEach(message -> messages.markMessageRead(message.getMessageId(), memberId));
                return result;
            }
        }
    }

    Map<String, Object> sendMessage(String sessionId, TeamEntityStore.TeamEntity entity,
            String sender, List<String> recipients, String content, boolean broadcast) {
        synchronized (lifecycleMonitor) {
            ensureOpen();
            RunKey key = new RunKey(sessionId, entity.teamName());
            BackendHandle handle = backends.computeIfAbsent(key, ignored -> createHandle(key, entity));
            synchronized (CORE_STATE_MONITOR) {
                handle.backend.setTeamSessionId(key.sessionId);
                synchronize(handle.backend, entity);
                List<String> started = handle.backend.startupAllUnstarted();
                TeamMessageManager messages = new TeamMessageManager(handle.backend.getTeamName(), sender,
                        handle.backend.getDb(), handle.backend.getMessager(), key.sessionId);
                List<String> messageIds = new ArrayList<>();
                if (broadcast) {
                    messageIds.add(messages.broadcastMessage(content, sender).join());
                } else {
                    for (String recipient : recipients) {
                        messageIds.add(messages.sendMessage(content, recipient, sender).join());
                    }
                }
                if (messageIds.stream().anyMatch(id -> id == null || id.isBlank())) {
                    throw failure("TEAM_CORE_TOOL_REJECTED", "Agent Core Team message was rejected");
                }
                return Map.of("from", sender, "recipients", List.copyOf(recipients),
                        "message_ids", List.copyOf(messageIds), "started_members", List.copyOf(started),
                        "type", broadcast ? "broadcast" : recipients.size() == 1 ? "message" : "multicast");
            }
        }
    }

    boolean claimTask(String sessionId, TeamEntityStore.TeamEntity entity, String memberId, String taskId) {
        return changeTask(sessionId, entity, memberId, taskId, true);
    }

    boolean startMember(String sessionId, TeamEntityStore.TeamEntity entity, String memberId) {
        synchronized (lifecycleMonitor) {
            ensureOpen();
            RunKey key = new RunKey(sessionId, entity.teamName());
            BackendHandle handle = backends.computeIfAbsent(key, ignored -> createHandle(key, entity));
            synchronized (CORE_STATE_MONITOR) {
                var member = handle.backend.getMember(memberId);
                if (member == null || member.getStatus() == com.openjiuwen.agentteams.schema.status.MemberStatus.READY
                        || member.getStatus() == com.openjiuwen.agentteams.schema.status.MemberStatus.BUSY) {
                    return member != null;
                }
                return handle.backend.startupMember(memberId,
                        started -> autoLaunchListener.onAutoLaunch(key.sessionId, key.teamId, started)).join();
            }
        }
    }

    boolean completeTask(String sessionId, TeamEntityStore.TeamEntity entity, String memberId, String taskId) {
        return changeTask(sessionId, entity, memberId, taskId, false);
    }

    boolean reassignTask(String sessionId, TeamEntityStore.TeamEntity entity, String taskId, String assignee) {
        synchronized (lifecycleMonitor) {
            ensureOpen();
            RunKey key = new RunKey(sessionId, entity.teamName());
            BackendHandle handle = backends.computeIfAbsent(key, ignored -> createHandle(key, entity));
            synchronized (CORE_STATE_MONITOR) {
                TeamTaskManager tasks = handle.backend.getTaskManager();
                var existing = tasks.get(taskId).orElse(null);
                if (existing == null) {
                    return false;
                }
                if (assignee.equals(existing.getAssignee())) {
                    return true;
                }
                if (existing.getAssignee() != null && !existing.getAssignee().isBlank()
                        && !tasks.resetResult(taskId).join().isOk()) {
                    if (!"blocked".equals(existing.getStatus())) {
                        return false;
                    }
                    var record = handle.backend.getDb().task
                            .getTeamTasks(handle.backend.getTeamName(), null).stream()
                            .filter(task -> taskId.equals(task.getTaskId())).findFirst().orElse(null);
                    if (record == null) {
                        return false;
                    }
                    record.setAssignee(null);
                }
                return tasks.assignResult(taskId, assignee).join().isOk();
            }
        }
    }

    void synchronizeTasks(String sessionId, TeamEntityStore.TeamEntity entity,
            Map<String, TaskSnapshot> projectedTasks) {
        synchronized (lifecycleMonitor) {
            ensureOpen();
            RunKey key = new RunKey(sessionId, entity.teamName());
            BackendHandle handle = backends.computeIfAbsent(key, ignored -> createHandle(key, entity));
            synchronized (CORE_STATE_MONITOR) {
                Set<String> known = handle.backend.getTaskManager().list().stream()
                        .map(com.openjiuwen.agentteams.tools.TeamTask::getTaskId)
                        .collect(java.util.stream.Collectors.toSet());
                List<TaskSnapshot> pending = new ArrayList<>(projectedTasks.values());
                List<TaskSnapshot> dependencyOrder = new ArrayList<>();
                int previousSize = -1;
                while (!pending.isEmpty() && pending.size() != previousSize) {
                    previousSize = pending.size();
                    var iterator = pending.iterator();
                    while (iterator.hasNext()) {
                        TaskSnapshot task = iterator.next();
                        if (!known.containsAll(task.dependencies())) {
                            continue;
                        }
                        if (!known.contains(task.taskId())) {
                            handle.backend.getTaskManager().add(task.title(), task.content(), task.taskId(),
                                    task.dependencies(), null).join();
                            known.add(task.taskId());
                        }
                        dependencyOrder.add(task);
                        iterator.remove();
                    }
                }
                if (!pending.isEmpty()) {
                    throw failure("TEAM_CORE_TASK_SYNC_FAILED", "Unable to synchronize Team task dependencies");
                }
                restoreTaskStates(handle, key, entity, dependencyOrder);
            }
        }
    }

    private static void restoreTaskStates(BackendHandle handle, RunKey key,
            TeamEntityStore.TeamEntity entity, List<TaskSnapshot> tasks) {
        String leader = leaderMemberId(entity);
        for (TaskSnapshot projected : tasks) {
            var current = handle.backend.getTaskManager().get(projected.taskId()).orElse(null);
            if (current == null || projected.status().equals(current.getStatus())) {
                continue;
            }
            if ("completed".equals(projected.status())) {
                String memberId = text(projected.assignee(), leader);
                TeamTaskManager memberTasks = new TeamTaskManager(handle.backend.getTeamName(), memberId,
                        handle.backend.getDb(), handle.backend.getMessager(), key.sessionId);
                if (!"in_progress".equals(current.getStatus())
                        && !memberTasks.claimResult(projected.taskId()).join().isOk()) {
                    throw failure("TEAM_CORE_TASK_SYNC_FAILED", "Unable to restore completed Team task");
                }
                if (!memberTasks.completeResult(projected.taskId()).join().isOk()) {
                    throw failure("TEAM_CORE_TASK_SYNC_FAILED", "Unable to restore completed Team task");
                }
            } else if ("cancelled".equals(projected.status())) {
                if (handle.backend.getTaskManager().cancel(projected.taskId()).join() == null) {
                    throw failure("TEAM_CORE_TASK_SYNC_FAILED", "Unable to restore cancelled Team task");
                }
            }
        }
    }

    private boolean changeTask(String sessionId, TeamEntityStore.TeamEntity entity, String memberId,
            String taskId, boolean claim) {
        synchronized (lifecycleMonitor) {
            ensureOpen();
            RunKey key = new RunKey(sessionId, entity.teamName());
            BackendHandle handle = backends.computeIfAbsent(key, ignored -> createHandle(key, entity));
            synchronized (CORE_STATE_MONITOR) {
                handle.backend.setTeamSessionId(key.sessionId);
                TeamTaskManager tasks = new TeamTaskManager(handle.backend.getTeamName(), memberId,
                        handle.backend.getDb(), handle.backend.getMessager(), key.sessionId);
                return (claim ? tasks.claimResult(taskId) : tasks.completeResult(taskId)).join().isOk();
            }
        }
    }

    int activeBackendCount() {
        return backends.size();
    }

    @Override
    public void close() {
        synchronized (lifecycleMonitor) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            synchronized (CORE_STATE_MONITOR) {
                backends.values().forEach(BackendHandle::close);
                backends.clear();
            }
        }
    }

    private BackendHandle createHandle(RunKey key, TeamEntityStore.TeamEntity entity) {
        String leader = leaderMemberId(entity);
        String internalTeamName = internalTeamName(key, namespace);
        InProcessMessager messager = new InProcessMessager(MessagerTransportConfig.builder()
                .teamName(internalTeamName).nodeId(internalTeamName + ":" + leader).build());
        messager.start().orTimeout(LIFECYCLE_TIMEOUT_SECONDS, TimeUnit.SECONDS).join();
        TeamBackend backend = new TeamBackend(internalTeamName, leader, true, messager, key.sessionId);
        backend.setTeammateMode(text(entity.templateSnapshot().get("teammate_mode"), "build_mode"));
        backend.setOnAutoLaunch((memberId, ignored) ->
                autoLaunchListener.onAutoLaunch(key.sessionId, key.teamId, memberId));
        synchronize(backend, entity);
        return new BackendHandle(backend, messager);
    }

    private static List<Tool> coreTools(TeamBackend backend, TeamEntityStore.TeamEntity entity) {
        String teammateMode = text(entity.templateSnapshot().get("teammate_mode"), "build_mode");
        Set<String> exclusions = "predefined".equals(TeamModeResolver.resolve(entity.templateSnapshot()))
                ? Set.of("spawn_member") : Set.of();
        return TeamTools.createTeamTools("leader", backend, teammateMode, exclusions);
    }

    private static void synchronize(TeamBackend backend, TeamEntityStore.TeamEntity entity) {
        List<TeamMemberSpec> members = new ArrayList<>();
        Map<String, Map<String, Object>> roster = roster(entity);
        roster.forEach((memberName, config) -> members.add(TeamMemberSpec.builder()
                .name(memberName)
                .description(firstText(config, "description", "desc"))
                .role(role(firstText(config, "role", "role_type")))
                .modelName(firstText(config, "model_name", "model"))
                .build()));
        backend.syncMembers(members);
    }

    private static Map<String, Object> invokeTool(Tool tool, Map<String, Object> inputs) {
        Object result;
        try {
            result = tool.invoke(inputs, Map.of());
        } catch (CompletionException error) {
            throw failure("TEAM_CORE_TOOL_FAILED", "Agent Core Team tool failed", error);
        } catch (RuntimeException error) {
            throw failure("TEAM_CORE_TOOL_FAILED", "Agent Core Team tool failed", error);
        } catch (Exception error) {
            // Agent Core's Tool SPI declares checked Exception even though TeamTools currently do not emit one.
            throw failure("TEAM_CORE_TOOL_FAILED", "Agent Core Team tool failed", error);
        }
        if (!(result instanceof ToolOutput output)) {
            throw failure("TEAM_CORE_TOOL_FAILED", "Agent Core Team tool returned an invalid result");
        }
        if (!output.isSuccess()) {
            throw failure("TEAM_CORE_TOOL_REJECTED", "Agent Core Team tool rejected the operation");
        }
        if (!(output.getData() instanceof Map<?, ?> raw)) {
            return Map.of();
        }
        Map<String, Object> data = new LinkedHashMap<>();
        raw.forEach((key, value) -> data.put(String.valueOf(key), value));
        return Map.copyOf(data);
    }

    private static Map<String, Map<String, Object>> roster(TeamEntityStore.TeamEntity entity) {
        Map<String, Map<String, Object>> roster = new LinkedHashMap<>(entity.members());
        Map<String, Object> leader = map(entity.templateSnapshot().get("leader"));
        String leaderId = leaderMemberId(entity);
        Map<String, Object> leaderConfig = new LinkedHashMap<>(roster.getOrDefault(leaderId, leader));
        leaderConfig.put("role", "leader");
        roster.put(leaderId, Map.copyOf(leaderConfig));
        return Map.copyOf(roster);
    }

    private static String leaderMemberId(TeamEntityStore.TeamEntity entity) {
        String value = firstText(map(entity.templateSnapshot().get("leader")),
                "member_name", "member_id", "name");
        return value.isEmpty() ? "team_leader" : value;
    }

    private static TeamRole role(String value) {
        return switch (value) {
            case "leader", "team_leader" -> TeamRole.LEADER;
            case "human", "human_agent" -> TeamRole.HUMAN_AGENT;
            case "user" -> TeamRole.USER;
            default -> TeamRole.MEMBER;
        };
    }

    private static String internalTeamName(RunKey key, String namespace) {
        UUID suffix = UUID.nameUUIDFromBytes((key.teamId + "\u0000" + key.sessionId)
                .getBytes(StandardCharsets.UTF_8));
        return key.teamId + "__" + namespace + "_" + suffix.toString().substring(0, 12);
    }

    private static String firstText(Map<String, Object> values, String... keys) {
        for (String key : keys) {
            String value = text(values.get(key), "");
            if (!value.isEmpty()) {
                return value;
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

    private static String text(Object value, String fallback) {
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value).strip();
    }

    private static TeamToolException failure(String code, String message) {
        return new TeamToolException(code, message);
    }

    private static TeamToolException failure(String code, String message, Throwable cause) {
        TeamToolException error = failure(code, message);
        error.initCause(cause);
        return error;
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw failure("TEAM_RUNTIME_CLOSED", "Team tool runtime is closed");
        }
    }

    private record RunKey(String sessionId, String teamId) {
    }

    record MailboxMessage(String messageId, String sender, String content, boolean broadcast, long timestamp) {
    }

    @FunctionalInterface
    interface AutoLaunchListener {
        void onAutoLaunch(String sessionId, String teamId, String memberId);
    }

    private static final class BackendHandle {
        private final TeamBackend backend;
        private final InProcessMessager messager;

        private BackendHandle(TeamBackend backend, InProcessMessager messager) {
            this.backend = backend;
            this.messager = messager;
        }

        private void close() {
            backend.getDb().team.deleteTeam(backend.getTeamName());
            messager.stop().orTimeout(LIFECYCLE_TIMEOUT_SECONDS, TimeUnit.SECONDS).join();
        }
    }
}
