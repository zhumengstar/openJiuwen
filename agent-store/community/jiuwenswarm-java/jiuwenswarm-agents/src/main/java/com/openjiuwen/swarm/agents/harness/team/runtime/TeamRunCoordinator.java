/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team.runtime;

import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport.Outcome;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport.Request;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport.TransportEvent;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.MemberSnapshot;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.TaskSnapshot;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.TeamRunSnapshot;
import com.openjiuwen.swarm.common.concurrent.Threads;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns a team run and exactly one active child lifecycle per member.
 *
 * <p>All transports share the same identity-rich event contract. Events pass
 * through a bounded queue, so a slow consumer applies backpressure instead of
 * allowing unbounded memory growth. A remote failure is terminal and is never
 * retried through a local transport.
 */
public final class TeamRunCoordinator implements AutoCloseable {
    public static final int SCHEMA_VERSION = 2;
    public static final int DEFAULT_EVENT_QUEUE_CAPACITY = 64;

    private static final Logger log = LoggerFactory.getLogger(TeamRunCoordinator.class);

    private final TeamRunRepository repository;
    private final int queueCapacity;
    private final Map<RunKey, RunState> runs = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    public TeamRunCoordinator(TeamRunRepository repository) {
        this(repository, DEFAULT_EVENT_QUEUE_CAPACITY);
    }

    public TeamRunCoordinator(TeamRunRepository repository, int queueCapacity) {
        this.repository = Objects.requireNonNull(repository, "repository");
        if (queueCapacity < 1) {
            throw new IllegalArgumentException("queueCapacity must be positive");
        }
        this.queueCapacity = queueCapacity;
    }

    /** Open the single authoritative owner for one team/session run. */
    public void openRun(String sessionId, String tenantId, String teamId, String ownerRequestId,
            TeamPermissionScope parentPermissions, Consumer<TeamEvent> eventConsumer) {
        openRun(sessionId, tenantId, teamId, ownerRequestId, "", parentPermissions, eventConsumer);
    }

    /** Open a run while pinning the shared skill catalog used by all members. */
    public void openRun(String sessionId, String tenantId, String teamId, String ownerRequestId,
            String skillRevision, TeamPermissionScope parentPermissions, Consumer<TeamEvent> eventConsumer) {
        ensureOpen();
        RunKey key = new RunKey(teamId, sessionId);
        RunState state = new RunState(sessionId, tenantId, teamId, ownerRequestId, skillRevision,
                parentPermissions == null ? TeamPermissionScope.denyAll() : parentPermissions,
                Objects.requireNonNull(eventConsumer, "eventConsumer"), queueCapacity);
        repository.get(teamId, sessionId).ifPresent(snapshot -> {
            state.previousMembers.putAll(snapshot.members());
            // A new user turn resumes interrupted work, including failed runs.
            // Completed and explicitly cancelled tasks remain terminal.
            state.tasks.putAll(resumableTasks(snapshot.tasks()));
        });
        if (runs.putIfAbsent(key, state) != null) {
            throw new IllegalStateException("team run is already active");
        }
        state.startPump();
        persist(state, "active");
    }

