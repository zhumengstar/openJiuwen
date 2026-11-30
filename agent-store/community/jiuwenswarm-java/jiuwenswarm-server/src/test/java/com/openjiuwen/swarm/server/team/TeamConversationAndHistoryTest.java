package com.openjiuwen.swarm.server.team;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.swarm.agents.harness.team.TeamKvCacheGate;
import com.openjiuwen.swarm.agents.harness.team.TeamKvCacheHooks;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamPermissionScope;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunCoordinator;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository;
import com.openjiuwen.swarm.common.session.FileSessionStore;
import com.openjiuwen.swarm.common.session.HistoryRecord;
import com.openjiuwen.swarm.common.session.SessionCreateRequest;
import com.openjiuwen.swarm.common.session.SessionMetadata;
import com.openjiuwen.swarm.server.runtime.skill.SkillManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;

class TeamConversationAndHistoryTest {
    @TempDir
    Path temporaryDirectory;

    @AfterEach
    void resetKvcGate() {
        TeamKvCacheGate.setEnabledSupplier(() -> false);
        TeamKvCacheHooks.setMemberDispatcher(null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void snapshotMergesTemplateLeaderDurableRosterAndLiveMemberState() {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("snapshot-sessions"));
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("snapshot-teams"));
        entities.write("snapshot-team", "default", Map.of(
                "leader", Map.of("member_name", "leader", "display_name", "Lead")),
                Map.of("worker", Map.of("role", "teammate", "display_name", "Worker")), Map.of());
        MemoryRepository repository = new MemoryRepository();
        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("snapshot-skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(repository);
                TeamConversationService conversations = new TeamConversationService(
                        entities, runs, sessions, skills, new CapturingTransport(), null)) {
            TeamHistoryService history = new TeamHistoryService(sessions, entities, runs, conversations);
            List<Map<String, Object>> idle = (List<Map<String, Object>>) history
                    .snapshot("session-snapshot", "snapshot-team").get("members");
            assertThat(idle).extracting(member -> member.get("member_id"))
                    .containsExactly("leader", "worker");

            runs.openRun("session-snapshot", "tenant-1", "snapshot-team", "request-1",
                    TeamPermissionScope.unrestricted(), ignored -> { });
            runs.invokeMember("session-snapshot", "snapshot-team", "leader", "request-1", "stream-1",
                    "task-1", "work", "", "", "", Set.of(), TeamPermissionScope.unrestricted(),
                    Map.of(), new CapturingTransport());
            List<Map<String, Object>> active = (List<Map<String, Object>>) history
                    .snapshot("session-snapshot", "snapshot-team").get("members");
            assertThat(active).extracting(member -> member.get("member_id"))
                    .containsExactly("leader", "worker");
            assertThat(active.stream().filter(member -> "leader".equals(member.get("member_id"))).findFirst())
                    .get().satisfies(member -> assertThat(member).containsEntry("status", "active"));
            assertThat(active.stream().filter(member -> "worker".equals(member.get("member_id"))).findFirst())
                    .get().satisfies(member -> assertThat(member).containsEntry("status", "idle"));
        }
    }

