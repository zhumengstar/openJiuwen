/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import com.openjiuwen.swarm.agents.harness.team.TeamKvCacheHooks;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport;
import com.openjiuwen.swarm.agents.harness.team.TeamModeResolver;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamPermissionScope;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunCoordinator;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunCoordinator.TeamEvent;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.TeamRunSnapshot;
import com.openjiuwen.swarm.server.team.TeamExecutionPlanner.ExecutionPlan;
import com.openjiuwen.swarm.server.team.TeamExecutionPlanner.MemberTask;
import com.openjiuwen.swarm.common.SensitiveDataFilter;
import com.openjiuwen.swarm.common.session.HistoryRecord;
import com.openjiuwen.swarm.common.session.SessionMetadata;
import com.openjiuwen.swarm.common.session.SessionStore;
import com.openjiuwen.swarm.server.runtime.skill.SkillManager;
import com.openjiuwen.swarm.common.Paths;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** Executes one Team chat turn through the transport-neutral {@link TeamRunCoordinator}. */
public final class TeamConversationService implements AutoCloseable {
    private final TeamEntityStore entities;
    private final TeamRunCoordinator coordinator;
    private final SessionStore sessions;
    private final SkillManager skills;
    private final TeamMemberTransport localTransport;
    private final TeamMemberTransport remoteTransport;
    private final TeamExecutionPlanner planner;
    private final ScopedTeamToolRuntime teamTools;
    private final Map<String, ActiveTeamTurn> active = new ConcurrentHashMap<>();

    public TeamConversationService(TeamEntityStore entities, TeamRunCoordinator coordinator,
            SessionStore sessions, SkillManager skills, TeamMemberTransport localTransport,
            TeamMemberTransport remoteTransport) {
        this(entities, coordinator, sessions, skills, localTransport, remoteTransport,
                new RosterTeamExecutionPlanner(), null);
    }

    /** Complete constructor allowing deployments and tests to replace the bounded planner. */
    public TeamConversationService(TeamEntityStore entities, TeamRunCoordinator coordinator,
            SessionStore sessions, SkillManager skills, TeamMemberTransport localTransport,
            TeamMemberTransport remoteTransport, TeamExecutionPlanner planner) {
        this(entities, coordinator, sessions, skills, localTransport, remoteTransport, planner, null);
    }

    /** Complete constructor with the Team tool execution bridge used in production. */
    public TeamConversationService(TeamEntityStore entities, TeamRunCoordinator coordinator,
            SessionStore sessions, SkillManager skills, TeamMemberTransport localTransport,
            TeamMemberTransport remoteTransport, TeamExecutionPlanner planner,
            ScopedTeamToolRuntime teamTools) {
        this.entities = Objects.requireNonNull(entities, "entities");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.skills = Objects.requireNonNull(skills, "skills");
        this.localTransport = localTransport;
        this.remoteTransport = remoteTransport;
        this.planner = Objects.requireNonNull(planner, "planner");
        this.teamTools = teamTools;
    }

    /** Start exactly one team turn for a session and stream protocol-ready payloads. */
    public CompletableFuture<TeamMemberTransport.Outcome> chat(SessionMetadata session, String requestId,
            String channelId, String prompt, Consumer<Map<String, Object>> events) {
        return chat(session, requestId, channelId, prompt, Map.of(), events);
    }

    /** Start a planned multi-member turn; all selected members begin before result aggregation. */
    public CompletableFuture<TeamMemberTransport.Outcome> chat(SessionMetadata session, String requestId,
            String channelId, String prompt, Map<String, Object> options,
            Consumer<Map<String, Object>> events) {
        Objects.requireNonNull(session, "session");
        String teamName = required(session.teamName(), "session is not bound to a team");
        TeamEntityStore.TeamEntity entity = entities.get(teamName);
        if (entity == null) {
            return CompletableFuture.failedFuture(new TeamConversationException(
                    "TEAM_NOT_FOUND", "bound team entity is missing"));
        }
        ExecutionPlan plan = planner.plan(entity, requestId, prompt, options == null ? Map.of() : options);
        ensureUniqueAssignees(plan);
        String revision = skills.catalogRevision();
        ActiveTeamTurn turn = new ActiveTeamTurn(session, entity, teamName, requestId, channelId,
                events, plan, revision);
        if (active.putIfAbsent(session.sessionId(), turn) != null) {
            return CompletableFuture.failedFuture(new TeamConversationException(
                    "SESSION_BUSY", "session already has an active team turn"));
        }
        AtomicInteger historyOrdinal = new AtomicInteger();
        Consumer<TeamEvent> eventConsumer = event -> publish(turn, channelId, event, historyOrdinal);
        try {
            Optional<TeamRunSnapshot> previous = coordinator.snapshot(session.sessionId(), teamName);
            turn.previousSnapshot = previous.orElse(null);
            coordinator.openRun(session.sessionId(), tenant(session), teamName, requestId, revision,
                    permissions(entity.templateSnapshot().get("permissions")), eventConsumer);
            plan.tasks().stream().filter(MemberTask::taskBoardVisible)
                    .forEach(task -> coordinator.createTask(session.sessionId(), teamName, task.taskId(),
                            task.title(), task.content(), task.memberId(), task.dependencies()));
            if (teamTools != null) {
                turn.runHandle = teamTools.bindRun(session.sessionId(), teamName, lifecycleListener(turn));
            }
            Map<String, CompletableFuture<TeamMemberTransport.Outcome>> byTask = new LinkedHashMap<>();
            plan.tasks().stream().filter(MemberTask::taskBoardVisible)
                    .forEach(task -> turn.scheduledTaskIds.add(task.taskId()));
            for (MemberTask task : plan.tasks()) {
                List<CompletableFuture<TeamMemberTransport.Outcome>> dependencies = task.dependencies().stream()
                        .map(byTask::get).toList();
                CompletableFuture<TeamMemberTransport.Outcome> invocation = queueMemberTask(turn, task, dependencies);
                byTask.put(task.taskId(), invocation);
            }
            List<CompletableFuture<TeamMemberTransport.Outcome>> invocations = List.copyOf(byTask.values());
            scheduleAvailableTasks(turn);
            CompletableFuture<TeamMemberTransport.Outcome> delivered = completeTurn(turn, invocations);
            delivered.whenComplete((outcome, error) -> {
                if (delivered.isCancelled()) {
                    cancel(turn.sessionId);
                }
                finish(turn, turn.cancelled.get() || delivered.isCancelled() ? "cancelled"
                        : error != null || outcome == null || !"completed".equals(outcome.state())
                                ? "failed" : "completed");
            });
            return delivered;
        } catch (RuntimeException error) {
            finish(turn, "failed");
            return CompletableFuture.failedFuture(error);
        }
    }