    /**
     * Invoke one member. Requested permissions are narrowed against the parent
     * before the transport can observe them.
     */
    public CompletableFuture<Outcome> invokeMember(String sessionId, String teamId, String memberId,
            String requestId, String streamId, String parentTaskId, String prompt, String remoteAgentName,
            String remoteContextId, String remoteTaskId, java.util.Set<String> requiredCapabilities,
            TeamPermissionScope requestedPermissions, Map<String, Object> metadata, TeamMemberTransport transport) {
        ensureOpen();
        RunState run = requireRun(teamId, sessionId);
        Objects.requireNonNull(transport, "transport");
        TeamPermissionScope effective = run.parentPermissions.intersect(requestedPermissions);
        MemberState previous = run.members.get(memberId);
        if (previous != null && !previous.complete.get()) {
            throw new IllegalStateException("member already has a lifecycle in this team run");
        }
        String effectiveContextId = defaultText(remoteContextId,
                previous == null ? "" : previous.remoteContextId);
        String effectiveRemoteTaskId = defaultText(remoteTaskId,
                previous == null ? "" : previous.remoteTaskId);
        Request request = new Request(sessionId, run.tenantId, teamId, parentTaskId, memberId, requestId,
                streamId, prompt, remoteAgentName, effectiveContextId, effectiveRemoteTaskId, requiredCapabilities,
                effective, metadata);
        MemberState member = new MemberState(request, transport.type(),
                previous == null ? 0L : previous.sequence.get());
        boolean installed = previous == null
                ? run.members.putIfAbsent(memberId, member) == null
                : run.members.replace(memberId, previous, member);
        if (!installed) {
            throw new IllegalStateException("member already has a lifecycle in this team run");
        }
        emit(run, member, previous == null ? "team.member.started" : "team.member.resumed",
                Map.of("transport", transport.type()));
        persist(run, "active");

        CompletableFuture<Outcome> invocation;
        try {
            invocation = transport.invoke(request, event -> emitTransport(run, member, event));
        } catch (RuntimeException error) {
            invocation = CompletableFuture.failedFuture(error);
        }
        if (invocation == null) {
            invocation = CompletableFuture.failedFuture(
                    new IllegalStateException("member transport returned no lifecycle future"));
        }
        member.invocation = invocation;
        CompletableFuture<Outcome> exposed = new CompletableFuture<>();
        CompletableFuture<Outcome> source = invocation;
        source.whenComplete((outcome, error) -> {
            if (!member.complete.compareAndSet(false, true)) {
                return;
            }
            if (error != null) {
                Throwable cause = unwrap(error);
                if (cause instanceof java.util.concurrent.CancellationException
                        || "cancelled".equals(member.state)) {
                    member.state = "cancelled";
                    emit(run, member, "team.member.cancelled", Map.of());
                    exposed.cancel(false);
                } else {
                    member.state = "failed";
                    member.errorCode = "TRANSPORT_FAILED";
                    Map<String, Object> diagnostic = new LinkedHashMap<>(TeamFailureDiagnostic.describe(cause));
                    diagnostic.put("code", member.errorCode);
                    emit(run, member, "team.member.failed", diagnostic);
                    exposed.completeExceptionally(cause);
                }
            } else if (outcome == null) {
                member.state = "failed";
                member.errorCode = "TRANSPORT_INVALID";
                emit(run, member, "team.member.failed", Map.of("code", member.errorCode));
                exposed.completeExceptionally(
                        new IllegalStateException("member transport completed without an outcome"));
            } else {
                member.state = outcome.state();
                member.remoteTaskId = outcome.remoteTaskId();
                member.errorCode = outcome.errorCode();
                emit(run, member, "team.member." + outcome.state(), terminalPayload(outcome));
                exposed.complete(outcome);
            }
            if (run.open.get()) {
                persist(run, terminalRunState(run));
            }
        });
        exposed.whenComplete((ignored, error) -> {
            if (exposed.isCancelled()) {
                source.cancel(true);
            }
        });
        return exposed;
    }

    /** Create one task-board row and emit the Python-compatible creation event. */
    public TaskSnapshot createTask(String sessionId, String teamId, String taskId, String title,
            String content, String assignee, java.util.List<String> dependencies) {
        ensureOpen();
        RunState run = requireRun(teamId, sessionId);
        String id = requiredText(taskId, "taskId");
        java.util.List<String> normalizedDependencies = dependencies == null
                ? java.util.List.of() : dependencies.stream().map(String::strip).filter(value -> !value.isEmpty())
                        .distinct().toList();
        if (normalizedDependencies.contains(id)) {
            throw new IllegalArgumentException("a task cannot depend on itself");
        }
        for (String dependency : normalizedDependencies) {
            if (!run.tasks.containsKey(dependency)) {
                throw new IllegalArgumentException("task dependency does not exist");
            }
        }
        String status = normalizedDependencies.isEmpty() ? "pending" : "blocked";
        TaskSnapshot task = new TaskSnapshot(id, requiredText(title, "title"), content == null ? "" : content,
                status, defaultText(assignee, ""), normalizedDependencies, System.currentTimeMillis());
        if (run.tasks.putIfAbsent(id, task) != null) {
            throw new IllegalStateException("team task already exists");
        }
        emitTask(run, task, "team.task.created");
        persist(run, "active");
        return task;
    }

