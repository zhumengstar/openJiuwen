package com.openjiuwen.swarm.agents.harness.team.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport.Outcome;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport.Request;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport.TransportEvent;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunCoordinator.TeamEvent;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.TeamRunSnapshot;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository.TaskSnapshot;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

class TeamRunCoordinatorTest {
    @Test
    void failedRunRestoresWholeTaskGraphWithoutReopeningExplicitCancellation() {
        MemoryRepository repository = new MemoryRepository();
        Map<String, TaskSnapshot> tasks = new java.util.LinkedHashMap<>();
        for (String status : List.of("pending", "blocked", "in_progress", "in_review", "failed", "completed", "cancelled")) {
            tasks.put(status, new TaskSnapshot(status, status, "work", status, "worker",
                    status.equals("blocked") ? List.of("failed") : List.of(), 1L));
        }
        repository.latest = new TeamRunSnapshot(TeamRunCoordinator.SCHEMA_VERSION, "session", "tenant",
                "team", "old", "revision", "failed", 1L, Map.of(), tasks);
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(repository)) {
            coordinator.openRun("session", "tenant", "team", "retry", scope(Set.of()), ignored -> { });
            var restored = coordinator.snapshot("session", "team").orElseThrow().tasks();
            assertThat(restored.keySet()).isEqualTo(tasks.keySet());
            for (String id : List.of("pending", "in_progress", "in_review", "failed")) {
                assertThat(restored.get(id).status()).isEqualTo("pending");
            }
            assertThat(restored.get("blocked").dependencies()).containsExactly("failed");
            assertThat(restored.get("blocked").status()).isEqualTo("blocked");
            assertThat(restored.get("completed").status()).isEqualTo("completed");
            assertThat(restored.get("cancelled").status()).isEqualTo("cancelled");
        }
    }

    @Test
    void unfinishedTaskPreventsCompletedSnapshotAndExplicitCompletion() {
        MemoryRepository repository = new MemoryRepository();
        CapturingTransport transport = new CapturingTransport();
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(repository)) {
            coordinator.openRun("session", "tenant", "team", "owner", scope(Set.of()), event -> { });
            coordinator.createTask("session", "team", "task", "Build", "Build", "worker", List.of());
            coordinator.invokeMember("session", "team", "worker", "request", "stream", "parent",
                    "build", "", "", "", Set.of(), scope(Set.of()), Map.of(), transport);
            transport.future.complete(new Outcome("completed", "claimed success", "", "", ""));
            assertThat(repository.latest.state()).isEqualTo("active");
            assertThatThrownBy(() -> coordinator.finishRun("session", "team", "completed"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("unfinished tasks");
            assertThat(coordinator.finishRun("session", "team", "failed")).isTrue();
            assertThat(repository.latest.state()).isEqualTo("failed");
        }
    }

    @Test
    void transportFailureEmitsCorrelatedSafeDiagnostic() {
        MemoryRepository repository = new MemoryRepository();
        CapturingTransport transport = new CapturingTransport();
        List<TeamEvent> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(repository)) {
            coordinator.openRun("session", "tenant", "team", "owner", scope(Set.of()), events::add);
            var result = coordinator.invokeMember("session", "team", "worker", "request", "stream", "parent",
                    "build", "", "", "", Set.of(), scope(Set.of()), Map.of(), transport);
            transport.future.completeExceptionally(new java.util.concurrent.CompletionException(
                    new IllegalStateException("access denied /home/private/project token=secret-value\nretry")));
            assertThat(result).isCompletedExceptionally();
            assertThatThrownBy(() -> coordinator.finishRun("session", "team", "completed"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("unsuccessful members");
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(2)).untilAsserted(() ->
                    assertThat(events).filteredOn(event -> event.type().equals("team.member.failed"))
                            .singleElement().satisfies(event -> {
                                assertThat(event.requestId()).isEqualTo("request");
                                assertThat(event.payload()).containsEntry("code", "TRANSPORT_FAILED")
                                        .containsEntry("error_type", "IllegalStateException");
                                assertThat(event.payload().get("error").toString()).contains("access denied")
                                        .doesNotContain("/home/private", "secret-value", "\n");
                            }));
        }
    }
    @Test
    void preservesMemberOrderingIdentityAndNarrowedPermissions() throws Exception {
        MemoryRepository repository = new MemoryRepository();
        List<TeamEvent> events = java.util.Collections.synchronizedList(new ArrayList<>());
        CountDownLatch received = new CountDownLatch(4);
        CapturingTransport transport = new CapturingTransport();
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(repository, 4)) {
            coordinator.openRun("session-1", "tenant-1", "team-1", "owner-1", "skills-rev",
                    scope(Set.of("read")), event -> {
                        events.add(event);
                        received.countDown();
                    });

            CompletableFuture<Outcome> outcome = coordinator.invokeMember("session-1", "team-1", "researcher",
                    "request-1", "stream-1", "parent-task-1", "find facts", "remote-researcher", "context-1",
                    "", Set.of("research"), scope(Set.of("read", "shell")),
                    Map.of("api_token", "must-not-leak", "trace", "safe"), transport);
            transport.events.emit(new TransportEvent("team.message.delta", Map.of("content", "one")));
            transport.events.emit(new TransportEvent("team.message.delta", Map.of("content", "two")));
            transport.future.complete(new Outcome("completed", "done", "remote-task-1", "", ""));

            assertThat(outcome.get(1, TimeUnit.SECONDS).result()).isEqualTo("done");
            assertThat(received.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(transport.request.permissions().tools()).containsExactly("read");
            assertThat(transport.request.metadata()).containsEntry("trace", "safe").doesNotContainKey("api_token");
            assertThat(events).extracting(TeamEvent::sequence).containsExactly(1L, 2L, 3L, 4L);
            assertThat(events).allSatisfy(event -> {
                assertThat(event.sessionId()).isEqualTo("session-1");
                assertThat(event.tenantId()).isEqualTo("tenant-1");
                assertThat(event.teamId()).isEqualTo("team-1");
                assertThat(event.memberId()).isEqualTo("researcher");
                assertThat(event.parentTaskId()).isEqualTo("parent-task-1");
                assertThat(event.requestId()).isEqualTo("request-1");
                assertThat(event.streamId()).isEqualTo("stream-1");
            });
            assertThat(repository.latest.state()).isEqualTo("completed");
            assertThat(repository.latest.skillRevision()).isEqualTo("skills-rev");
            assertThat(repository.latest.members().get("researcher").remoteTaskId()).isEqualTo("remote-task-1");
        }
    }

    @Test
    void propagatesCancellationAndNeverInvokesFallbackTransport() {
        MemoryRepository repository = new MemoryRepository();
        CapturingTransport remote = new CapturingTransport();
        CapturingTransport fallback = new CapturingTransport();
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(repository)) {
            coordinator.openRun("session-1", "tenant-1", "team-1", "owner-1", scope(Set.of("read")), event -> { });
            CompletableFuture<Outcome> outcome = coordinator.invokeMember("session-1", "team-1", "member-1",
                    "request-1", "stream-1", "parent-1", "work", "remote", "", "", Set.of(),
                    scope(Set.of("read")), Map.of(), remote);

            assertThat(coordinator.cancelMember("session-1", "team-1", "member-1")).isTrue();
            assertThat(remote.future).isCancelled();
            assertThat(outcome).isCompletedExceptionally();
            assertThat(fallback.invocations).isZero();
            assertThat(coordinator.closeRun("session-1", "team-1")).isTrue();
            assertThat(coordinator.closeRun("session-1", "team-1")).isFalse();
        }
    }

    @Test
    void completingRunClosesListenersWithoutReclassifyingMembersAsCancelled() {
        MemoryRepository repository = new MemoryRepository();
        CapturingTransport transport = new CapturingTransport();
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(repository)) {
            coordinator.openRun("completed-session", "tenant", "team", "owner", scope(Set.of("read")), event -> { });
            coordinator.invokeMember("completed-session", "team", "listener", "request", "stream", "parent",
                    "work", "", "", "", Set.of(), scope(Set.of("read")), Map.of(), transport);
            assertThat(coordinator.finishRun("completed-session", "team", "completed")).isTrue();
            assertThat(transport.future).isCancelled();
            assertThat(repository.latest.members().get("listener").state()).isEqualTo("completed");
            assertThat(coordinator.isActive("completed-session", "team")).isFalse();
            coordinator.openRun("completed-session", "tenant", "team", "next-owner", scope(Set.of("read")), event -> { });
            assertThat(coordinator.snapshot("completed-session", "team").orElseThrow()
                    .members().get("listener").state()).isEqualTo("completed");
        }
    }

    @Test
    void rejectsSecondLifecycleForSameMember() {
        MemoryRepository repository = new MemoryRepository();
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(repository)) {
            coordinator.openRun("session-1", "tenant-1", "team-1", "owner-1", scope(Set.of("read")), event -> { });
            coordinator.invokeMember("session-1", "team-1", "member-1", "request-1", "stream-1", "parent-1",
                    "work", "remote", "", "", Set.of(), scope(Set.of("read")), Map.of(),
                    new CapturingTransport());

            assertThatThrownBy(() -> coordinator.invokeMember("session-1", "team-1", "member-1", "request-2",
                    "stream-2", "parent-1", "duplicate", "remote", "", "", Set.of(),
                    scope(Set.of("read")), Map.of(), new CapturingTransport()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("lifecycle");
        }
    }

    @Test
    void resumesInputRequiredRemoteMemberWithContextAndMonotonicSequence() throws Exception {
        MemoryRepository repository = new MemoryRepository();
        List<TeamEvent> events = java.util.Collections.synchronizedList(new ArrayList<>());
        CountDownLatch received = new CountDownLatch(5);
        CapturingTransport first = new CapturingTransport();
        CapturingTransport resumed = new CapturingTransport();
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(repository)) {
            coordinator.openRun("session-1", "tenant-1", "team-1", "owner-1", scope(Set.of("read")), event -> {
                events.add(event);
                received.countDown();
            });
            coordinator.invokeMember("session-1", "team-1", "member-1", "request-1", "stream-1", "parent-1",
                    "first", "remote", "", "", Set.of(), scope(Set.of("read")), Map.of(), first);
            first.events.emit(new TransportEvent("team.member.status",
                    Map.of("remote_context_id", "context-1", "remote_task_id", "task-1")));
            first.future.complete(new Outcome("input_required", "need input", "task-1", "", ""));

            coordinator.invokeMember("session-1", "team-1", "member-1", "request-2", "stream-2", "parent-1",
                    "answer", "remote", "", "", Set.of(), scope(Set.of("read")), Map.of(), resumed);
            assertThat(resumed.request.remoteContextId()).isEqualTo("context-1");
            assertThat(resumed.request.remoteTaskId()).isEqualTo("task-1");
            resumed.future.complete(new Outcome("completed", "done", "task-1", "", ""));

            assertThat(received.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(events).extracting(TeamEvent::sequence).containsExactly(1L, 2L, 3L, 4L, 5L);
            assertThat(events).extracting(TeamEvent::type).contains("team.member.resumed");
            assertThat(repository.latest.state()).isEqualTo("completed");
            assertThat(repository.latest.members().get("member-1").remoteContextId()).isEqualTo("context-1");
        }
    }

    @Test
    void marksAbandonedSnapshotsAsDeterministicFailure() {
        MemoryRepository repository = new MemoryRepository();
        repository.latest = new TeamRunSnapshot(1, "session-1", "tenant-1", "team-1", "owner-1", "active",
                System.currentTimeMillis(), Map.of("member-1", new TeamRunRepository.MemberSnapshot(
                        "member-1", "a2a", "active", "request-1", "stream-1", 3, "remote", "ctx", "task", "")));

        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(repository)) {
            assertThat(coordinator.markAbandonedRunsFailed()).isEqualTo(1);
        }

        assertThat(repository.latest.state()).isEqualTo("failed");
        assertThat(repository.latest.members().get("member-1").terminalErrorCode()).isEqualTo("SERVER_RESTARTED");
    }

    @Test
    void rejectsNullTransportOutcomeAsDeterministicFailure() {
        MemoryRepository repository = new MemoryRepository();
        CapturingTransport transport = new CapturingTransport();
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(repository)) {
            coordinator.openRun("session-1", "tenant-1", "team-1", "owner-1",
                    scope(Set.of("read")), ignored -> { });
            CompletableFuture<Outcome> result = coordinator.invokeMember("session-1", "team-1", "member-1",
                    "request-1", "stream-1", "parent-1", "work", "remote", "", "", Set.of(),
                    scope(Set.of("read")), Map.of(), transport);

            transport.future.complete(null);

            assertThat(result).isCompletedExceptionally();
            assertThat(repository.latest.state()).isEqualTo("failed");
            assertThat(repository.latest.members().get("member-1").terminalErrorCode())
                    .isEqualTo("TRANSPORT_INVALID");
        }
    }

    @Test
    void maintainsDynamicTaskBoardAndRejectsIllegalTransitions() {
        MemoryRepository repository = new MemoryRepository();
        List<TeamEvent> events = java.util.Collections.synchronizedList(new ArrayList<>());
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(repository)) {
            coordinator.openRun("session-1", "tenant-1", "team-1", "owner-1",
                    scope(Set.of("read")), events::add);
            TaskSnapshot created = coordinator.createTask("session-1", "team-1", "task-1",
                    "Research", "Find evidence", "researcher", List.of());
            coordinator.transitionTask("session-1", "team-1", "task-1", "in_progress");
            TaskSnapshot completed = coordinator.transitionTask(
                    "session-1", "team-1", "task-1", "completed");

            assertThat(created.status()).isEqualTo("pending");
            assertThat(completed.status()).isEqualTo("completed");
            assertThat(coordinator.snapshot("session-1", "team-1").orElseThrow().tasks())
                    .containsEntry("task-1", completed);
            assertThatThrownBy(() -> coordinator.transitionTask(
                    "session-1", "team-1", "task-1", "in_progress"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("illegal");
            coordinator.finishRun("session-1", "team-1", "completed");
            coordinator.openRun("session-1", "tenant-1", "team-1", "next-owner",
                    scope(Set.of("read")), events::add);
            assertThat(coordinator.snapshot("session-1", "team-1").orElseThrow().tasks())
                    .containsEntry("task-1", completed);
        }
        assertThat(events).extracting(TeamEvent::type).containsOnly("team.task");
        assertThat(events).extracting(event -> event.payload().get("type"))
                .containsExactly("team.task.created", "team.task.started", "team.task.completed");
    }

    @Test
    void drainsInterleavedMemberEventsBeforeRepeatedCloseReturns() throws Exception {
        MemoryRepository repository = new MemoryRepository();
        List<TeamEvent> events = java.util.Collections.synchronizedList(new ArrayList<>());
        CountDownLatch received = new CountDownLatch(6);
        CapturingTransport first = new CapturingTransport();
        CapturingTransport second = new CapturingTransport();
        TeamRunCoordinator coordinator = new TeamRunCoordinator(repository, 2);
        coordinator.openRun("session-1", "tenant-1", "team-1", "owner-1",
                scope(Set.of("read")), event -> {
                    events.add(event);
                    received.countDown();
                });
        coordinator.invokeMember("session-1", "team-1", "first", "request-1", "stream-1", "parent-1",
                "one", "remote-first", "", "", Set.of(), scope(Set.of("read")), Map.of(), first);
        coordinator.invokeMember("session-1", "team-1", "second", "request-2", "stream-2", "parent-1",
                "two", "remote-second", "", "", Set.of(), scope(Set.of("read")), Map.of(), second);
        first.events.emit(new TransportEvent("team.message.delta", Map.of("content", "a")));
        second.events.emit(new TransportEvent("team.message.delta", Map.of("content", "b")));

        assertThat(coordinator.closeRun("session-1", "team-1")).isTrue();
        assertThat(coordinator.closeRun("session-1", "team-1")).isFalse();
        assertThat(received.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(events.subList(0, 4)).extracting(TeamEvent::memberId)
                .containsExactly("first", "second", "first", "second");
        assertThat(events.stream().filter(event -> event.type().equals("team.member.cancelled")))
                .extracting(TeamEvent::memberId).containsExactlyInAnyOrder("first", "second");
        assertThat(first.future).isCancelled();
        assertThat(second.future).isCancelled();
        coordinator.close();
    }

    @Test
    void pumpSurvivesConsumerFailureAndDeliversLaterEvents() throws Exception {
        MemoryRepository repository = new MemoryRepository();
        List<TeamEvent> delivered = java.util.Collections.synchronizedList(new ArrayList<>());
        CountDownLatch firstEventSeen = new CountDownLatch(1);
        CountDownLatch secondEventSeen = new CountDownLatch(1);
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(repository, 4)) {
            coordinator.openRun("session-1", "tenant-1", "team-1", "owner-1", scope(Set.of("read")), event -> {
                if (event.sequence() == 1L) {
                    firstEventSeen.countDown();
                    throw new IllegalStateException("consumer rejected first event");
                }
                delivered.add(event);
                secondEventSeen.countDown();
            });
            coordinator.publishExternalEvent("session-1", "team-1", "request-1",
                    Map.of("type", "team.event", "payload", "first"));
            coordinator.publishExternalEvent("session-1", "team-1", "request-2",
                    Map.of("type", "team.event", "payload", "second"));

            assertThat(firstEventSeen.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(secondEventSeen.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(delivered).extracting(event -> event.payload().get("payload")).containsExactly("second");
        }
    }

    private static TeamPermissionScope scope(Set<String> tools) {
        return new TeamPermissionScope(tools, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
    }

    private static final class CapturingTransport implements TeamMemberTransport {
        private final CompletableFuture<Outcome> future = new CompletableFuture<>();
        private int invocations;
        private Request request;
        private EventSink events;

        @Override
        public CompletableFuture<Outcome> invoke(Request request, EventSink events) {
            invocations++;
            this.request = request;
            this.events = events;
            return future;
        }

        @Override
        public String type() {
            return "a2a";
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
            return latest != null && "active".equals(latest.state()) ? List.of(latest) : List.of();
        }
    }
}