    /** Submit one real-time human member response to a waiting human task. */
    public boolean submitHumanMessage(String sessionId, String channelId, String requestId,
            String sender, String targetMemberId, String body, boolean broadcast) {
        ActiveTeamTurn turn = active.get(sessionId);
        if (turn == null || turn.closed.get()) {
            return false;
        }
        String target = resolveHumanTarget(turn, targetMemberId);
        CompletableFuture<TeamMemberTransport.Outcome> future = turn.humanInvocations.get(target);
        if (future == null || future.isDone()) {
            return false;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", broadcast ? "team.message.broadcast" : "team.message.direct");
        payload.put("channel_id", defaultText(channelId, "web"));
        payload.put("sender", defaultText(sender, "human"));
        payload.put("member_id", target);
        payload.put("target_member_id", target);
        payload.put("content", required(body, "human message body is required"));
        payload.put("broadcast", broadcast);
        coordinator.publishTeamMessage(sessionId, turn.teamName, requestId, target, payload);
        future.complete(new TeamMemberTransport.Outcome("completed", body, "", "", ""));
        return true;
    }

    /** Publish an authenticated external event to an active Team turn and its durable history. */
    public boolean publishExternalEvent(String sessionId, String channelId, String requestId,
            Map<String, Object> event) {
        ActiveTeamTurn turn = active.get(sessionId);
        if (turn == null || turn.closed.get()) {
            return false;
        }
        Map<String, Object> clean = new LinkedHashMap<>(sanitized(event));
        clean.put("channel_id", channelId);
        coordinator.publishExternalEvent(sessionId, turn.teamName, requestId, clean);
        return true;
    }

    /** Compatibility overload for callers that associate the event with the active turn. */
    public boolean publishExternalEvent(String sessionId, String channelId, Map<String, Object> event) {
        ActiveTeamTurn turn = active.get(sessionId);
        return turn != null && publishExternalEvent(sessionId, channelId, turn.requestId, event);
    }

    public boolean cancel(String sessionId) {
        ActiveTeamTurn turn = active.get(sessionId);
        if (turn == null || turn.closed.get()) {
            return false;
        }
        turn.cancelled.set(true);
        turn.invocations.values().forEach(invocation -> {
            coordinator.cancelMember(sessionId, turn.teamName, invocation.memberId());
            invocation.future().cancel(true);
        });
        turn.humanInvocations.values().forEach(invocation -> invocation.cancel(true));
        turn.allInvocations.forEach(invocation -> invocation.cancel(true));
        return true;
    }

    public boolean isActive(String sessionId) {
        ActiveTeamTurn turn = active.get(sessionId);
        return turn != null && !turn.closed.get();
    }

    /** Resume only an outstanding local member permission card in an active parent session. */
    public boolean submitApproval(String sessionId, Object answers) {
        return isActive(sessionId) && localTransport instanceof AgentRuntimeLocalMemberTransport transport
                && transport.submitApproval(sessionId, answers);
    }

    @Override
    public void close() {
        List.copyOf(active.keySet()).forEach(this::cancel);
        List.copyOf(active.values()).forEach(turn -> finish(turn, "cancelled"));
    }

    private void publish(ActiveTeamTurn turn, String channelId, TeamEvent event, AtomicInteger ordinal) {
        Map<String, Object> payload = eventPayload(event);
        String persistedChannel = firstText(payload, "channel_id");
        sessions.appendHistory(event.sessionId(), HistoryRecord.teamEvent(event.requestId(),
                persistedChannel.isBlank() ? channelId : persistedChannel,
                String.valueOf(payload.get("event_type")), payload, ordinal.incrementAndGet(), now()));
        turn.events.accept(payload);
    }

    private ScopedTeamToolRuntime.RunListener lifecycleListener(ActiveTeamTurn turn) {
        return new ScopedTeamToolRuntime.RunListener() {
            @Override
            public void onMemberStarted(String memberId) {
                turn.startedMembers.add(memberId);
            }

            @Override
            public void onTasksAvailable(List<TeamRunRepository.TaskSnapshot> tasks) {
                if (!tasks.isEmpty()) {
                    refreshEntity(turn);
                    turn.dynamicWork.set(true);
                    scheduleAvailableTasks(turn);
                }
            }

            @Override
            public void onTaskBoardChanged() {
                scheduleAvailableTasks(turn);
            }

            @Override
            public void onMessagesAvailable(String sender, List<String> recipients) {
                receiveMail(turn, sender, recipients);
            }
        };
    }

    private void receiveMail(ActiveTeamTurn turn, String sender, List<String> recipients) {
        refreshEntity(turn);
        for (String recipient : recipients) {
            if ("user".equals(recipient)) {
                continue;
            }
            List<CoreTeamToolsAdapter.MailboxMessage> messages = teamTools.drainMailbox(
                    turn.sessionId, turn.teamName, recipient);
            if (messages.isEmpty()) {
                continue;
            }
            turn.dynamicWork.set(true);
            if (recipient.equals(leaderMemberId(turn.entity))) {
                messages.forEach(message -> turn.leaderReports.add(renderMailboxMessage(message)));
                turn.leaderWakeRequired.set(true);
                continue;
            }
            turn.mailboxes.computeIfAbsent(recipient, ignored -> new ConcurrentLinkedQueue<>()).addAll(messages);
            scheduleMailbox(turn, recipient);
        }
    }

    private void scheduleMailbox(ActiveTeamTurn turn, String memberId) {
        if (turn.closed.get() || turn.cancelled.get() || !turn.mailboxScheduled.add(memberId)) {
            return;
        }
        ConcurrentLinkedQueue<CoreTeamToolsAdapter.MailboxMessage> mailbox = turn.mailboxes.get(memberId);
        List<CoreTeamToolsAdapter.MailboxMessage> messages = new java.util.ArrayList<>();
        if (mailbox != null) {
            CoreTeamToolsAdapter.MailboxMessage message;
            while ((message = mailbox.poll()) != null) {
                messages.add(message);
            }
        }
        if (messages.isEmpty()) {
            turn.mailboxScheduled.remove(memberId);
            return;
        }
        MemberTask task = mailboxTask(turn.entity, memberId, messages);
        CompletableFuture<TeamMemberTransport.Outcome> invocation = queueMemberTask(turn, task);
        invocation.whenComplete((outcome, error) -> {
            if (outcome != null && "completed".equals(outcome.state()) && !outcome.result().isBlank()) {
                turn.memberResults.add("## " + memberId + " mailbox response\n" + outcome.result());
                turn.leaderWakeRequired.set(true);
            }
            turn.mailboxScheduled.remove(memberId);
            if (mailbox != null && !mailbox.isEmpty() && !turn.closed.get()) {
                scheduleMailbox(turn, memberId);
            }
        });
    }

    private void scheduleAvailableTasks(ActiveTeamTurn turn) {
        if (turn.closed.get() || turn.cancelled.get()) {
            return;
        }
        TeamRunSnapshot snapshot = coordinator.snapshot(turn.sessionId, turn.teamName).orElse(null);
        if (snapshot == null) {
            return;
        }
        refreshEntity(turn);
        snapshot.tasks().values().stream().sorted(java.util.Comparator.comparing(
                TeamRunRepository.TaskSnapshot::taskId)).forEach(task -> {
                    TeamRunRepository.TaskSnapshot candidate = task;
                    if ("blocked".equals(candidate.status()) && dependenciesCompleted(snapshot, candidate)) {
                        candidate = coordinator.transitionTask(turn.sessionId, turn.teamName,
                                candidate.taskId(), "pending");
                    }
                    if (!"pending".equals(candidate.status()) || !dependenciesCompleted(snapshot, candidate)
                            || !turn.scheduledTaskIds.add(candidate.taskId())) {
                        return;
                    }
                    turn.dynamicWork.set(true);
                    MemberTask memberTask = dynamicTask(turn.entity, candidate);
                    CompletableFuture<TeamMemberTransport.Outcome> invocation = queueMemberTask(turn, memberTask);
                    invocation.whenComplete((outcome, error) -> {
                        if (outcome != null && "completed".equals(outcome.state()) && !outcome.result().isBlank()) {
                            turn.memberResults.add("## " + memberTask.memberId() + " / "
                                    + memberTask.title() + "\n" + outcome.result());
                            turn.leaderWakeRequired.set(true);
                        }
                        scheduleAvailableTasks(turn);
                    });
                });
    }

    private static boolean dependenciesCompleted(TeamRunSnapshot snapshot,
            TeamRunRepository.TaskSnapshot task) {
        return task.dependencies().stream().allMatch(dependency -> {
            TeamRunRepository.TaskSnapshot value = snapshot.tasks().get(dependency);
            return value != null && "completed".equals(value.status());
        });
    }

    private CompletableFuture<TeamMemberTransport.Outcome> queueMemberTask(ActiveTeamTurn turn,
            MemberTask task) {
        return queueMemberTask(turn, task, List.of());
    }

    private CompletableFuture<TeamMemberTransport.Outcome> queueMemberTask(ActiveTeamTurn turn,
            MemberTask task, List<CompletableFuture<TeamMemberTransport.Outcome>> dependencies) {
        CompletableFuture<TeamMemberTransport.Outcome> scheduled = new CompletableFuture<>();
        CompletableFuture<Void> ready;
        synchronized (turn.monitor) {
            CompletableFuture<TeamMemberTransport.Outcome> previous = turn.memberTails.get(task.memberId());
            ready = previous == null ? CompletableFuture.completedFuture(null)
                    : previous.handle((ignored, error) -> null);
            // Install ownership before invoking a transport: tools can synchronously
            // enqueue mailbox work for this same member during streamQuery.
            turn.memberTails.put(task.memberId(), scheduled);
            turn.allInvocations.add(scheduled);
        }
        ready.thenCompose(ignored -> CompletableFuture.allOf(dependencies.toArray(CompletableFuture[]::new)))
                .thenCompose(ignored -> turn.cancelled.get()
                        ? CompletableFuture.completedFuture(new TeamMemberTransport.Outcome(
                                "cancelled", "", "", "TEAM_CANCELLED", "Team run was cancelled"))
                        : dependenciesSuccessful(dependencies)
                                ? startTask(turn, turn.session, turn.entity,
                                        turn.skillRevision, turn.previousSnapshot, task)
                                : skippedTask(turn, task))
                .whenComplete((outcome, error) -> {
                    if (error == null) {
                        scheduled.complete(outcome);
                    } else {
                        scheduled.completeExceptionally(error);
                    }
                });
        scheduled.whenComplete((ignored, error) -> turn.memberTails.remove(task.memberId(), scheduled));
        return scheduled;
    }

    private CompletableFuture<TeamMemberTransport.Outcome> completeTurn(ActiveTeamTurn turn,
            List<CompletableFuture<TeamMemberTransport.Outcome>> initial) {
        return CompletableFuture.allOf(initial.toArray(CompletableFuture[]::new))
                .handle((ignored, error) -> null)
                .thenCompose(ignored -> awaitQuiescence(turn))
                .thenCompose(ignored -> {
                    if (turn.cancelled.get()) {
                        return CompletableFuture.completedFuture(new TeamMemberTransport.Outcome(
                                "cancelled", "", "", "TEAM_CANCELLED", "Team run was cancelled"));
                    }
                    if (!turn.dynamicWork.get() && !turn.leaderWakeRequired.get()) {
                        return aggregate(turn, initial);
                    }
                    MemberTask review = leaderReviewTask(turn);
                    return queueMemberTask(turn, review);
                }).thenCompose(outcome -> awaitQuiescence(turn)
                        .thenApply(ignored -> validateCompletion(turn, outcome)));
    }

    private TeamMemberTransport.Outcome validateCompletion(ActiveTeamTurn turn,
            TeamMemberTransport.Outcome outcome) {
        if (turn.cancelled.get() || outcome == null || !"completed".equals(outcome.state())) {
            return outcome;
        }
        TeamRunSnapshot snapshot = coordinator.snapshot(turn.sessionId, turn.teamName).orElseThrow();
        long unfinished = snapshot.tasks().values().stream()
                .filter(task -> !Set.of("completed", "cancelled").contains(task.status())).count();
        long unsuccessful = turn.allInvocations.stream().filter(invocation ->
                invocation.isCompletedExceptionally() || invocation.isCancelled()
                        || !"completed".equals(invocation.join().state())).count();
        if (unfinished == 0 && unsuccessful == 0) {
            return outcome;
        }
        // A leader's textual summary cannot turn blocked work or a failed member into success.
        return new TeamMemberTransport.Outcome("failed", outcome.result(), outcome.remoteTaskId(),
                "TEAM_INCOMPLETE", "Team work is incomplete: " + unfinished
                        + " unfinished tasks, " + unsuccessful + " unsuccessful member invocations");
    }

    private CompletableFuture<Void> awaitQuiescence(ActiveTeamTurn turn) {
        scheduleAvailableTasks(turn);
        List<CompletableFuture<TeamMemberTransport.Outcome>> observed = List.copyOf(turn.allInvocations);
        return CompletableFuture.allOf(observed.toArray(CompletableFuture[]::new))
                .handle((ignored, error) -> null).thenCompose(ignored -> {
                    scheduleAvailableTasks(turn);
                    turn.mailboxes.keySet().forEach(member -> scheduleMailbox(turn, member));
                    List<CompletableFuture<TeamMemberTransport.Outcome>> current =
                            List.copyOf(turn.allInvocations);
                    boolean settled = current.size() == observed.size()
                            && current.stream().allMatch(CompletableFuture::isDone)
                            && turn.mailboxScheduled.isEmpty();
                    return settled ? CompletableFuture.completedFuture(null) : awaitQuiescence(turn);
                });
    }

    private static String renderMailboxMessage(CoreTeamToolsAdapter.MailboxMessage message) {
        return "From `" + message.sender() + "`: " + message.content();
    }

    private static MemberTask mailboxTask(TeamEntityStore.TeamEntity entity, String memberId,
            List<CoreTeamToolsAdapter.MailboxMessage> messages) {
        Map<String, Object> member = memberConfig(entity, memberId);
        String prompt = "# Team mailbox\n\n" + messages.stream().map(TeamConversationService::renderMailboxMessage)
                .collect(Collectors.joining("\n\n"))
                + "\n\nAct on these messages now. Use `send_message` to report useful results to the Team leader.";
        return memberTask(entity, memberId, UUID.randomUUID().toString(), "Mailbox delivery", prompt,
                member, List.of(), false);
    }

    private static MemberTask dynamicTask(TeamEntityStore.TeamEntity entity,
            TeamRunRepository.TaskSnapshot task) {
        String memberId = task.assignee();
        if (memberId == null || memberId.isBlank()) {
            String leader = leaderMemberId(entity);
            memberId = roster(entity).keySet().stream().filter(id -> !id.equals(leader))
                    .filter(id -> !"human_agent".equals(firstText(roster(entity).get(id), "role", "role_type")))
                    .sorted().findFirst().orElse(leader);
        }
        Map<String, Object> member = memberConfig(entity, memberId);
        return memberTask(entity, memberId, task.taskId(), task.title(), task.content(), member,
                task.dependencies(), true);
    }

    private static MemberTask memberTask(TeamEntityStore.TeamEntity entity, String memberId, String taskId,
            String title, String content, Map<String, Object> member, List<String> dependencies, boolean visible) {
        Map<String, Object> transport = map(member.get("transport"));
        String transportType = defaultText(firstText(transport, "type"),
                defaultText(firstText(member, "transport_type", "runtime"), "local"));
        return new MemberTask(taskId, title, content, memberId,
                defaultText(firstText(member, "role", "role_type"), "teammate"), transportType,
                firstText(member, "remote_agent_name", "agent_name"), stringSet(member.get("required_capabilities")),
                member, dependencies, visible);
    }

    private static Map<String, Object> memberConfig(TeamEntityStore.TeamEntity entity, String memberId) {
        Map<String, Object> configured = entity.members().get(memberId);
        if (configured != null) {
            return configured;
        }
        Map<String, Object> leader = map(entity.templateSnapshot().get("leader"));
        if (memberId.equals(leaderMemberId(entity))) {
            Map<String, Object> value = new LinkedHashMap<>(leader);
            value.putIfAbsent("role", "leader");
            return Map.copyOf(value);
        }
        throw new TeamConversationException("TEAM_MEMBER_NOT_FOUND", "Team task assignee is unavailable");
    }

    private static Map<String, Map<String, Object>> roster(TeamEntityStore.TeamEntity entity) {
        Map<String, Map<String, Object>> result = new LinkedHashMap<>(entity.members());
        String leaderId = leaderMemberId(entity);
        if (!leaderId.isBlank()) {
            result.putIfAbsent(leaderId, memberConfig(entity, leaderId));
        }
        return result;
    }

    private MemberTask leaderReviewTask(ActiveTeamTurn turn) {
        refreshEntity(turn);
        String leader = leaderMemberId(turn.entity);
        Map<String, Object> member = memberConfig(turn.entity, leader);
        String reports = java.util.stream.Stream.concat(turn.memberResults.stream(), turn.leaderReports.stream())
                .filter(value -> value != null && !value.isBlank()).collect(Collectors.joining("\n\n"));
        String prompt = "# Team completion review\n\nRunnable Team invocations have settled; this does not mean "
                + "the task succeeded. Review the task board and member reports, identify failures, blocked tasks "
                + "or missing evidence, and report them honestly in the final answer. "
                + "Do not create new members or tasks in this review round.\n\n"
                + (reports.isBlank() ? "No member supplied a textual report." : reports);
        return memberTask(turn.entity, leader, UUID.randomUUID().toString(), "Team completion review",
                prompt, member, List.of(), false);
    }

    private void refreshEntity(ActiveTeamTurn turn) {
        TeamEntityStore.TeamEntity current = entities.get(turn.teamName);
        if (current != null) {
            turn.entity = current;
        }
    }

    private CompletableFuture<TeamMemberTransport.Outcome> startTask(ActiveTeamTurn turn, SessionMetadata session,
            TeamEntityStore.TeamEntity entity, String revision, TeamRunSnapshot oldSnapshot, MemberTask task) {
        if (task.taskBoardVisible() && !task.dependencies().isEmpty()) {
            coordinator.transitionTask(session.sessionId(), turn.teamName, task.taskId(), "pending");
        }
        if (task.taskBoardVisible()) {
            if (teamTools != null) {
                teamTools.startMember(session.sessionId(), turn.teamName, task.memberId());
                teamTools.claimTask(session.sessionId(), turn.teamName, task.memberId(), task.taskId());
            }
            coordinator.transitionTask(session.sessionId(), turn.teamName, task.taskId(), "in_progress");
        }
        CompletableFuture<TeamMemberTransport.Outcome> invocation;
        if (task.human()) {
            invocation = new CompletableFuture<>();
            turn.humanInvocations.put(task.memberId(), invocation);
        } else {
            TeamKvCacheHooks.dispatchMemberSignal(TeamKvCacheHooks.MemberKvcSignal.PREFETCH,
                    turn.sessionId, turn.teamName, task.memberId());
            Map<String, Object> metadata = invocationMetadata(session, entity, revision, task);
            var oldMember = oldSnapshot == null ? null : oldSnapshot.members().get(task.memberId());
            invocation = coordinator.invokeMember(session.sessionId(), turn.teamName, task.memberId(),
                    turn.requestId, turn.requestId + ":" + task.taskId(), task.taskId(), task.content(),
                    task.remoteAgentName(), oldMember == null ? "" : oldMember.remoteContextId(),
                    oldMember == null ? "" : oldMember.remoteTaskId(), task.requiredCapabilities(),
                    memberPermissions(task.memberConfig()), metadata,
                    selectTransport(task.transportType()));
            turn.invocations.put(task.taskId(), new ActiveInvocation(task.memberId(), invocation));
        }
        return invocation.handle((outcome, error) -> settleTask(turn, task, outcome, error))
                .whenComplete((ignored, error) -> turn.invocations.remove(task.taskId()));
    }

    private CompletableFuture<TeamMemberTransport.Outcome> skippedTask(ActiveTeamTurn turn, MemberTask task) {
        if (task.taskBoardVisible()) {
            coordinator.transitionTask(turn.sessionId, turn.teamName, task.taskId(), "blocked");
        }
        return CompletableFuture.completedFuture(TeamMemberTransport.Outcome.failed(
                "TEAM_DEPENDENCY_FAILED", "a prerequisite team task did not complete", ""));
    }

    private static boolean dependenciesSuccessful(
            List<CompletableFuture<TeamMemberTransport.Outcome>> dependencies) {
        return dependencies.stream().map(CompletableFuture::join)
                .allMatch(outcome -> "completed".equals(outcome.state()));
    }

    private TeamMemberTransport.Outcome settleTask(ActiveTeamTurn turn, MemberTask task,
            TeamMemberTransport.Outcome outcome, Throwable error) {
        dispatchMemberFinish(turn, task, error == null && outcome != null
                && "completed".equals(outcome.state()));
        if (error != null) {
            Throwable cause = unwrap(error);
            if (turn.cancelled.get() || cause instanceof java.util.concurrent.CancellationException) {
                safeTransition(turn, task, "cancelled");
                return new TeamMemberTransport.Outcome(
                        "cancelled", "", "", "TEAM_CANCELLED", "Team run was cancelled");
            }
            safeTransition(turn, task, "failed");
            return TeamMemberTransport.Outcome.failed("TEAM_MEMBER_FAILED",
                    com.openjiuwen.swarm.agents.harness.team.runtime.TeamFailureDiagnostic.message(
                            cause.getMessage()), "");
        }
        if (outcome == null) {
            safeTransition(turn, task, "failed");
            return TeamMemberTransport.Outcome.failed("TEAM_MEMBER_INVALID", "member returned no outcome", "");
        }
        if (task.taskBoardVisible() && "completed".equals(outcome.state()) && teamTools != null) {
            teamTools.completeTask(turn.sessionId, turn.teamName, task.memberId(), task.taskId());
        }
        safeTransition(turn, task, "completed".equals(outcome.state()) ? "completed"
                : "cancelled".equals(outcome.state()) ? "cancelled" : "failed");
        return outcome;
    }

    /**
     * Dispatch the member-scoped KVC finish signal: offload a successfully
     * completed member, evict a failed or cancelled one. Best-effort and
     * asynchronous; the team turn never waits on KVC I/O.
     *
     * @param turn      active team turn
     * @param task      finished member task
     * @param succeeded whether the member turn completed
     */
    private void dispatchMemberFinish(ActiveTeamTurn turn, MemberTask task, boolean succeeded) {
        TeamKvCacheHooks.MemberKvcSignal signal = succeeded
                ? TeamKvCacheHooks.MemberKvcSignal.OFFLOAD
                : TeamKvCacheHooks.MemberKvcSignal.EVICT;
        TeamKvCacheHooks.dispatchMemberSignal(signal, turn.sessionId, turn.teamName, task.memberId());
    }

    private void safeTransition(ActiveTeamTurn turn, MemberTask task, String status) {
        if (task.taskBoardVisible() && !turn.closed.get()) {
            coordinator.transitionTask(turn.sessionId, turn.teamName, task.taskId(), status);
        }
    }

    private CompletableFuture<TeamMemberTransport.Outcome> aggregate(ActiveTeamTurn turn,
            List<CompletableFuture<TeamMemberTransport.Outcome>> invocations) {
        CompletableFuture<?>[] all = invocations.toArray(CompletableFuture[]::new);
        return CompletableFuture.allOf(all).thenApply(ignored -> {
            List<TeamMemberTransport.Outcome> outcomes = invocations.stream().map(CompletableFuture::join).toList();
            List<String> successful = new java.util.ArrayList<>();
            for (int index = 0; index < outcomes.size(); index++) {
                TeamMemberTransport.Outcome outcome = outcomes.get(index);
                if ("completed".equals(outcome.state())) {
                    String result = outcome.result();
                    String member = turn.plan.tasks().get(index).memberId();
                    successful.add(outcomes.size() == 1 ? result : "## " + member + "\n" + result);
                }
            }
            if (!successful.isEmpty()) {
                return new TeamMemberTransport.Outcome("completed", String.join("\n\n", successful), "", "", "");
            }
            String errors = outcomes.stream().map(TeamMemberTransport.Outcome::errorMessage)
                    .filter(value -> value != null && !value.isBlank()).collect(Collectors.joining("; "));
            return TeamMemberTransport.Outcome.failed("TEAM_EXECUTION_FAILED",
                    errors.isBlank() ? "all team member tasks failed" : errors, "");
        });
    }

    private Map<String, Object> invocationMetadata(SessionMetadata session,
            TeamEntityStore.TeamEntity entity, String revision, MemberTask task) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mode", "team");
        metadata.put("work_mode", session.workMode());
        metadata.put("skill_revision", revision);
        metadata.put("team_template_id", entity.templateId());
        metadata.put("task_id", task.taskId());
        metadata.put("task_title", task.title());
        metadata.put("team_review", "Team completion review".equals(task.title())
                && !task.taskBoardVisible());
        metadata.put("member_role", task.role());
        metadata.put("member_prompt", firstText(task.memberConfig(), "prompt", "description", "desc"));
        metadata.put("language", firstText(entity.templateSnapshot(), "language").isBlank()
                ? "cn" : firstText(entity.templateSnapshot(), "language"));
        metadata.put("team_mode", TeamModeResolver.resolve(entity.templateSnapshot()));
        metadata.put("teammate_mode", defaultText(firstText(entity.templateSnapshot(), "teammate_mode"),
                "build_mode"));
        metadata.put("lifecycle", defaultText(firstText(entity.templateSnapshot(), "lifecycle"), "temporary"));
        metadata.put("team_base_prompt", firstText(entity.templateSnapshot(), "prompt", "base_prompt"));
        metadata.put("team_display_name", defaultText(firstText(entity.templateSnapshot(), "display_name"),
                entity.teamName()));
        metadata.put("team_description", firstText(entity.templateSnapshot(), "description", "desc"));
        metadata.put("leader_member_id", leaderMemberId(entity));
        metadata.put("team_members", memberPromptSnapshot(entity));
        metadata.put("team_tasks", taskPromptSnapshot(session.sessionId(), entity.teamName()));
        String workspace = entities.getBaseDir().resolve(entity.teamName()).resolve("team-workspace")
                .toAbsolutePath().normalize().toString();
        metadata.put("team_workspace", workspace);
        metadata.put("team_workspace_mount", ".team/" + entity.teamName() + "/");
        metadata.put("project_dir", session.projectDir());
        metadata.put("global_skills_dir", Paths.getAgentSkillsDir().toAbsolutePath().normalize().toString());
        metadata.put("team_skill_visibility_file", java.nio.file.Path.of(workspace)
                .resolve("skills-visibility.json").toString());
        return metadata;
    }