    /** Apply a legal task status transition and emit one task-board event. */
    public TaskSnapshot transitionTask(String sessionId, String teamId, String taskId, String status) {
        ensureOpen();
        RunState run = requireRun(teamId, sessionId);
        String nextStatus = requiredText(status, "status");
        java.util.concurrent.atomic.AtomicReference<TaskSnapshot> changed = new java.util.concurrent.atomic.AtomicReference<>();
        run.tasks.compute(requiredText(taskId, "taskId"), (id, current) -> {
            if (current == null) {
                throw new IllegalArgumentException("team task does not exist");
            }
            if (current.status().equals(nextStatus)) {
                changed.set(current);
                return current;
            }
            if (!legalTaskTransition(current.status(), nextStatus)) {
                throw new IllegalStateException("illegal team task transition");
            }
            TaskSnapshot updated = new TaskSnapshot(current.taskId(), current.title(), current.content(), nextStatus,
                    current.assignee(), current.dependencies(), System.currentTimeMillis());
            changed.set(updated);
            return updated;
        });
        TaskSnapshot task = changed.get();
        emitTask(run, task, taskEventType(task.status()));
        persist(run, terminalRunState(run));
        return task;
    }

    /**
     * Update editable task fields while retaining the coordinator as the single
     * task-board owner.
     */
    public TaskSnapshot updateTask(String sessionId, String teamId, String taskId, String title,
            String content, String assignee, java.util.List<String> addDependencies) {
        ensureOpen();
        RunState run = requireRun(teamId, sessionId);
        String id = requiredText(taskId, "taskId");
        java.util.List<String> additions = addDependencies == null ? java.util.List.of()
                : addDependencies.stream().map(String::strip).filter(value -> !value.isEmpty()).distinct().toList();
        if (additions.contains(id)) {
            throw new IllegalArgumentException("a task cannot depend on itself");
        }
        for (String dependency : additions) {
            if (!run.tasks.containsKey(dependency)) {
                throw new IllegalArgumentException("task dependency does not exist");
            }
        }
        java.util.concurrent.atomic.AtomicReference<TaskSnapshot> changed = new java.util.concurrent.atomic.AtomicReference<>();
        run.tasks.compute(id, (ignored, current) -> {
            if (current == null) {
                throw new IllegalArgumentException("team task does not exist");
            }
            if (isTerminalTask(current.status())) {
                throw new IllegalStateException("terminal team task cannot be edited");
            }
            java.util.LinkedHashSet<String> dependencies = new java.util.LinkedHashSet<>(current.dependencies());
            dependencies.addAll(additions);
            String nextStatus = dependencies.isEmpty() || "in_progress".equals(current.status())
                    || "planning".equals(current.status()) || "in_review".equals(current.status())
                    ? current.status() : "blocked";
            TaskSnapshot updated = new TaskSnapshot(current.taskId(),
                    title == null ? current.title() : requiredText(title, "title"),
                    content == null ? current.content() : content,
                    nextStatus, assignee == null ? current.assignee() : assignee.strip(),
                    java.util.List.copyOf(dependencies), System.currentTimeMillis());
            changed.set(updated);
            return updated;
        });
        TaskSnapshot task = changed.get();
        emitTask(run, task, "team.task.updated");
        persist(run, terminalRunState(run));
        return task;
    }

    public boolean cancelMember(String sessionId, String teamId, String memberId) {
        RunState run = requireRun(teamId, sessionId);
        MemberState member = run.members.get(memberId);
        if (member == null || member.complete.get()) {
            return false;
        }
        member.state = "cancelled";
        CompletableFuture<Outcome> invocation = member.invocation;
        boolean cancelled = invocation != null && invocation.cancel(true);
        if (member.complete.compareAndSet(false, true)) {
            emit(run, member, "team.member.cancelled", Map.of());
            persist(run, terminalRunState(run));
        }
        return cancelled;
    }