    @Test
    void snapshotHidesLegacySyntheticLeaderTask() {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("legacy-sessions"));
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("legacy-teams"));
        entities.write("legacy-team", "default", Map.of(
                "leader", Map.of("member_name", "team-leader", "display_name", "团队领导")),
                Map.of(), Map.of());
        MemoryRepository repository = new MemoryRepository();
        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("legacy-skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(repository);
                TeamConversationService conversations = new TeamConversationService(
                        entities, runs, sessions, skills, new CapturingTransport(), null)) {
            runs.openRun("legacy-session", "tenant-1", "legacy-team", "request-1",
                    TeamPermissionScope.unrestricted(), ignored -> { });
            runs.createTask("legacy-session", "legacy-team", "legacy-task", "Task for 团队领导",
                    "old prompt", "team-leader", List.of());
            runs.closeRun("legacy-session", "legacy-team");

            TeamHistoryService history = new TeamHistoryService(sessions, entities, runs, conversations);
            assertThat(history.snapshot("legacy-session", "legacy-team").get("tasks")).asList().isEmpty();
        }
    }

    @Test
    void teamChatUsesCoordinatorAndPersistsRecoverableEventsWithSkillRevision() throws Exception {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        SessionMetadata session = sessions.create(new SessionCreateRequest("token", "web", "user", "",
                "team", "work", "model", "default", "")).metadata();
        sessions.bindTeam(session.sessionId(), "alpha");
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("teams"));
        entities.write("alpha", "default", Map.of(
                "leader", Map.of("member_name", "team-leader"),
                "transport", Map.of("type", "inprocess")), Map.of(), Map.of());
        MemoryRepository repository = new MemoryRepository();
        CapturingTransport transport = new CapturingTransport();
        List<Map<String, Object>> events = java.util.Collections.synchronizedList(new ArrayList<>());
        CountDownLatch visible = new CountDownLatch(4);
        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(repository);
                TeamConversationService conversations = new TeamConversationService(
                        entities, runs, sessions, skills, transport, null)) {
            CompletableFuture<TeamMemberTransport.Outcome> result = conversations.chat(
                    sessions.get(session.sessionId()).orElseThrow(), "request-1", "web", "hello", event -> {
                        events.add(event);
                        visible.countDown();
                    });
            assertThat(transport.request.metadata()).containsEntry("team_mode", "default");
            transport.events.emit(new TeamMemberTransport.TransportEvent(
                    "team.message.delta", Map.of("content", "answer")));
            TeamHistoryService history = new TeamHistoryService(sessions, entities, runs, conversations);
            assertThat(history.publish(session.sessionId(), "alpha", "web", "external-1",
                    Map.of("type", "team.external_event", "payload", Map.of("kind", "wake"))))
                    .containsEntry("published", true);
            transport.future.complete(new TeamMemberTransport.Outcome(
                    "completed", "answer", "", "", ""));

            assertThat(result.get(1, TimeUnit.SECONDS).result()).isEqualTo("answer");
            assertThat(visible.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(events).extracting(event -> event.get("event_type"))
                    .contains("chat.delta", "team.member", "team.event");
            assertThat(events.stream().filter(event -> "team.member".equals(event.get("event_type")))
                    .map(event -> String.valueOf(((Map<?, ?>) event.get("event")).get("type"))))
                    .contains("team.member.spawned", "team.member.execution_changed");
            assertThat(repository.latest.skillRevision()).isNotBlank();
            assertThat(sessions.listHistory(session.sessionId())).allSatisfy(record ->
                    assertThat(record.role()).isEqualTo("teammate"));
        }
    }

    @Test
    void teamHistorySupportsCursorMemberFilterAndExternalEvent() {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        SessionMetadata session = sessions.create(new SessionCreateRequest("token", "web", "user", "",
                "team", "work", "model", "default", "")).metadata();
        sessions.bindTeam(session.sessionId(), "alpha");
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("teams"));
        entities.write("alpha", "default", Map.of("agents", Map.of()),
                Map.of("member-1", Map.of("name", "Researcher", "role", "human_agent"),
                        "member-2", Map.of("name", "Robot", "role", "teammate")), Map.of());
        MemoryRepository repository = new MemoryRepository();
        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(repository);
                TeamConversationService conversations = new TeamConversationService(
                        entities, runs, sessions, skills, new CapturingTransport(), null)) {
            sessions.appendHistory(session.sessionId(), HistoryRecord.teamEvent("request-1", "web", "team.member",
                    Map.of("member_id", "member-1", "event", Map.of("type", "team.member.started")),
                    0, 1.0D));
            sessions.appendHistory(session.sessionId(), HistoryRecord.teamEvent("request-1", "web", "team.member",
                    Map.of("member_id", "member-2", "event", Map.of("type", "team.member.started")),
                    1, 2.0D));
            TeamHistoryService history = new TeamHistoryService(sessions, entities, runs, conversations);

            Map<String, Object> first = history.history(session.sessionId(), 0, 1, 1024, "member-1");
            assertThat((List<?>) first.get("records")).hasSize(1);
            assertThat(first.get("has_more")).isEqualTo(false);
            assertThat(history.members(session.sessionId(), "alpha").get("members")).asList().hasSize(1);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void startsMultipleAiMembersBeforeAggregatingAndRestoresTaskBoard() throws Exception {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("parallel-sessions"));
        SessionMetadata session = sessions.create(new SessionCreateRequest("parallel-token", "web", "user", "",
                "team", "work", "model", "default", "")).metadata();
        sessions.bindTeam(session.sessionId(), "parallel");
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("parallel-teams"));
        entities.write("parallel", "default", Map.of("leader", Map.of("member_name", "alpha")),
                Map.of("alpha", Map.of("role", "leader", "transport_type", "local"),
                        "beta", Map.of("role", "teammate", "transport_type", "local")), Map.of());
        MemoryRepository repository = new MemoryRepository();
        MultiTransport transport = new MultiTransport();
        List<Map<String, Object>> events = java.util.Collections.synchronizedList(new ArrayList<>());
        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("parallel-skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(repository);
                TeamConversationService conversations = new TeamConversationService(
                        entities, runs, sessions, skills, transport, null)) {
            CompletableFuture<TeamMemberTransport.Outcome> result = conversations.chat(
                    sessions.get(session.sessionId()).orElseThrow(), "request-parallel", "web", "compare",
                    Map.of("team_plan", List.of(
                            Map.of("task_id", "alpha-task", "assignee", "alpha"),
                            Map.of("task_id", "beta-task", "assignee", "beta"))),
                    events::add);

            assertThat(transport.futures).containsOnlyKeys("alpha", "beta");
            assertThat(result).isNotDone();
            transport.complete("beta", "beta answer");
            assertThat(result).isNotDone();
            transport.complete("alpha", "alpha answer");

            assertThat(result.get(1, TimeUnit.SECONDS).result())
                    .contains("## alpha", "alpha answer", "## beta", "beta answer");
            TeamHistoryService history = new TeamHistoryService(sessions, entities, runs, conversations);
            assertThat(history.snapshot(session.sessionId(), "parallel").get("tasks")).asList().hasSize(2);
            assertThat(((List<Map<String, Object>>) history.snapshot(
                    session.sessionId(), "parallel").get("tasks")))
                    .allSatisfy(task -> assertThat(task).containsEntry("status", "completed"));
            assertThat(events).extracting(event -> event.get("event_type")).contains("team.task");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void defaultTurnInvokesOnlyLeaderWithoutCreatingSyntheticTaskBoardEntry() throws Exception {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("leader-sessions"));
        SessionMetadata session = sessions.create(new SessionCreateRequest("leader-token", "web", "user", "",
                "team", "work", "model", "default", "")).metadata();
        sessions.bindTeam(session.sessionId(), "leader-team");
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("leader-teams"));
        entities.write("leader-team", "default", Map.of(
                        "leader", Map.of("member_name", "leader", "display_name", "团队领导")),
                Map.of("leader", Map.of("role", "leader", "transport_type", "local"),
                        "worker", Map.of("role", "teammate", "transport_type", "local")), Map.of());
        MultiTransport transport = new MultiTransport();
        List<Map<String, Object>> events = java.util.Collections.synchronizedList(new ArrayList<>());
        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("leader-skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(new MemoryRepository());
                TeamConversationService conversations = new TeamConversationService(
                        entities, runs, sessions, skills, transport, null)) {
            CompletableFuture<TeamMemberTransport.Outcome> result = conversations.chat(
                    sessions.get(session.sessionId()).orElseThrow(), "request-leader", "web", "coordinate",
                    events::add);

            assertThat(transport.futures).containsOnlyKeys("leader");
            transport.complete("leader", "done");
            assertThat(result.get(1, TimeUnit.SECONDS).result()).isEqualTo("done");

            TeamHistoryService history = new TeamHistoryService(sessions, entities, runs, conversations);
            Map<String, Object> snapshot = history.snapshot(session.sessionId(), "leader-team");
            assertThat((List<Map<String, Object>>) snapshot.get("members"))
                    .extracting(member -> member.get("member_id"))
                    .containsExactly("leader", "worker");
            assertThat((List<?>) snapshot.get("tasks")).isEmpty();
            assertThat(events).extracting(event -> event.get("event_type")).doesNotContain("team.task");
        }
    }

    @Test
    void dependencyPlanRunsIndependentLayersConcurrentlyAndDependentsAfterCompletion() throws Exception {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("dependency-sessions"));
        SessionMetadata session = sessions.create(new SessionCreateRequest("dependency-token", "web", "user", "",
                "team", "work", "model", "default", "")).metadata();
        sessions.bindTeam(session.sessionId(), "dependency-team");
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("dependency-teams"));
        entities.write("dependency-team", "default", Map.of("leader", Map.of("member_name", "alpha")),
                Map.of("alpha", Map.of("role", "leader", "transport_type", "local"),
                        "beta", Map.of("role", "teammate", "transport_type", "local")), Map.of());
        MultiTransport transport = new MultiTransport();
        Map<String, Object> options = Map.of("team_plan", List.of(
                Map.of("task_id", "second", "assignee", "beta", "dependencies", List.of("first")),
                Map.of("task_id", "first", "assignee", "alpha")));
        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("dependency-skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(new MemoryRepository());
                TeamConversationService conversations = new TeamConversationService(
                        entities, runs, sessions, skills, transport, null)) {
            CompletableFuture<TeamMemberTransport.Outcome> result = conversations.chat(
                    sessions.get(session.sessionId()).orElseThrow(), "request-dependency", "web", "work",
                    options, ignored -> { });

            assertThat(transport.futures).containsOnlyKeys("alpha");
            transport.complete("alpha", "first done");
            assertThat(transport.futures).containsKeys("alpha", "beta");
            transport.complete("beta", "second done");
            assertThat(result.get(1, TimeUnit.SECONDS).state()).isEqualTo("completed");
        }
    }

    @Test
    void humanMemberCompletesWaitingTaskThroughRealtimeEntry() throws Exception {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("human-sessions"));
        SessionMetadata session = sessions.create(new SessionCreateRequest("human-token", "web", "operator", "",
                "team", "work", "model", "default", "")).metadata();
        sessions.bindTeam(session.sessionId(), "mixed");
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("human-teams"));
        entities.write("mixed", "default", Map.of("leader", Map.of("member_name", "robot")),
                Map.of("robot", Map.of("role", "leader", "transport_type", "local"),
                        "reviewer", Map.of("role", "human_agent")), Map.of());
        MultiTransport transport = new MultiTransport();
        Map<String, Object> options = Map.of("team_plan", List.of(
                Map.of("task_id", "ai-task", "assignee", "robot", "content", "draft"),
                Map.of("task_id", "human-task", "assignee", "reviewer", "content", "approve")));
        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("human-skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(new MemoryRepository());
                TeamConversationService conversations = new TeamConversationService(
                        entities, runs, sessions, skills, transport, null)) {
            CompletableFuture<TeamMemberTransport.Outcome> result = conversations.chat(
                    sessions.get(session.sessionId()).orElseThrow(), "request-human", "web", "prepare", options,
                    ignored -> { });
            transport.complete("robot", "draft ready");

            assertThat(result).isNotDone();
            TeamHistoryService history = new TeamHistoryService(sessions, entities, runs, conversations);
            assertThat(history.humanMessage(session.sessionId(), "mixed", "web", "human-response",
                    "operator", "reviewer", "approved", false)).containsEntry("accepted", true);
            assertThat(result.get(1, TimeUnit.SECONDS).result()).contains("draft ready", "approved");
            assertThat((List<?>) history.history(session.sessionId(), 0, 100, 65536, "reviewer").get("records"))
                    .anySatisfy(record -> assertThat(String.valueOf(record)).contains("team.message.direct"));
        }
    }

    @Test
    void memberSpawnPrefetchesAndSuccessfulFinishOffloadsWhenAffinityEnabled() throws Exception {
        TeamKvCacheGate.setEnabledSupplier(() -> true);
        List<String> signals = java.util.Collections.synchronizedList(new ArrayList<>());
        TeamKvCacheHooks.setMemberDispatcher((action, sessionId, teamName, memberId) -> {
            signals.add(action + ":" + sessionId + ":" + teamName + ":" + memberId);
            return CompletableFuture.completedFuture(true);
        });
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("kvc-sessions"));
        SessionMetadata session = sessions.create(new SessionCreateRequest("kvc-token", "web", "user", "",
                "team", "work", "model", "default", "")).metadata();
        sessions.bindTeam(session.sessionId(), "kvc-alpha");
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("kvc-teams"));
        entities.write("kvc-alpha", "default", Map.of(
                "leader", Map.of("member_name", "team-leader"),
                "transport", Map.of("type", "inprocess")), Map.of(), Map.of());
        MemoryRepository repository = new MemoryRepository();
        CapturingTransport transport = new CapturingTransport();
        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("kvc-skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(repository);
                TeamConversationService conversations = new TeamConversationService(
                        entities, runs, sessions, skills, transport, null)) {
            CompletableFuture<TeamMemberTransport.Outcome> result = conversations.chat(
                    sessions.get(session.sessionId()).orElseThrow(), "request-1", "web", "hello",
                    ignored -> { });
            assertThat(signals).anySatisfy(signal ->
                    assertThat(signal).isEqualTo("PREFETCH:" + session.sessionId() + ":kvc-alpha:team-leader"));

            transport.future.complete(new TeamMemberTransport.Outcome("completed", "answer", "", "", ""));

            assertThat(result.get(1, TimeUnit.SECONDS).result()).isEqualTo("answer");
            assertThat(signals).anySatisfy(signal ->
                    assertThat(signal).isEqualTo("OFFLOAD:" + session.sessionId() + ":kvc-alpha:team-leader"));
        }
    }

    @Test
    void failedMemberFinishEvictsWhenAffinityEnabled() throws Exception {
        TeamKvCacheGate.setEnabledSupplier(() -> true);
        List<String> signals = java.util.Collections.synchronizedList(new ArrayList<>());
        TeamKvCacheHooks.setMemberDispatcher((action, sessionId, teamName, memberId) -> {
            signals.add(action + ":" + sessionId + ":" + teamName + ":" + memberId);
            return CompletableFuture.completedFuture(true);
        });
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("kvc-fail-sessions"));
        SessionMetadata session = sessions.create(new SessionCreateRequest("kvc-fail-token", "web", "user", "",
                "team", "work", "model", "default", "")).metadata();
        sessions.bindTeam(session.sessionId(), "kvc-beta");
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("kvc-fail-teams"));
        entities.write("kvc-beta", "default", Map.of(
                "leader", Map.of("member_name", "team-leader"),
                "transport", Map.of("type", "inprocess")), Map.of(), Map.of());
        MemoryRepository repository = new MemoryRepository();
        CapturingTransport transport = new CapturingTransport();
        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("kvc-fail-skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(repository);
                TeamConversationService conversations = new TeamConversationService(
                        entities, runs, sessions, skills, transport, null)) {
            CompletableFuture<TeamMemberTransport.Outcome> result = conversations.chat(
                    sessions.get(session.sessionId()).orElseThrow(), "request-1", "web", "hello",
                    ignored -> { });
            transport.future.complete(new TeamMemberTransport.Outcome(
                    "failed", "", "", "TEAM_MEMBER_FAILED", "boom"));

            assertThat(result.get(1, TimeUnit.SECONDS).state()).isEqualTo("failed");
            assertThat(signals).anySatisfy(signal ->
                    assertThat(signal).isEqualTo("EVICT:" + session.sessionId() + ":kvc-beta:team-leader"));
        }
    }

    @Test
    void memberKvcSignalsSkippedWhenAffinityGateIsOff() throws Exception {
        List<String> signals = java.util.Collections.synchronizedList(new ArrayList<>());
        TeamKvCacheHooks.setMemberDispatcher((action, sessionId, teamName, memberId) -> {
            signals.add(action + ":" + sessionId + ":" + teamName + ":" + memberId);
            return CompletableFuture.completedFuture(true);
        });
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("kvc-off-sessions"));
        SessionMetadata session = sessions.create(new SessionCreateRequest("kvc-off-token", "web", "user", "",
                "team", "work", "model", "default", "")).metadata();
        sessions.bindTeam(session.sessionId(), "kvc-gamma");
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("kvc-off-teams"));
        entities.write("kvc-gamma", "default", Map.of(
                "leader", Map.of("member_name", "team-leader"),
                "transport", Map.of("type", "inprocess")), Map.of(), Map.of());
        MemoryRepository repository = new MemoryRepository();
        CapturingTransport transport = new CapturingTransport();
        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("kvc-off-skills"));
                TeamRunCoordinator runs = new TeamRunCoordinator(repository);
                TeamConversationService conversations = new TeamConversationService(
                        entities, runs, sessions, skills, transport, null)) {
            CompletableFuture<TeamMemberTransport.Outcome> result = conversations.chat(
                    sessions.get(session.sessionId()).orElseThrow(), "request-1", "web", "hello",
                    ignored -> { });
            transport.future.complete(new TeamMemberTransport.Outcome("completed", "answer", "", "", ""));

            assertThat(result.get(1, TimeUnit.SECONDS).result()).isEqualTo("answer");
            assertThat(signals).isEmpty();
        }
    }

    private static final class CapturingTransport implements TeamMemberTransport {
        private final CompletableFuture<Outcome> future = new CompletableFuture<>();
        private EventSink events;
        private Request request;

        @Override
        public CompletableFuture<Outcome> invoke(Request request, EventSink events) {
            this.request = request;
            this.events = events;
            return future;
        }

        @Override
        public String type() {
            return "local";
        }
    }

    private static final class MultiTransport implements TeamMemberTransport {
        private final Map<String, CompletableFuture<Outcome>> futures = new ConcurrentHashMap<>();

        @Override
        public CompletableFuture<Outcome> invoke(Request request, EventSink events) {
            CompletableFuture<Outcome> future = new CompletableFuture<>();
            if (futures.putIfAbsent(request.memberId(), future) != null) {
                return CompletableFuture.failedFuture(new IllegalStateException("duplicate member invocation"));
            }
            return future;
        }

        @Override
        public String type() {
            return "local";
        }

        private void complete(String memberId, String result) {
            futures.get(memberId).complete(new Outcome("completed", result, "", "", ""));
        }
    }

    private static final class MemoryRepository implements TeamRunRepository {
        private TeamRunSnapshot latest;

        @Override
        public void save(TeamRunSnapshot snapshot) {
            latest = snapshot;
        }

        @Override
        public Optional<TeamRunSnapshot> get(String teamId, String sessionId) {
            return Optional.ofNullable(latest);
        }

        @Override
        public List<TeamRunSnapshot> recoverable() {
            return List.of();
        }
    }
}
