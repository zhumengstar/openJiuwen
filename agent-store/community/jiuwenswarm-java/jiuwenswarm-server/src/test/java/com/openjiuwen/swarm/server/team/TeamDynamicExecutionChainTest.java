/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamPermissionScope;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunCoordinator;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.TeamRunSnapshot;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.MemberDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.MessageDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskDraft;
import com.openjiuwen.swarm.common.session.FileSessionStore;
import com.openjiuwen.swarm.common.session.SessionCreateRequest;
import com.openjiuwen.swarm.common.session.SessionMetadata;
import com.openjiuwen.swarm.server.runtime.skill.SkillManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class TeamDynamicExecutionChainTest {
    @TempDir
    Path temporaryDirectory;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void leaderSuccessCannotHideBlockedTasksOrMemberFailure(boolean blockedTask) throws Exception {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        SessionMetadata created = sessions.create(new SessionCreateRequest("token", "web", "user", "",
                "team", "code", "model", "", "")).metadata();
        sessions.bindTeam(created.sessionId(), "team");
        SessionMetadata session = sessions.get(created.sessionId()).orElseThrow();
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("teams"));
        entities.write("team", "default", Map.of("team_mode", "predefined",
                        "leader", Map.of("member_name", "leader")),
                Map.of("leader", Map.of("role", "leader"), "worker", Map.of("role", "teammate")), Map.of());
        MemoryRepository repository = new MemoryRepository();
        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(repository)) {
            TeamMemberTransport transport = new TeamMemberTransport() {
                public String type() { return "local"; }

                public CompletableFuture<Outcome> invoke(Request request, EventSink events) {
                    if ("worker".equals(request.memberId())) {
                        if (!blockedTask) {
                            return CompletableFuture.failedFuture(new IllegalStateException("compile failed"));
                        }
                        runs.createTask(session.sessionId(), "team", "prerequisite", "Test", "test",
                                "worker", List.of());
                        runs.transitionTask(session.sessionId(), "team", "prerequisite", "cancelled");
                        runs.createTask(session.sessionId(), "team", "blocked", "Integrate", "integrate",
                                "worker", List.of("prerequisite"));
                    }
                    return CompletableFuture.completedFuture(new Outcome("completed", "claimed success", "", "", ""));
                }
            };
            try (TeamConversationService conversations = new TeamConversationService(entities, runs, sessions,
                    skills, transport, null, new RosterTeamExecutionPlanner())) {
                var result = conversations.chat(session, "request", "web", "build", Map.of("team_plan", List.of(
                        Map.of("task_id", "initial", "assignee", "worker", "content", "build"),
                        Map.of("task_id", "leader-task", "assignee", "leader", "content", "review"))),
                        ignored -> { }).get(5, TimeUnit.SECONDS);
                assertThat(result.state()).isEqualTo("failed");
                assertThat(result.errorCode()).isEqualTo("TEAM_INCOMPLETE");
                assertThat(repository.latest.state()).isEqualTo("failed");
                if (blockedTask) {
                    assertThat(repository.latest.tasks().get("blocked").status()).isEqualTo("blocked");
                }
            }
        }
    }

    @Test
    void codeTeamLaunchesMembersInTheSelectedProjectAndWakesLeaderForFinalReview() throws Exception {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        Path project = java.nio.file.Files.createDirectories(temporaryDirectory.resolve("code-project"));
        SessionMetadata created = sessions.create(new SessionCreateRequest("token", "web", "user", "",
                "team", "code", "model", "project-1", project.toString())).metadata();
        sessions.bindTeam(created.sessionId(), "dynamic-team");
        SessionMetadata session = sessions.get(created.sessionId()).orElseThrow();
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("teams"));
        entities.write("dynamic-team", "default", Map.of(
                "team_mode", "default",
                "leader", Map.of("member_name", "leader", "display_name", "Leader")),
                Map.of("leader", Map.of("role", "leader", "display_name", "Leader")), Map.of());
        MemoryRepository repository = new MemoryRepository();

        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(repository);
                CoreTeamToolsAdapter core = new CoreTeamToolsAdapter();
                ScopedTeamToolRuntime tools = new ScopedTeamToolRuntime(runs, entities, core)) {
            ScriptedTransport transport = new ScriptedTransport(tools);
            try (TeamConversationService conversations = new TeamConversationService(entities, runs, sessions,
                    skills, transport, null, new RosterTeamExecutionPlanner(), tools)) {
                TeamMemberTransport.Outcome result = conversations.chat(session, "request-1", "web",
                        "Build and verify the result", ignored -> { }).get(5, TimeUnit.SECONDS);

                assertThat(result.state()).isEqualTo("completed");
                assertThat(result.result()).isEqualTo("leader accepted both reports");
                assertThat(transport.taskOrder).containsExactly("task-a", "task-b");
                assertThat(transport.mailboxPrompts).singleElement()
                        .asString().contains("start independently", "Team mailbox");
                assertThat(transport.reviewPrompts).singleElement().asString()
                        .contains("From `worker-a`", "From `worker-b`", "From `worker-mail`");
                assertThat(transport.invocationsByMember).containsEntry("worker-a", 1)
                        .containsEntry("worker-b", 1)
                        .containsEntry("worker-mail", 1)
                        .containsEntry("leader", 2);
                assertThat(transport.invocationMetadata).isNotEmpty().allSatisfy(metadata ->
                        assertThat(metadata).containsEntry("mode", "team")
                                .containsEntry("work_mode", "code")
                                .containsEntry("project_dir", project.toString()));
                assertThat(repository.latest.state()).isEqualTo("completed");
                assertThat(repository.latest.tasks()).allSatisfy((id, task) ->
                        assertThat(task.status()).isEqualTo("completed"));
                assertThat(core.activeBackendCount()).isZero();
            }
        }
    }

    @Test
    void independentCodeTasksRunConcurrentlyInTheSelectedProject() throws Exception {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("parallel-sessions"));
        Path project = java.nio.file.Files.createDirectories(temporaryDirectory.resolve("parallel-code-project"));
        SessionMetadata created = sessions.create(new SessionCreateRequest("parallel-token", "web", "user", "",
                "team", "code", "model", "project-parallel", project.toString())).metadata();
        sessions.bindTeam(created.sessionId(), "parallel-team");
        SessionMetadata session = sessions.get(created.sessionId()).orElseThrow();
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("parallel-teams"));
        entities.write("parallel-team", "default", Map.of(
                "team_mode", "predefined",
                "leader", Map.of("member_name", "leader", "display_name", "Leader")),
                Map.of("leader", Map.of("role", "leader"),
                        "worker-a", Map.of("role", "teammate", "transport_type", "local"),
                        "worker-b", Map.of("role", "teammate", "transport_type", "local")), Map.of());
        MemoryRepository repository = new MemoryRepository();
        ConcurrentCodeTransport transport = new ConcurrentCodeTransport();

        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("parallel-skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(repository);
                CoreTeamToolsAdapter core = new CoreTeamToolsAdapter();
                ScopedTeamToolRuntime tools = new ScopedTeamToolRuntime(runs, entities, core);
                TeamConversationService conversations = new TeamConversationService(entities, runs, sessions,
                        skills, transport, null, new RosterTeamExecutionPlanner(), tools)) {
            TeamMemberTransport.Outcome result = conversations.chat(session, "parallel-request", "web",
                    "Change two independent parts of the project", Map.of("team_plan", List.of(
                            Map.of("task_id", "parallel-a", "assignee", "worker-a",
                                    "content", "change module A"),
                            Map.of("task_id", "parallel-b", "assignee", "worker-b",
                                    "content", "change module B"))), ignored -> { }).get(2, TimeUnit.SECONDS);

            assertThat(result.state()).isEqualTo("completed");
            assertThat(transport.maxInFlight.get()).isEqualTo(2);
            assertThat(transport.workerMembers).containsExactlyInAnyOrder("worker-a", "worker-b");
            assertThat(transport.invocationMetadata).isNotEmpty().allSatisfy(metadata ->
                    assertThat(metadata).containsEntry("mode", "team")
                            .containsEntry("work_mode", "code")
                            .containsEntry("project_dir", project.toString()));
            assertThat(repository.latest.tasks()).allSatisfy((id, task) ->
                    assertThat(task.status()).isEqualTo("completed"));
            assertThat(core.activeBackendCount()).isZero();
        }
    }

    @Test
    void interruptedRunRestoresNonTerminalTasksAsIdleAndPending() {
        MemoryRepository repository = new MemoryRepository();
        try (TeamRunCoordinator first = new TeamRunCoordinator(repository)) {
            first.openRun("session-recovery", "tenant", "team", "request", TeamPermissionScope.unrestricted(),
                    ignored -> { });
            first.createTask("session-recovery", "team", "task", "Recover", "Resume me", "worker", List.of());
            first.transitionTask("session-recovery", "team", "task", "in_progress");
        }
        TeamRunSnapshot interrupted = repository.latest;
        repository.latest = new TeamRunSnapshot(interrupted.schemaVersion(), interrupted.sessionId(),
                interrupted.tenantId(), interrupted.teamId(), interrupted.ownerRequestId(),
                interrupted.skillRevision(), "active", interrupted.updatedAtEpochMillis(), interrupted.members(),
                Map.of("task", new TeamRunRepository.TaskSnapshot("task", "Recover", "Resume me",
                        "in_progress", "worker", List.of(), System.currentTimeMillis())));

        try (TeamRunCoordinator recovered = new TeamRunCoordinator(repository)) {
            assertThat(recovered.recoverAbandonedRuns()).isEqualTo(1);
            assertThat(repository.latest.state()).isEqualTo("idle");
            assertThat(repository.latest.tasks().get("task").status()).isEqualTo("pending");
            recovered.openRun("session-recovery", "tenant", "team", "next", TeamPermissionScope.unrestricted(),
                    ignored -> { });
            assertThat(recovered.snapshot("session-recovery", "team").orElseThrow().tasks())
                    .containsKey("task");
        }
    }

    @Test
    void plannedCoreTaskCancellationStopsMemberAndPersistsCancelledRun() throws Exception {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("cancel-sessions"));
        SessionMetadata created = sessions.create(new SessionCreateRequest("cancel-token", "web", "user", "",
                "team", "work", "model", "default", "")).metadata();
        sessions.bindTeam(created.sessionId(), "cancel-team");
        SessionMetadata session = sessions.get(created.sessionId()).orElseThrow();
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("cancel-teams"));
        entities.write("cancel-team", "default", Map.of(
                "team_mode", "predefined",
                "leader", Map.of("member_name", "leader", "display_name", "Leader")),
                Map.of("leader", Map.of("role", "leader"),
                        "worker", Map.of("role", "teammate", "transport_type", "local")), Map.of());
        MemoryRepository repository = new MemoryRepository();
        BlockingTransport transport = new BlockingTransport();

        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("cancel-skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(repository);
                CoreTeamToolsAdapter core = new CoreTeamToolsAdapter();
                ScopedTeamToolRuntime tools = new ScopedTeamToolRuntime(runs, entities, core);
                TeamConversationService conversations = new TeamConversationService(entities, runs, sessions,
                        skills, transport, null, new RosterTeamExecutionPlanner(), tools)) {
            CompletableFuture<TeamMemberTransport.Outcome> result = conversations.chat(session, "cancel-request",
                    "web", "long work", Map.of("team_plan", List.of(
                            Map.of("task_id", "cancel-task", "assignee", "worker", "content", "wait"))),
                    ignored -> { });

            assertThat(transport.request).isNotNull();
            assertThat(conversations.cancel(session.sessionId())).isTrue();
            TeamMemberTransport.Outcome terminal = result.handle((outcome, error) -> outcome).get(1,
                    TimeUnit.SECONDS);

            assertThat(transport.future).isCancelled();
            assertThat(terminal == null || "cancelled".equals(terminal.state())).isTrue();
            assertThat(repository.latest.state()).isEqualTo("cancelled");
            assertThat(repository.latest.tasks().get("cancel-task").status()).isEqualTo("cancelled");
            assertThat(conversations.isActive(session.sessionId())).isFalse();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"idle", "failed"})
    void recoveredTaskIsRebuiltInCoreClaimedAndCompletedOnNextTurn(String previousState) throws Exception {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("resume-sessions"));
        SessionMetadata created = sessions.create(new SessionCreateRequest("resume-token", "web", "user", "",
                "team", "work", "model", "default", "")).metadata();
        sessions.bindTeam(created.sessionId(), "resume-team");
        SessionMetadata session = sessions.get(created.sessionId()).orElseThrow();
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("resume-teams"));
        entities.write("resume-team", "default", Map.of(
                "team_mode", "predefined",
                "leader", Map.of("member_name", "leader", "display_name", "Leader")),
                Map.of("leader", Map.of("role", "leader"),
                        "worker", Map.of("role", "teammate", "transport_type", "local")), Map.of());
        Path checkpointDirectory = temporaryDirectory.resolve("resume-checkpoints");
        new FileTeamRunRepository(checkpointDirectory).save(new TeamRunSnapshot(TeamRunCoordinator.SCHEMA_VERSION, session.sessionId(),
                "user", "resume-team", "old-request", "old-revision", previousState, System.currentTimeMillis(),
                Map.of(), Map.of("resume-task", new TeamRunRepository.TaskSnapshot(
                        "resume-task", "Resume", "finish after restart", previousState.equals("failed") ? "failed" : "pending", "worker", List.of(),
                        System.currentTimeMillis()),
                        "dependent", new TeamRunRepository.TaskSnapshot("dependent", "Verify", "verify after build",
                                "blocked", "worker", List.of("resume-task"), System.currentTimeMillis()))));
        FileTeamRunRepository repository = new FileTeamRunRepository(checkpointDirectory);
        ResumeTransport transport = new ResumeTransport();

        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("resume-skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(repository);
                CoreTeamToolsAdapter core = new CoreTeamToolsAdapter();
                ScopedTeamToolRuntime tools = new ScopedTeamToolRuntime(runs, entities, core);
                TeamConversationService conversations = new TeamConversationService(entities, runs, sessions,
                        skills, transport, null, new RosterTeamExecutionPlanner(), tools)) {
            TeamMemberTransport.Outcome result = conversations.chat(session, "resume-request", "web",
                    "continue", ignored -> { }).get(2, TimeUnit.SECONDS);

            assertThat(result.state()).isEqualTo("completed");
            assertThat(transport.members.stream().filter("worker"::equals).count()).isEqualTo(2);
            TeamRunSnapshot restored = repository.get("resume-team", session.sessionId()).orElseThrow();
            assertThat(restored.state()).isEqualTo("completed");
            assertThat(restored.tasks().get("resume-task").status()).isEqualTo("completed");
            assertThat(restored.tasks().get("dependent").status()).isEqualTo("completed");
            assertThat(core.activeBackendCount()).isZero();
        }
    }

    private static final class ScriptedTransport implements TeamMemberTransport {
        private final ScopedTeamToolRuntime tools;
        private final AtomicInteger leaderCalls = new AtomicInteger();
        private final Map<String, Integer> invocationsByMember = new java.util.concurrent.ConcurrentHashMap<>();
        private final List<String> taskOrder = java.util.Collections.synchronizedList(new ArrayList<>());
        private final List<String> mailboxPrompts = java.util.Collections.synchronizedList(new ArrayList<>());
        private final List<String> reviewPrompts = java.util.Collections.synchronizedList(new ArrayList<>());
        private final List<Map<String, Object>> invocationMetadata =
                java.util.Collections.synchronizedList(new ArrayList<>());

        private ScriptedTransport(ScopedTeamToolRuntime tools) {
            this.tools = tools;
        }

        @Override
        public String type() {
            return "scripted";
        }

        @Override
        public CompletableFuture<Outcome> invoke(Request request, EventSink events) {
            invocationsByMember.merge(request.memberId(), 1, Integer::sum);
            invocationMetadata.add(request.metadata());
            String executionId = request.sessionId() + "-team-" + request.memberId();
            var scope = tools.openScope(executionId, request.sessionId(), request.teamId(), request.memberId(),
                    String.valueOf(request.metadata().getOrDefault("member_role", "teammate")),
                    request.permissions());
            CompletableFuture<Outcome> result = new CompletableFuture<>();
            try {
                if ("leader".equals(request.memberId()) && leaderCalls.incrementAndGet() == 1) {
                    tools.spawnTeammate(executionId,
                            new MemberDraft("worker-a", "Worker A", "First stage", "", ""));
                    tools.spawnTeammate(executionId,
                            new MemberDraft("worker-b", "Worker B", "Second stage", "", ""));
                    tools.spawnTeammate(executionId,
                            new MemberDraft("worker-mail", "Mailbox Worker", "Mailbox stage", "", ""));
                    tools.createTasks(executionId, List.of(
                            new TaskDraft("task-b", "Second", "Run after task A", "worker-b", List.of("task-a")),
                            new TaskDraft("task-a", "First", "Run first", "worker-a", List.of())));
                    tools.sendMessage(executionId, new MessageDraft(List.of("worker-mail"),
                            "start independently", "mailbox trigger", false));
                    result.complete(new Outcome("completed", "leader delegated work", "", "", ""));
                } else if ("leader".equals(request.memberId())) {
                    assertThat(request.prompt()).contains("Team completion review", "worker-a", "worker-b");
                    reviewPrompts.add(request.prompt());
                    result.complete(new Outcome("completed", "leader accepted both reports", "", "", ""));
                } else {
                    if (request.prompt().contains("# Team mailbox")) {
                        mailboxPrompts.add(request.prompt());
                    } else {
                        taskOrder.add(request.parentTaskId());
                    }
                    tools.sendMessage(executionId, new MessageDraft(List.of("leader"),
                            request.memberId() + " finished " + request.parentTaskId(), "completed", false));
                    result.complete(new Outcome("completed", request.memberId() + " result", "", "", ""));
                }
            } catch (RuntimeException error) {
                result.completeExceptionally(error);
            }
            result.whenComplete((ignored, error) -> scope.close());
            return result;
        }
    }

    private static final class BlockingTransport implements TeamMemberTransport {
        private final CompletableFuture<Outcome> future = new CompletableFuture<>();
        private volatile Request request;

        @Override
        public CompletableFuture<Outcome> invoke(Request request, EventSink events) {
            this.request = request;
            return future;
        }

        @Override
        public String type() {
            return "local";
        }
    }

    private static final class ConcurrentCodeTransport implements TeamMemberTransport {
        private final Map<String, CompletableFuture<Outcome>> workerFutures =
                new java.util.concurrent.ConcurrentHashMap<>();
        private final List<String> workerMembers = java.util.Collections.synchronizedList(new ArrayList<>());
        private final List<Map<String, Object>> invocationMetadata =
                java.util.Collections.synchronizedList(new ArrayList<>());
        private final AtomicInteger inFlight = new AtomicInteger();
        private final AtomicInteger maxInFlight = new AtomicInteger();

        @Override
        public CompletableFuture<Outcome> invoke(Request request, EventSink events) {
            invocationMetadata.add(request.metadata());
            if ("leader".equals(request.memberId())) {
                return CompletableFuture.completedFuture(new Outcome(
                        "completed", "leader accepted parallel changes", "", "", ""));
            }
            workerMembers.add(request.memberId());
            CompletableFuture<Outcome> future = new CompletableFuture<>();
            workerFutures.put(request.memberId(), future);
            int active = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(active, Math::max);
            future.whenComplete((ignored, error) -> inFlight.decrementAndGet());
            if (workerFutures.size() == 2) {
                workerFutures.forEach((member, pending) -> pending.complete(new Outcome(
                        "completed", member + " completed code task", "", "", "")));
            }
            return future;
        }

        @Override
        public String type() {
            return "local";
        }
    }

    private static final class ResumeTransport implements TeamMemberTransport {
        private final List<String> members = java.util.Collections.synchronizedList(new ArrayList<>());

        @Override
        public CompletableFuture<Outcome> invoke(Request request, EventSink events) {
            members.add(request.memberId());
            String result = request.prompt().contains("Team completion review")
                    ? "reviewed restored work" : request.memberId() + " resumed";
            return CompletableFuture.completedFuture(new Outcome("completed", result, "", "", ""));
        }

        @Override
        public String type() {
            return "local";
        }
    }

    private static final class MemoryRepository implements TeamRunRepository {
        private volatile TeamRunSnapshot latest;

        @Override
        public void save(TeamRunSnapshot snapshot) {
            latest = snapshot;
        }

        @Override
        public Optional<TeamRunSnapshot> get(String teamId, String sessionId) {
            return Optional.ofNullable(latest).filter(snapshot -> teamId.equals(snapshot.teamId())
                    && sessionId.equals(snapshot.sessionId()));
        }

        @Override
        public List<TeamRunSnapshot> recoverable() {
            return latest != null && "active".equals(latest.state()) ? List.of(latest) : List.of();
        }
    }
}