    /**
     * Publish one authenticated external event through the same ordered,
     * bounded queue used by member events.
     */
    public void publishExternalEvent(String sessionId, String teamId, String requestId,
            Map<String, Object> payload) {
        publishRunEvent(sessionId, teamId, requestId, "team.event", "external", payload);
    }

    /** Publish one authenticated human message through the run's ordered event stream. */
    public void publishTeamMessage(String sessionId, String teamId, String requestId,
            String memberId, Map<String, Object> payload) {
        publishRunEvent(sessionId, teamId, requestId, "team.message", memberId, payload);
    }

    private void publishRunEvent(String sessionId, String teamId, String requestId, String type,
            String fallbackMemberId, Map<String, Object> payload) {
        ensureOpen();
        RunState run = requireRun(teamId, sessionId);
        long sequence = run.externalSequence.incrementAndGet();
        Object rawMemberId = payload == null ? null : payload.get("member_id");
        String memberId = defaultText(rawMemberId == null ? "" : String.valueOf(rawMemberId), fallbackMemberId);
        TeamEvent event = new TeamEvent(type, run.sessionId, run.tenantId, run.teamId,
                run.ownerRequestId, memberId, requestId, requestId, sequence,
                payload == null ? Map.of() : payload);
        try {
            run.events.put(event);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing external team event", error);
        }
    }

    /** Close a run once; subsequent calls are harmless. */
    public boolean closeRun(String sessionId, String teamId) {
        return finishRun(sessionId, teamId, "closed");
    }

    /** Finish a run with an explicit terminal state while draining all active members. */
    public boolean finishRun(String sessionId, String teamId, String state) {
        String terminalState = requiredText(state, "state");
        if (!Set.of("completed", "failed", "cancelled", "idle", "closed").contains(terminalState)) {
            throw new IllegalArgumentException("unsupported Team run terminal state");
        }
        RunKey key = new RunKey(teamId, sessionId);
        RunState run = runs.get(key);
        if (run == null) {
            return false;
        }
        if ("completed".equals(terminalState)
                && run.tasks.values().stream().anyMatch(task -> !isTerminalTask(task.status()))) {
            throw new IllegalStateException("Cannot complete a team with unfinished tasks");
        }
        if ("completed".equals(terminalState) && run.members.values().stream().anyMatch(member ->
                member.complete.get() && Set.of("failed", "rejected", "cancelled").contains(member.state))) {
            throw new IllegalStateException("Cannot complete a team with unsuccessful members");
        }
        if (!runs.remove(key, run)) {
            return false;
        }
        if ("completed".equals(terminalState) || "idle".equals(terminalState)) {
            run.members.values().forEach(member -> {
                // Closing a mailbox listener after successful work is not user cancellation.
                if (member.complete.compareAndSet(false, true)) {
                    member.state = terminalState;
                    if (member.invocation != null) {
                        member.invocation.cancel(true);
                    }
                }
            });
        } else {
            run.members.keySet().forEach(memberId -> cancelDetached(run, memberId));
        }
        run.close();
        persist(run, terminalState);
        return true;
    }

    /** Convert interrupted process-owned work into resumable task-board state. */
    public int recoverAbandonedRuns() {
        int count = 0;
        for (TeamRunSnapshot snapshot : repository.recoverable()) {
            Map<String, MemberSnapshot> members = new LinkedHashMap<>();
            snapshot.members().forEach((id, member) -> members.put(id, new MemberSnapshot(member.memberId(),
                    member.transport(), isTerminal(member.state()) ? member.state() : "stopped", member.requestId(),
                    member.streamId(), member.lastSequence(), member.remoteAgentName(), member.remoteContextId(),
                    member.remoteTaskId(), isTerminal(member.state()) ? member.terminalErrorCode()
                            : "SERVER_RESTARTED")));
            Map<String, TaskSnapshot> tasks = resumableTasks(snapshot.tasks());
            repository.save(new TeamRunSnapshot(SCHEMA_VERSION, snapshot.sessionId(), snapshot.tenantId(),
                    snapshot.teamId(), snapshot.ownerRequestId(), snapshot.skillRevision(), "idle",
                    System.currentTimeMillis(), members, tasks));
            count++;
        }
        return count;
    }

