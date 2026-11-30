package com.openjiuwen.swarm.server.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport.Outcome;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport.Request;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport.TransportEvent;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamPermissionScope;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunCoordinator;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunRepository;
import com.openjiuwen.swarm.agents.harness.team.TeamModelPromptContextRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

class AgentRuntimeLocalMemberTransportTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void memberFileEventUsesTheParentConversationDownloadScope() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        try (AgentRuntimeLocalMemberTransport transport = new AgentRuntimeLocalMemberTransport(runtime)) {
            List<TransportEvent> events = new ArrayList<>();
            var result = transport.invoke(request(), events::add);
            runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("type", "tool_result",
                    "payload", Map.of("tool_name", "send_file_to_user", "tool_call_id", "member-file",
                            "raw_output", Map.of("success", true, "files", List.of(Map.of(
                                    "name", "game.html", "path", "/project/game.html",
                                    "size", 10, "mime_type", "text/html")))))));
            runtime.observer.onComplete();
            assertThat(result.get(1, TimeUnit.SECONDS).state()).isEqualTo("completed");
            assertThat(events.stream().filter(event -> "team.member.file".equals(event.type())).toList())
                    .singleElement().satisfies(event -> assertThat(String.valueOf(event.payload()))
                            .contains("session_id=session-1&path=").doesNotContain("session-1-team-member-1"));
        }
    }

    @Test
    void completionDependentCanImmediatelyReenterTheSameMemberScope() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("reentry-teams"));
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(new MemoryRepository());
                ScopedTeamToolRuntime tools = new ScopedTeamToolRuntime(coordinator, entities);
                AgentRuntimeLocalMemberTransport transport = new AgentRuntimeLocalMemberTransport(runtime, tools)) {
            var first = transport.invoke(request(), ignored -> { });
            var next = first.thenCompose(ignored -> transport.invoke(request(), event -> { }));
            runtime.observer.onComplete();
            assertThat(runtime.calls).hasValue(2);
            assertThat(next).isNotDone();
            runtime.observer.onComplete();
            assertThat(next.get(1, TimeUnit.SECONDS).state()).isEqualTo("completed");
            assertThat(tools.hasScope("session-1-team-member-1")).isFalse();
        }
    }

    @Test
    void terminalObserverSignalDoesNotReleaseScopeBeforeStreamQueryReturns() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        runtime.insideStream = observer -> {
            observer.onComplete();
            assertThat(TeamModelPromptContextRegistry.get("session-1-team-member-1")).isPresent();
        };
        try (AgentRuntimeLocalMemberTransport transport = new AgentRuntimeLocalMemberTransport(runtime)) {
            assertThat(transport.invoke(request(), ignored -> { }).get(1, TimeUnit.SECONDS).state())
                    .isEqualTo("completed");
            assertThat(TeamModelPromptContextRegistry.get("session-1-team-member-1")).isEmpty();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void secondApprovalCanBeRejectedOrCancelledWithoutReusingTheFirstAnswer(boolean cancel) throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        try (AgentRuntimeLocalMemberTransport transport = new AgentRuntimeLocalMemberTransport(runtime)) {
            List<TransportEvent> events = new java.util.concurrent.CopyOnWriteArrayList<>();
            var result = transport.invoke(request(), events::add);
            runtime.observer.onNext(permission("first"));
            runtime.observer.onComplete();
            Map<?, ?> first = (Map<?, ?>) ((List<?>) events.get(0).payload().get("questions")).get(0);
            var firstAnswer = List.of(Map.of("card_id", first.get("card_id"), "selected_options", List.of("approve")));
            assertThat(transport.submitApproval("session-1", firstAnswer)).isTrue();
            await().untilAsserted(() -> assertThat(runtime.calls.get()).isEqualTo(2));
            runtime.observer.onNext(permission("second"));
            runtime.observer.onComplete();
            assertThat(events).hasSize(2);
            assertThat(result).isNotDone();
            Map<?, ?> second = (Map<?, ?>) ((List<?>) events.get(1).payload().get("questions")).get(0);
            assertThat(second.get("card_id")).isNotEqualTo(first.get("card_id"));
            assertThat(transport.submitApproval("session-1", firstAnswer)).isFalse();
            var secondAnswer = List.of(Map.of("card_id", second.get("card_id"), "selected_options", List.of("reject")));
            if (cancel) {
                result.cancel(true);
                assertThat(transport.submitApproval("session-1", secondAnswer)).isFalse();
                assertThat(runtime.calls.get()).isEqualTo(2);
                assertThat(runtime.resetConversation).isEqualTo("session-1-team-member-1");
            } else {
                assertThat(transport.submitApproval("session-1", secondAnswer)).isTrue();
                await().untilAsserted(() -> assertThat(runtime.calls.get()).isEqualTo(3));
                assertThat(runtime.request.getMetadata()).containsEntry("runtime.remoteToolResults", Map.of("second", "reject"));
                runtime.observer.onComplete();
                assertThat(result.get(1, TimeUnit.SECONDS).state()).isEqualTo("completed");
            }
            assertThat(TeamModelPromptContextRegistry.get("session-1-team-member-1")).isEmpty();
        }
    }

    @Test
    void approvalResumesOnlyOriginalCallsOnceAndOrdinaryTextCannotApprove() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        try (AgentRuntimeLocalMemberTransport transport = new AgentRuntimeLocalMemberTransport(runtime)) {
            List<TransportEvent> events = new ArrayList<>();
            var result = transport.invoke(request(), events::add);
            QueryStreamObserver initial = runtime.observer;
            initial.onNext(permission("bash-1"));
            initial.onComplete();
            assertThat(result).isNotDone();
            assertThat(TeamModelPromptContextRegistry.get("session-1-team-member-1")).isPresent();
            assertThat(events).extracting(TransportEvent::type).containsExactly("team.member.approval");
            Map<?, ?> question = (Map<?, ?>) ((List<?>) events.get(0).payload().get("questions")).get(0);
            var answers = List.of(Map.of("card_id", question.get("card_id"),
                    "selected_options", List.of("approve")));
            assertThat(transport.submitApproval("other-session", answers)).isFalse();
            assertThat(transport.submitApproval("session-1", "continue coding")).isFalse();
            assertThat(transport.submitApproval("session-1", answers)).isTrue();
            assertThat(transport.submitApproval("session-1", answers)).isFalse();
            await().untilAsserted(() -> assertThat(runtime.calls.get()).isEqualTo(2));
            assertThat(runtime.request.getMessages()).isEmpty();
            assertThat(runtime.request.getMetadata()).containsEntry("runtime.remoteToolResults", Map.of("bash-1", "approve"));
            assertThat(runtime.request.getConversationId()).isEqualTo("session-1-team-member-1");
            runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "approved result"));
            runtime.observer.onComplete();
            assertThat(result.get(1, TimeUnit.SECONDS).state()).isEqualTo("completed");
        }
    }

    @Test
    void rejectionResumesAsRejectionAndCancellationInvalidatesCardAndClearsPendingCoreState() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        try (AgentRuntimeLocalMemberTransport transport = new AgentRuntimeLocalMemberTransport(runtime)) {
            List<TransportEvent> events = new ArrayList<>();
            var result = transport.invoke(request(), events::add);
            runtime.observer.onNext(permission("bash-denied"));
            runtime.observer.onComplete();
            Map<?, ?> question = (Map<?, ?>) ((List<?>) events.get(0).payload().get("questions")).get(0);
            var reject = List.of(Map.of("card_id", question.get("card_id"), "selected_options", List.of("reject")));
            assertThat(transport.submitApproval("session-1", reject)).isTrue();
            await().untilAsserted(() -> assertThat(runtime.calls.get()).isEqualTo(2));
            assertThat(runtime.request.getMetadata())
                    .containsEntry("runtime.remoteToolResults", Map.of("bash-denied", "reject"));
            runtime.observer.onComplete();
            assertThat(result.get(1, TimeUnit.SECONDS).state()).isEqualTo("completed");

            events.clear();
            var cancelled = transport.invoke(request(), events::add);
            runtime.observer.onNext(permission("bash-cancelled"));
            runtime.observer.onComplete();
            Map<?, ?> next = (Map<?, ?>) ((List<?>) events.get(0).payload().get("questions")).get(0);
            cancelled.cancel(true);
            assertThat(runtime.resetConversation).isEqualTo("session-1-team-member-1");
            assertThat(transport.submitApproval("session-1", List.of(Map.of(
                    "card_id", next.get("card_id"), "selected_options", List.of("approve"))))).isFalse();
            assertThat(TeamModelPromptContextRegistry.get("session-1-team-member-1")).isEmpty();
        }
    }

    private static QueryChunk permission(String callId) {
        return new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of("type", "__interaction__",
                "toolCallId", callId, "context", Map.of("source", "permission_interrupt", "tool_name", "bash")));
    }

    @Test
    void collectsAllPendingCallsBeforeOfferingOneCard() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        try (AgentRuntimeLocalMemberTransport transport = new AgentRuntimeLocalMemberTransport(runtime)) {
            List<TransportEvent> events = new ArrayList<>();
            var result = transport.invoke(request(), events::add);
            runtime.observer.onNext(permission("first"));
            runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                    "type", "permission.awaiting", "tool_call_id", "second",
                    "source", "permission_interrupt", "tool_name", "bash")));
            assertThat(events).isEmpty();
            runtime.observer.onComplete();
            assertThat(events).hasSize(1);
            assertThat(events.get(0).payload().get("tool_call_ids")).isEqualTo(List.of("first", "second"));
            Map<?, ?> question = (Map<?, ?>) ((List<?>) events.get(0).payload().get("questions")).get(0);
            assertThat(transport.submitApproval("session-1", List.of(Map.of("card_id", question.get("card_id"),
                    "selected_options", List.of("allow_once"))))).isTrue();
            await().untilAsserted(() -> assertThat(runtime.calls.get()).isEqualTo(2));
            assertThat(runtime.request.getMetadata()).containsEntry("runtime.remoteToolResults",
                    Map.of("first", "approve", "second", "approve"));
            runtime.observer.onComplete();
            assertThat(result.get(1, TimeUnit.SECONDS).state()).isEqualTo("completed");
        }
    }

    @Test
    void mapsRuntimeStreamAndCarriesOnlyDelegatedPermissionNames() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        AgentRuntimeLocalMemberTransport transport = new AgentRuntimeLocalMemberTransport(runtime);
        List<TransportEvent> events = new ArrayList<>();
        Request request = request();

        var result = transport.invoke(request, events::add);
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "llm_reasoning", "payload", Map.of("content", "think"))));
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "answer"));
        runtime.observer.onComplete();

        assertThat(result.get(1, TimeUnit.SECONDS)).isEqualTo(new Outcome("completed", "answer", "", "", ""));
        assertThat(events).extracting(TransportEvent::type)
                .containsExactly("team.member.reasoning", "team.message.delta");
        assertThat(runtime.request.getConversationId()).isEqualTo("session-1-team-member-1");
        assertThat(runtime.request.getMetadata())
                .containsEntry("member_id", "member-1")
                .containsEntry("delegated_tools", Set.of("read"))
                .containsEntry("delegated_credential_names", Set.of("model-key"))
                .doesNotContainKey("api_token");
        Map<?, ?> nestedMetadata = (Map<?, ?>) runtime.request.getMetadata().get("nested");
        assertThat(nestedMetadata.get("visible")).isEqualTo("yes");
        assertThat(nestedMetadata.containsKey("authorization")).isFalse();
        assertThat(TeamModelPromptContextRegistry.get("session-1-team-member-1")).isEmpty();
    }

    @Test
    void cancellationPropagatesToOnlyTheOwnedConversation() {
        FakeRuntime runtime = new FakeRuntime();
        AgentRuntimeLocalMemberTransport transport = new AgentRuntimeLocalMemberTransport(runtime);

        var result = transport.invoke(request(), ignored -> { });
        assertThat(TeamModelPromptContextRegistry.get("session-1-team-member-1")).isPresent();
        result.cancel(true);

        assertThat(runtime.cancelledConversation).isEqualTo("session-1-team-member-1");
        assertThat(runtime.observer.isCancelled()).isTrue();
        assertThat(TeamModelPromptContextRegistry.get("session-1-team-member-1")).isEmpty();
    }

    @Test
    void bindsTeamToolScopeForExactlyTheMemberExecutionLifetime() throws Exception {
        FakeRuntime agentRuntime = new FakeRuntime();
        TeamEntityStore entities = new TeamEntityStore(temporaryDirectory.resolve("teams"));
        entities.write("team-1", "default", Map.of("leader", Map.of("member_name", "member-1")),
                Map.of("member-1", Map.of("role", "leader")), Map.of());
        try (TeamRunCoordinator coordinator = new TeamRunCoordinator(new MemoryRepository())) {
            coordinator.openRun("session-1", "tenant-1", "team-1", "request-1",
                    TeamPermissionScope.denyAll(), ignored -> { });
            ScopedTeamToolRuntime teamTools = new ScopedTeamToolRuntime(coordinator, entities);
            AgentRuntimeLocalMemberTransport transport = new AgentRuntimeLocalMemberTransport(agentRuntime, teamTools);

            var result = transport.invoke(request(), ignored -> { });
            assertThat(teamTools.hasScope("session-1-team-member-1")).isTrue();
            agentRuntime.observer.onComplete();

            assertThat(result.get(1, TimeUnit.SECONDS).state()).isEqualTo("completed");
            assertThat(teamTools.hasScope("session-1-team-member-1")).isFalse();
        }
    }

    @Test
    void preservesCodeModeAndSelectedProjectAtTheRuntimeBoundary() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        AgentRuntimeLocalMemberTransport transport = new AgentRuntimeLocalMemberTransport(runtime);
        Path project = temporaryDirectory.resolve("selected-code-project");
        Request request = new Request("session-1", "tenant-1", "team-1", "task-1", "member-1",
                "request-1", "stream-1", "change the code", "", "", "", Set.of(),
                TeamPermissionScope.unrestricted(), Map.of(
                        "mode", "team", "work_mode", "code", "project_dir", project.toString()));

        var result = transport.invoke(request, ignored -> { });
        runtime.observer.onComplete();

        assertThat(result.get(1, TimeUnit.SECONDS).state()).isEqualTo("completed");
        assertThat(runtime.request.getMetadata())
                .containsEntry("mode", "team")
                .containsEntry("work_mode", "code")
                .containsEntry("project_dir", project.toString())
                .containsEntry("member_id", "member-1");
    }

    private static Request request() {
        TeamPermissionScope permissions = new TeamPermissionScope(Set.of("read"), Set.of("/workspace"), Set.of(),
                Set.of(), Set.of("search"), Set.of("model"), Set.of("model-key"));
        return new Request("session-1", "tenant-1", "team-1", "parent-1", "member-1", "request-1",
                "stream-1", "work", "", "", "", Set.of(), permissions,
                Map.of("trace", "safe", "api_token", "must-not-leak",
                        "nested", Map.of("authorization", "must-not-leak", "visible", "yes")));
    }

    private static final class FakeRuntime implements ServeOrchestrator {
        private java.util.function.Consumer<QueryStreamObserver> insideStream = observer -> { };
        private volatile ServeRequest request;
        private volatile QueryStreamObserver observer;
        private String cancelledConversation;
        private String resetConversation;
        private final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public QueryResponse query(ServeRequest request) {
            return new QueryResponse();
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            this.request = request;
            this.observer = observer;
            calls.incrementAndGet();
            insideStream.accept(observer);
        }

        @Override
        public void cancelActive(String conversationId) {
            cancelledConversation = conversationId;
        }

        @Override
        public void resetConversation(String conversationId) {
            resetConversation = conversationId;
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