    private List<Map<String, Object>> taskPromptSnapshot(String sessionId, String teamName) {
        return coordinator.snapshot(sessionId, teamName).stream().flatMap(snapshot -> snapshot.tasks().values().stream())
                .sorted(java.util.Comparator.comparing(TeamRunRepository.TaskSnapshot::taskId))
                .map(task -> Map.<String, Object>of(
                        "task_id", task.taskId(),
                        "title", task.title(),
                        "status", task.status(),
                        "assignee", task.assignee(),
                        "dependencies", task.dependencies()))
                .toList();
    }

    private static List<Map<String, Object>> memberPromptSnapshot(TeamEntityStore.TeamEntity entity) {
        Map<String, Map<String, Object>> roster = new LinkedHashMap<>(entity.members());
        Map<String, Object> leader = map(entity.templateSnapshot().get("leader"));
        String leaderId = firstText(leader, "member_name", "member_id", "name");
        if (!leaderId.isBlank()) {
            Map<String, Object> leaderConfig = new LinkedHashMap<>(roster.getOrDefault(leaderId, leader));
            leaderConfig.putIfAbsent("role", "leader");
            roster.put(leaderId, leaderConfig);
        }
        return roster.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> {
            Map<String, Object> member = entry.getValue();
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("member_id", entry.getKey());
            snapshot.put("display_name", defaultText(firstText(member, "display_name", "name"), entry.getKey()));
            snapshot.put("description", firstText(member, "description", "desc"));
            snapshot.put("role", defaultText(firstText(member, "role", "role_type"), "teammate"));
            return Map.copyOf(snapshot);
        }).toList();
    }

    private static String leaderMemberId(TeamEntityStore.TeamEntity entity) {
        return firstText(map(entity.templateSnapshot().get("leader")), "member_name", "member_id", "name");
    }

    private static void ensureUniqueAssignees(ExecutionPlan plan) {
        Set<String> assignees = new java.util.HashSet<>();
        for (MemberTask task : plan.tasks()) {
            if (!assignees.add(task.memberId())) {
                throw new TeamConversationException("INVALID_TEAM_PLAN",
                        "one team turn cannot assign multiple tasks to the same member");
            }
        }
    }

    private static String resolveHumanTarget(ActiveTeamTurn turn, String requested) {
        if (requested != null && !requested.isBlank()) {
            return requested.strip();
        }
        if (turn.humanInvocations.size() == 1) {
            return turn.humanInvocations.keySet().iterator().next();
        }
        throw new TeamConversationException("HUMAN_TARGET_REQUIRED",
                "target_member_id is required when multiple human members are waiting");
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof java.util.concurrent.CompletionException
                || current instanceof java.util.concurrent.ExecutionException) && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static Map<String, Object> eventPayload(TeamEvent event) {
        Map<String, Object> payload = new LinkedHashMap<>(event.payload());
        payload.put("session_id", event.sessionId());
        payload.put("team_id", event.teamId());
        payload.put("member_id", event.memberId());
        payload.put("member_name", event.memberId());
        payload.put("request_id", event.requestId());
        payload.put("stream_id", event.streamId());
        payload.put("member_seq", event.sequence());
        payload.put("mode", "team");
        payload.put("timestamp", now());
        String eventType = switch (event.type()) {
            case "team.message.delta" -> "chat.delta";
            case "team.member.reasoning" -> "chat.reasoning";
            case "team.member.tool_call" -> "chat.tool_call";
            case "team.member.tool_result" -> "chat.tool_result";
            case "team.member.file" -> "chat.file";
            case "team.member.approval" -> "chat.ask_user_question";
            case "team.event", "team.message", "team.task" -> event.type();
            default -> "team.member";
        };
        payload.put("event_type", eventType);
        if (eventType.startsWith("team.")) {
            Map<String, Object> lifecycle = new LinkedHashMap<>(event.payload());
            String lifecycleType = switch (event.type()) {
                case "team.event", "team.message", "team.task" ->
                    defaultText(firstText(event.payload(), "type"), event.type());
                default -> webLifecycleType(event.type());
            };
            lifecycle.put("type", lifecycleType);
            lifecycle.put("member_id", event.memberId());
            lifecycle.put("team_id", event.teamId());
            lifecycle.put("timestamp", now());
            lifecycle.putIfAbsent("mode", "team");
            if ("team.member".equals(eventType)) {
                String status = memberStatus(event.type());
                lifecycle.putIfAbsent("status", status);
                if ("team.member.execution_changed".equals(lifecycleType)) {
                    lifecycle.putIfAbsent("execution_status", status);
                }
            }
            payload.put("event", lifecycle);
        }
        return payload;
    }

    private TeamMemberTransport selectTransport(String type) {
        if (Set.of("a2a", "remote", "distributed").contains(type)) {
            if (remoteTransport == null) {
                throw new TeamConversationException("REMOTE_TRANSPORT_UNAVAILABLE",
                        "remote Team transport is not configured");
            }
            return remoteTransport;
        }
        if (localTransport == null) {
            throw new TeamConversationException("LOCAL_TRANSPORT_UNAVAILABLE",
                    "local Team transport is not configured");
        }
        return localTransport;
    }

    private void finish(ActiveTeamTurn turn, String state) {
        if (!turn.closed.compareAndSet(false, true)) {
            return;
        }
        active.remove(turn.sessionId, turn);
        if (turn.runHandle != null) {
            turn.runHandle.close();
        }
        coordinator.finishRun(turn.sessionId, turn.teamName, state);
    }

    private static TeamPermissionScope permissions(Object raw) {
        if (!(raw instanceof Map<?, ?>)) {
            return TeamPermissionScope.unrestricted();
        }
        Map<String, Object> map = map(raw);
        return new TeamPermissionScope(stringSet(map.get("tools")), stringSet(map.get("read_roots")),
                stringSet(map.get("write_roots")), stringSet(map.get("network_hosts")),
                stringSet(map.get("skills")), stringSet(map.get("models")), stringSet(map.get("credentials")));
    }

    private static TeamPermissionScope memberPermissions(Map<String, Object> memberConfig) {
        return memberConfig.containsKey("permissions") ? permissions(memberConfig.get("permissions")) : null;
    }

    private static Set<String> stringSet(Object value) {
        if (!(value instanceof Iterable<?> values)) {
            return Set.of();
        }
        java.util.LinkedHashSet<String> result = new java.util.LinkedHashSet<>();
        values.forEach(item -> {
            if (item != null && !String.valueOf(item).isBlank()) {
                result.add(String.valueOf(item).strip());
            }
        });
        return Set.copyOf(result);
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    private static Map<String, Object> sanitized(Map<String, Object> value) {
        Object sanitized = SensitiveDataFilter.sanitizeValue(value == null ? Map.of() : value);
        return map(sanitized);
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

    private static String tenant(SessionMetadata session) {
        return session.userId().isBlank() ? "default" : session.userId();
    }

    private static String required(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new TeamConversationException("TEAM_NOT_BOUND", message);
        }
        return value.strip();
    }

    private static String defaultText(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static String memberStatus(String type) {
        if ("team.member.started".equals(type) || "team.member.resumed".equals(type)) {
            return "active";
        }
        int delimiter = type.lastIndexOf('.');
        return delimiter < 0 ? type : type.substring(delimiter + 1);
    }

    private static String webLifecycleType(String type) {
        return switch (type) {
            case "team.member.started" -> "team.member.spawned";
            case "team.member.resumed" -> "team.member.restarted";
            case "team.member.completed", "team.member.failed", "team.member.cancelled",
                    "team.member.rejected", "team.member.input_required", "team.member.status" ->
                "team.member.execution_changed";
            default -> type;
        };
    }

    private static double now() {
        return System.currentTimeMillis() / 1000.0D;
    }

    private static final class ActiveTeamTurn {
        private final SessionMetadata session;
        private volatile TeamEntityStore.TeamEntity entity;
        private final String sessionId;
        private final String teamName;
        private final String requestId;
        private final String channelId;
        private final Consumer<Map<String, Object>> events;
        private final ExecutionPlan plan;
        private final String skillRevision;
        private final Object monitor = new Object();
        private final Map<String, ActiveInvocation> invocations
                = new ConcurrentHashMap<>();
        private final Map<String, CompletableFuture<TeamMemberTransport.Outcome>> humanInvocations
                = new ConcurrentHashMap<>();
        private final Map<String, CompletableFuture<TeamMemberTransport.Outcome>> memberTails
                = new ConcurrentHashMap<>();
        private final List<CompletableFuture<TeamMemberTransport.Outcome>> allInvocations
                = new CopyOnWriteArrayList<>();
        private final Map<String, ConcurrentLinkedQueue<CoreTeamToolsAdapter.MailboxMessage>> mailboxes
                = new ConcurrentHashMap<>();
        private final Set<String> mailboxScheduled = ConcurrentHashMap.newKeySet();
        private final Set<String> scheduledTaskIds = ConcurrentHashMap.newKeySet();
        private final Set<String> startedMembers = ConcurrentHashMap.newKeySet();
        private final List<String> memberResults = new CopyOnWriteArrayList<>();
        private final List<String> leaderReports = new CopyOnWriteArrayList<>();
        private final AtomicBoolean dynamicWork = new AtomicBoolean();
        private final AtomicBoolean leaderWakeRequired = new AtomicBoolean();
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile TeamRunSnapshot previousSnapshot;
        private volatile ScopedTeamToolRuntime.RunHandle runHandle;

        private ActiveTeamTurn(SessionMetadata session, TeamEntityStore.TeamEntity entity,
                String teamName, String requestId, String channelId,
                Consumer<Map<String, Object>> events, ExecutionPlan plan, String skillRevision) {
            this.session = session;
            this.entity = entity;
            this.sessionId = session.sessionId();
            this.teamName = teamName;
            this.requestId = requestId;
            this.channelId = channelId;
            this.events = Objects.requireNonNull(events, "events");
            this.plan = plan;
            this.skillRevision = skillRevision;
        }
    }

    private record ActiveInvocation(String memberId,
            CompletableFuture<TeamMemberTransport.Outcome> future) {
    }

    /** Stable error surfaced by the Team chat and control RPC boundary. */
    public static final class TeamConversationException extends RuntimeException {
        private final String code;

        public TeamConversationException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }
}