    /** Restore durable non-terminal runs as failed until the caller explicitly reconnects members. */
    public int markAbandonedRunsFailed() {
        int count = 0;
        for (TeamRunSnapshot snapshot : repository.recoverable()) {
            Map<String, MemberSnapshot> members = new LinkedHashMap<>();
            snapshot.members().forEach((id, member) -> members.put(id, new MemberSnapshot(member.memberId(),
                    member.transport(), isTerminal(member.state()) ? member.state() : "failed", member.requestId(),
                    member.streamId(), member.lastSequence(), member.remoteAgentName(), member.remoteContextId(),
                    member.remoteTaskId(), isTerminal(member.state()) ? member.terminalErrorCode()
                            : "SERVER_RESTARTED")));
            repository.save(new TeamRunSnapshot(SCHEMA_VERSION, snapshot.sessionId(), snapshot.tenantId(),
                    snapshot.teamId(), snapshot.ownerRequestId(), snapshot.skillRevision(), "failed",
                    System.currentTimeMillis(), members, abandonedTasks(snapshot.tasks())));
            count++;
        }
        return count;
    }

    public Optional<TeamRunSnapshot> snapshot(String sessionId, String teamId) {
        RunState run = runs.get(new RunKey(teamId, sessionId));
        return run == null ? repository.get(teamId, sessionId) : Optional.of(snapshot(run, terminalRunState(run)));
    }

    /** Whether a snapshot has an active process-owned run rather than only durable state. */
    public boolean isActive(String sessionId, String teamId) {
        return runs.containsKey(new RunKey(teamId, sessionId));
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (RunKey key : java.util.List.copyOf(runs.keySet())) {
            closeRun(key.sessionId, key.teamId);
        }
    }

    private void emitTransport(RunState run, MemberState member, TransportEvent event) {
        Object contextId = event.payload().get("remote_context_id");
        if (contextId != null && !String.valueOf(contextId).isBlank()) {
            member.remoteContextId = String.valueOf(contextId).strip();
        }
        Object taskId = event.payload().get("remote_task_id");
        if (taskId != null && !String.valueOf(taskId).isBlank()) {
            member.remoteTaskId = String.valueOf(taskId).strip();
        }
        emit(run, member, event.type(), event.payload());
    }

    private void emit(RunState run, MemberState member, String type, Map<String, Object> payload) {
        long sequence = member.sequence.incrementAndGet();
        TeamEvent event = new TeamEvent(type, run.sessionId, run.tenantId, run.teamId,
                member.request.parentTaskId(), member.request.memberId(), member.request.requestId(),
                member.request.streamId(), sequence, payload);
        try {
            run.events.put(event);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while applying team-event backpressure", error);
        }
    }

    private void cancelDetached(RunState run, String memberId) {
        MemberState member = run.members.get(memberId);
        if (member == null || member.complete.get()) {
            return;
        }
        member.state = "cancelled";
        if (member.invocation != null) {
            member.invocation.cancel(true);
        }
        if (member.complete.compareAndSet(false, true)) {
            emit(run, member, "team.member.cancelled", Map.of());
        }
    }

    private void persist(RunState run, String state) {
        repository.save(snapshot(run, state));
    }

    private TeamRunSnapshot snapshot(RunState run, String state) {
        Map<String, MemberSnapshot> members = new LinkedHashMap<>(run.previousMembers);
        run.members.forEach((id, member) -> members.put(id, new MemberSnapshot(id, member.transport, member.state,
                member.request.requestId(), member.request.streamId(), member.sequence.get(),
                member.request.remoteAgentName(), member.remoteContextId, member.remoteTaskId,
                member.errorCode)));
        return new TeamRunSnapshot(SCHEMA_VERSION, run.sessionId, run.tenantId, run.teamId,
                run.ownerRequestId, run.skillRevision, state, System.currentTimeMillis(), members,
                new LinkedHashMap<>(run.tasks));
    }

    private void emitTask(RunState run, TaskSnapshot task, String type) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", type);
        payload.put("team_id", run.teamId);
        payload.put("task_id", task.taskId());
        payload.put("title", task.title());
        payload.put("content", task.content());
        payload.put("status", "failed".equals(task.status()) ? "blocked" : task.status());
        payload.put("execution_status", task.status());
        payload.put("assignee", task.assignee());
        payload.put("member_id", task.assignee());
        payload.put("dependencies", task.dependencies());
        payload.put("updated_at", task.updatedAtEpochMillis());
        long sequence = run.externalSequence.incrementAndGet();
        TeamEvent event = new TeamEvent("team.task", run.sessionId, run.tenantId, run.teamId,
                run.ownerRequestId, defaultText(task.assignee(), "team_leader"), run.ownerRequestId,
                run.ownerRequestId, sequence, payload);
        try {
            run.events.put(event);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing team task event", error);
        }
    }

    private static boolean legalTaskTransition(String current, String next) {
        return switch (current) {
            case "pending" -> Set.of("planning", "in_progress", "blocked", "cancelled").contains(next);
            case "blocked" -> Set.of("pending", "cancelled").contains(next);
            case "planning" -> Set.of("pending", "in_progress", "cancelled").contains(next);
            case "in_progress" -> Set.of("in_review", "completed", "cancelled", "failed").contains(next);
            case "in_review" -> Set.of("in_progress", "completed", "cancelled", "failed").contains(next);
            case "failed" -> Set.of("pending", "cancelled").contains(next);
            default -> false;
        };
    }

    private static String taskEventType(String status) {
        return switch (status) {
            case "in_progress" -> "team.task.started";
            case "in_review" -> "team.task.submitted_for_review";
            case "completed" -> "team.task.completed";
            case "cancelled" -> "team.task.cancelled";
            case "pending" -> "team.task.unblocked";
            default -> "team.task.updated";
        };
    }

    private static Map<String, TaskSnapshot> abandonedTasks(Map<String, TaskSnapshot> tasks) {
        Map<String, TaskSnapshot> result = new LinkedHashMap<>();
        tasks.forEach((id, task) -> result.put(id, isTerminalTask(task.status()) ? task
                : new TaskSnapshot(task.taskId(), task.title(), task.content(), "cancelled", task.assignee(),
                        task.dependencies(), System.currentTimeMillis())));
        return result;
    }

    private static Map<String, TaskSnapshot> resumableTasks(Map<String, TaskSnapshot> tasks) {
        Map<String, TaskSnapshot> result = new LinkedHashMap<>();
        tasks.forEach((id, task) -> {
            String status = switch (task.status()) {
                case "planning", "in_progress", "in_review", "failed" -> "pending";
                default -> task.status();
            };
            result.put(id, status.equals(task.status()) ? task
                    : new TaskSnapshot(task.taskId(), task.title(), task.content(), status,
                            task.assignee(), task.dependencies(), System.currentTimeMillis()));
        });
        return result;
    }

    private static boolean isTerminalTask(String status) {
        return Set.of("completed", "cancelled").contains(status);
    }

    private static String terminalRunState(RunState run) {
        if (run.members.isEmpty() || run.members.values().stream().anyMatch(member -> !isTerminal(member.state))) {
            return "active";
        }
        if (run.members.values().stream().anyMatch(member -> "failed".equals(member.state)
                || "rejected".equals(member.state))) {
            return "failed";
        }
        if (run.tasks.values().stream().anyMatch(task -> !isTerminalTask(task.status()))) {
            return "active";
        }
        return run.members.values().stream().anyMatch(member -> "cancelled".equals(member.state))
                ? "cancelled" : "completed";
    }

    private static boolean isTerminal(String state) {
        return java.util.Set.of("completed", "failed", "cancelled", "rejected").contains(state);
    }

    private static Map<String, Object> terminalPayload(Outcome outcome) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("result", outcome.result());
        result.put("remote_task_id", outcome.remoteTaskId());
        if (!outcome.errorCode().isEmpty()) {
            result.put("code", outcome.errorCode());
        }
        if (!outcome.errorMessage().isEmpty()) {
            result.put("error", TeamFailureDiagnostic.message(outcome.errorMessage()));
        }
        return result;
    }

    private RunState requireRun(String teamId, String sessionId) {
        RunState run = runs.get(new RunKey(teamId, sessionId));
        if (run == null) {
            throw new IllegalStateException("team run is not active");
        }
        return run;
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("team coordinator is closed");
        }
    }

    private static Throwable unwrap(Throwable error) {
        if ((error instanceof java.util.concurrent.CompletionException
                || error instanceof java.util.concurrent.ExecutionException) && error.getCause() != null) {
            return error.getCause();
        }
        return error;
    }

    private static String defaultText(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static String requiredText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value.strip();
    }

    /** Event contract consumed by history and WebUI adapters. */
    public record TeamEvent(String type, String sessionId, String tenantId, String teamId, String parentTaskId,
            String memberId, String requestId, String streamId, long sequence, Map<String, Object> payload) {
        public TeamEvent {
            payload = payload == null || payload.isEmpty()
                    ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(payload));
        }
    }

    private record RunKey(String teamId, String sessionId) {
    }

    private static final class MemberState {
        private final Request request;
        private final String transport;
        private final AtomicLong sequence = new AtomicLong();
        private final AtomicBoolean complete = new AtomicBoolean();
        private volatile String state = "active";
        private volatile String remoteContextId;
        private volatile String remoteTaskId = "";
        private volatile String errorCode = "";
        private volatile CompletableFuture<Outcome> invocation;

        private MemberState(Request request, String transport, long initialSequence) {
            this.request = request;
            this.transport = transport;
            this.remoteContextId = request.remoteContextId();
            this.remoteTaskId = request.remoteTaskId();
            this.sequence.set(initialSequence);
        }
    }

    private static final class RunState {
        private final String sessionId;
        private final String tenantId;
        private final String teamId;
        private final String ownerRequestId;
        private final String skillRevision;
        private final TeamPermissionScope parentPermissions;
        private final Consumer<TeamEvent> consumer;
        private final ArrayBlockingQueue<TeamEvent> events;
        private final Map<String, MemberState> members = new ConcurrentHashMap<>();
        private final Map<String, MemberSnapshot> previousMembers = new LinkedHashMap<>();
        private final Map<String, TaskSnapshot> tasks = new ConcurrentHashMap<>();
        private final AtomicLong externalSequence = new AtomicLong();
        private final AtomicBoolean open = new AtomicBoolean(true);
        private volatile Thread pump;

        private RunState(String sessionId, String tenantId, String teamId, String ownerRequestId,
                String skillRevision,
                TeamPermissionScope parentPermissions, Consumer<TeamEvent> consumer, int capacity) {
            this.sessionId = sessionId;
            this.tenantId = tenantId;
            this.teamId = teamId;
            this.ownerRequestId = ownerRequestId;
            this.skillRevision = skillRevision == null ? "" : skillRevision;
            this.parentPermissions = parentPermissions;
            this.consumer = consumer;
            events = new ArrayBlockingQueue<>(capacity);
        }

        private void startPump() {
            pump = Threads.startDaemon("team-events-" + teamId, () -> {
                while (open.get() || !events.isEmpty()) {
                    try {
                        TeamEvent event = events.poll(100, TimeUnit.MILLISECONDS);
                        if (event != null) {
                            try {
                                consumer.accept(event);
                            } catch (RuntimeException error) {
                                if (Thread.currentThread().isInterrupted()) {
                                    log.debug("Team event consumer interrupted for team={} eventType={}",
                                            teamId, event.type(), error);
                                } else {
                                    log.error("Team event consumer failed for team={} eventType={}",
                                            teamId, event.type(), error);
                                }
                            }
                        }
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            });
        }

        private void close() {
            open.set(false);
            Thread worker = pump;
            if (worker != null) {
                boolean interrupted = false;
                try {
                    worker.join(TimeUnit.SECONDS.toMillis(2));
                } catch (InterruptedException error) {
                    interrupted = true;
                }
                if (worker.isAlive()) {
                    worker.interrupt();
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
