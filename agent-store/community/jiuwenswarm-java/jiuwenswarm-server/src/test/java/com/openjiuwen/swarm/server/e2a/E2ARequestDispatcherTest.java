package com.openjiuwen.swarm.server.e2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.openjiuwen.core.kvcache.KVCacheConfig;
import com.openjiuwen.core.kvcache.KVCacheRuntime;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.lifecycle.AgentReadiness;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.e2a.WireCodec;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.swarm.common.session.FileSessionStore;
import com.openjiuwen.swarm.common.session.HistoryRecord;
import com.openjiuwen.swarm.common.session.SessionCreateRequest;
import com.openjiuwen.swarm.common.session.SessionMetadata;
import com.openjiuwen.swarm.server.agent.prompt.RuntimePromptContextRegistry;
import com.openjiuwen.swarm.server.runtime.evolution.EvolutionApplier;
import com.openjiuwen.swarm.server.runtime.evolution.EvolutionWorkflow;
import com.openjiuwen.swarm.server.runtime.evolution.EvolutionWorkflowService;
import com.openjiuwen.swarm.server.runtime.evolution.FileEvolutionWorkflowStore;
import com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheApplicationOwner;
import com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheLifecycleBridge;
import com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheSessionLifecycleParticipant;
import com.openjiuwen.swarm.server.runtime.session.kvcache.SessionKvCacheTaskGuard;
import com.openjiuwen.swarm.server.runtime.skill.SkillManager;
import com.openjiuwen.swarm.agents.harness.common.prompt.UserPromptBuilder;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunCoordinator;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport;
import com.openjiuwen.swarm.server.team.FileTeamRunRepository;
import com.openjiuwen.swarm.server.team.TeamBindingStore;
import com.openjiuwen.swarm.server.team.TeamControlService;
import com.openjiuwen.swarm.server.team.TeamConversationService;
import com.openjiuwen.swarm.server.team.TeamEntityStore;
import com.openjiuwen.swarm.server.team.TeamHistoryService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.security.Principal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

class E2ARequestDispatcherTest {
    @TempDir
    Path temporaryDirectory;

    private Path originalHome;

    @BeforeEach
    void configureTestModel() throws Exception {
        originalHome = Paths.getUserHome();
        Paths.setUserHome(temporaryDirectory.resolve("home"), false);
        Files.createDirectories(Paths.getConfigDir());
        Config.setConfig(Map.of("models", Map.of("defaults", List.of(
                Map.of(
                        "model_client_config", Map.of("model_name", "model", "api_base",
                                "https://model.example/v1", "api_key", "test-secret",
                                "client_provider", "OpenAI"),
                        "model_config_obj", Map.of(), "is_default", true),
                Map.of(
                        "model_client_config", Map.of("model_name", "model-b", "api_base",
                                "https://other-model.example/v1", "api_key", "other-test-secret",
                                "client_provider", "OpenAI"),
                        "model_config_obj", Map.of(), "is_default", false)))));
    }

    @AfterEach
    void restoreHome() {
        Paths.setUserHome(originalHome, false);
    }

    @Test
    void routesSkillCatalogRpcThroughProcessOwnedManager() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        EvolutionWorkflowService evolution = new EvolutionWorkflowService(
                new FileEvolutionWorkflowStore(temporaryDirectory.resolve("evolution")), EvolutionApplier.unavailable());
        try (SkillManager skills = new SkillManager(temporaryDirectory.resolve("workspace"))) {
            E2ARequestDispatcher dispatcher = new E2ARequestDispatcher(provider(null), provider(null), store,
                    () -> false, evolution, synchronousExecutor(), skills);
            RecordingSender sender = new RecordingSender();

            dispatcher.dispatch(new TestSession("ws-skills"),
                    envelope("skills-list", "skills.list", "", Map.of()), sender);

            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(sender.frames).hasSize(1));
            assertThat(unary(sender.frames.getFirst()).getPayload()).containsKeys("skills", "revision");
        }
    }

    @Test
    void createsIdempotentSessionWithoutAgentAndDoesNotExposeToken() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        E2ARequestDispatcher dispatcher = dispatcher(null, null, store);
        TestSession socket = new TestSession("ws-create");
        RecordingSender sender = new RecordingSender();

        dispatcher.dispatch(socket, envelope("create-1", "session.create", "", Map.of(
                "create_token", "secret-create-token", "mode", "agent", "work_mode", "work")), sender);
        AgentResponse first = unary(sender.frames.get(0));
        String sessionId = String.valueOf(first.getPayload().get("session_id"));
        assertThat(first.isOk()).isTrue();
        assertThat(first.getPayload()).containsEntry("created", true);

        dispatcher.dispatch(socket, envelope("create-2", "session.create", "", Map.of(
                "create_token", "secret-create-token", "mode", "agent", "work_mode", "work")), sender);
        AgentResponse second = unary(sender.frames.get(1));
        assertThat(second.getPayload()).containsEntry("session_id", sessionId).containsEntry("created", false);
        assertThat(sender.frames.toString()).doesNotContain("secret-create-token");

        dispatcher.dispatch(socket, envelope("bad-mode", "session.create", "", Map.of(
                "create_token", "other", "mode", "unsupported")), sender);
        assertThat(unary(sender.frames.get(2)).getPayload()).containsEntry("code", "MODE_NOT_IMPLEMENTED");
    }

    @Test
    void routesTeamBindingLifecycleWithoutAgentRuntime() throws Exception {
        Path root = temporaryDirectory.resolve("team-control");
        FileSessionStore sessions = new FileSessionStore(root.resolve("sessions"));
        String sessionId = sessions.create(new SessionCreateRequest("team-token", "web", "alice", "",
                "team", "work", "model", "default", "")).metadata().sessionId();
        TeamBindingStore bindings = new TeamBindingStore(root.resolve("teams"));
        TeamEntityStore entities = new TeamEntityStore(root.resolve("teams"));
        bindings.create("alpha", "template-a", Map.of("agents", Map.of("lead", Map.of("role", "leader"))));
        entities.write("alpha", "template-a", Map.of("agents", Map.of("lead", Map.of("role", "leader"))),
                Map.of("lead", Map.of("role", "leader")), Map.of("state", "idle"));
        try (TeamRunCoordinator runs = new TeamRunCoordinator(
                new FileTeamRunRepository(root.resolve("teams")))) {
            TeamControlService teams = new TeamControlService(bindings, entities, sessions, runs);
            EvolutionWorkflowService evolution = new EvolutionWorkflowService(
                    new FileEvolutionWorkflowStore(root.resolve("evolution")), EvolutionApplier.unavailable());
            E2ARequestDispatcher dispatcher = new E2ARequestDispatcher(provider(null), provider(null), sessions,
                    () -> false, evolution, synchronousExecutor(), null, teams);
            RecordingSender sender = new RecordingSender();
            TestSession socket = new TestSession("ws-team");

            dispatcher.dispatch(socket, envelope("list", "team.bindings.list", "", Map.of()), sender);
            assertThat(asMap(unary(sender.frames.get(0)).getPayload()).get("teams")).asList().hasSize(1);

            dispatcher.dispatch(socket, envelope("bind", "team.session.bind", sessionId,
                    Map.of("team_name", "alpha")), sender);
            assertThat(unary(sender.frames.get(1)).getPayload())
                    .containsEntry("session_id", sessionId).containsEntry("team_name", "alpha");
            assertThat(sessions.get(sessionId).orElseThrow()).satisfies(metadata -> {
                assertThat(metadata.mode()).isEqualTo("team");
                assertThat(metadata.teamName()).isEqualTo("alpha");
            });

            dispatcher.dispatch(socket, envelope("delete", "team.delete", sessionId,
                    Map.of("team_name", "alpha", "mode", "team")), sender);
            assertThat(unary(sender.frames.get(2)).getPayload()).containsEntry("deleted", true);
            assertThat(sessions.get(sessionId)).isEmpty();
            assertThat(bindings.get("alpha")).isNull();
            assertThat(entities.exists("alpha")).isFalse();
        }
    }

    @Test
    void routesTeamChatThroughCoordinatorAndExposesRecoveryRpcs() throws Exception {
        Path root = temporaryDirectory.resolve("team-chat");
        FileSessionStore sessions = new FileSessionStore(root.resolve("sessions"));
        String sessionId = sessions.create(new SessionCreateRequest("team-token", "web", "alice", "",
                "team", "work", "model", "default", "")).metadata().sessionId();
        TeamBindingStore bindings = new TeamBindingStore(root.resolve("teams"));
        TeamEntityStore entities = new TeamEntityStore(root.resolve("teams"));
        Map<String, Object> template = Map.of("leader", Map.of("member_name", "team-leader"),
                "transport", Map.of("type", "inprocess"));
        Map<String, Object> config = Map.of("modes", Map.of("team", Map.of("template-a", template)));
        CapturingTeamTransport transport = new CapturingTeamTransport();
        try (TeamRunCoordinator runs = new TeamRunCoordinator(new FileTeamRunRepository(root.resolve("teams")));
                SkillManager skills = new SkillManager(root.resolve("skills"));
                TeamConversationService conversations = new TeamConversationService(
                        entities, runs, sessions, skills, transport, null)) {
            TeamControlService control = new TeamControlService(bindings, entities, sessions, runs, () -> config);
            TeamHistoryService history = new TeamHistoryService(sessions, entities, runs, conversations);
            EvolutionWorkflowService evolution = new EvolutionWorkflowService(
                    new FileEvolutionWorkflowStore(root.resolve("evolution")), EvolutionApplier.unavailable());
            E2ARequestDispatcher dispatcher = new E2ARequestDispatcher(provider(null), provider(null), sessions,
                    () -> true, evolution, synchronousExecutor(), skills, control, conversations, history);
            RecordingSender sender = new RecordingSender();
            TestSession socket = new TestSession("ws-team-chat");

            dispatcher.dispatch(socket, envelope("chat-team", "chat.send", sessionId,
                    Map.of("query", "coordinate this", "mode", "team")), sender);
            SessionMetadata autoBound = sessions.get(sessionId).orElseThrow();
            assertThat(autoBound.teamName()).startsWith("task-");
            assertThat(autoBound.teamTemplateId()).isEqualTo("template-a");
            assertThat(bindings.get(autoBound.teamName()).sessionIds()).containsExactly(sessionId);
            assertThat(entities.exists(autoBound.teamName())).isTrue();
            assertThat(RuntimePromptContextRegistry.get(sessionId)).hasValueSatisfying(context ->
                    assertThat(context.mode()).isEqualTo("team"));
            transport.events.emit(new TeamMemberTransport.TransportEvent(
                    "team.message.delta", Map.of("content", "coordinated")));
            transport.future.complete(new TeamMemberTransport.Outcome(
                    "completed", "coordinated", "", "", ""));

            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(sender.frames)
                    .anySatisfy(frame -> assertThat(chunk(frame).getPayload())
                            .containsEntry("event_type", "chat.final")));
            assertThat(sender.frames.stream().map(E2ARequestDispatcherTest::chunk)
                    .map(AgentResponseChunk::getPayload).map(payload -> payload.get("event_type")))
                    .containsExactly("team.member", "chat.delta", "team.member", "chat.final");
            RecordingSender recovery = new RecordingSender();
            dispatcher.dispatch(socket, envelope("snapshot", "team.snapshot", sessionId, Map.of()), recovery);
            dispatcher.dispatch(socket, envelope("history", "team.history.get", sessionId,
                    Map.of("cursor", 0, "limit", 100)), recovery);
            assertThat(unary(recovery.frames.get(0)).getPayload())
                    .containsKeys("members", "tasks", "skill_revision")
                    .satisfies(payload -> assertThat(payload.get("tasks")).asList().isEmpty());
            assertThat(unary(recovery.frames.get(1)).getPayload()).containsKeys("records", "next_cursor");
        }
    }

    @Test
    void teamPermissionCardsReachWebProtocolAndResumeWithoutStartingAnotherTurn() throws Exception {
        Path root = temporaryDirectory.resolve("team-approval");
        FileSessionStore sessions = new FileSessionStore(root.resolve("sessions"));
        String sessionId = sessions.create(new SessionCreateRequest("approval-token", "web", "alice", "",
                "team", "code", "model", "default", "")).metadata().sessionId();
        TeamBindingStore bindings = new TeamBindingStore(root.resolve("teams"));
        TeamEntityStore entities = new TeamEntityStore(root.resolve("teams"));
        Map<String, Object> config = Map.of("modes", Map.of("team", Map.of("template-a", Map.of(
                "leader", Map.of("member_name", "team-leader"), "transport", Map.of("type", "inprocess")))));
        DeferredOrchestrator runtime = new DeferredOrchestrator();
        try (var transport = new com.openjiuwen.swarm.server.team.AgentRuntimeLocalMemberTransport(runtime);
                TeamRunCoordinator runs = new TeamRunCoordinator(new FileTeamRunRepository(root.resolve("teams")));
                SkillManager skills = new SkillManager(root.resolve("skills"));
                TeamConversationService conversations = new TeamConversationService(
                        entities, runs, sessions, skills, transport, null)) {
            TeamControlService control = new TeamControlService(bindings, entities, sessions, runs, () -> config);
            E2ARequestDispatcher dispatcher = new E2ARequestDispatcher(provider(runtime), provider(ready()), sessions,
                    () -> true, new EvolutionWorkflowService(new FileEvolutionWorkflowStore(root.resolve("evolution")),
                            EvolutionApplier.unavailable()), synchronousExecutor(), skills, control, conversations,
                    new TeamHistoryService(sessions, entities, runs, conversations));
            TestSession socket = new TestSession("ws-approval");
            RecordingSender original = new RecordingSender();
            dispatcher.dispatch(socket, envelope("team-start", "chat.send", sessionId,
                    Map.of("query", "write code", "mode", "team", "work_mode", "code")), original);
            await().until(() -> runtime.observer != null);
            QueryStreamObserver initial = runtime.observer;
            initial.onNext(new QueryChunk("chunk", Map.of("type", "permission.awaiting", "tool_call_id", "call",
                    "source", "permission_interrupt", "tool_name", "bash")));
            initial.onComplete();
            await().untilAsserted(() -> assertThat(original.frames.stream().map(E2ARequestDispatcherTest::chunk))
                    .anyMatch(frame -> "chat.ask_user_question".equals(frame.getPayload().get("event_type"))));
            Map<String, Object> questionPayload = original.frames.stream().map(E2ARequestDispatcherTest::chunk)
                    .map(AgentResponseChunk::getPayload)
                    .filter(payload -> "chat.ask_user_question".equals(payload.get("event_type")))
                    .findFirst().orElseThrow();
            assertThat(questionPayload).containsEntry("member_id", "team-leader");
            Map<?, ?> question = (Map<?, ?>) ((List<?>) questionPayload.get("questions")).get(0);
            Map<String, Object> answer = Map.of("mode", "team", "source", "permission_interrupt", "query", "",
                    "answers", List.of(Map.of("card_id", question.get("card_id"),
                            "selected_options", List.of("allow_once"))));
            RecordingSender accepted = new RecordingSender();
            dispatcher.dispatch(socket, envelope("approval-answer", "chat.send", sessionId, answer), accepted);
            assertThat(chunk(accepted.frames.get(0)).getPayload()).containsEntry("event_type", "runtime.accepted");
            await().until(() -> runtime.observer != initial);
            assertThat(runtime.request.getMessages()).isEmpty();
            assertThat(runtime.request.getMetadata()).containsEntry("runtime.remoteToolResults", Map.of("call", "approve"));
            runtime.observer.onNext(new QueryChunk("chunk", "done"));
            runtime.observer.onComplete();
            await().untilAsserted(() -> assertThat(original.frames.stream().map(E2ARequestDispatcherTest::chunk))
                    .anyMatch(frame -> "chat.final".equals(frame.getPayload().get("event_type"))));
            RecordingSender stale = new RecordingSender();
            dispatcher.dispatch(socket, envelope("stale-answer", "chat.send", sessionId, answer), stale);
            assertThat(stale.frames.toString()).contains("APPROVAL_NOT_FOUND");
        }
    }

    @Test
    void streamsStringAndMapChunksWithOneFinalAndPersistsHistory() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "stream-token");
        DeferredOrchestrator runtime = new DeferredOrchestrator();
        E2ARequestDispatcher dispatcher = dispatcher(runtime, ready(), store);
        TestSession socket = new TestSession("ws-stream");
        RecordingSender sender = new RecordingSender();

        dispatcher.dispatch(socket, envelope("chat-1", "chat.send", sessionId, Map.of("query", "hello")), sender);
        assertThat(sender.frames).isEmpty();
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "llm_reasoning", "payload", Map.of("content", "considering"))));
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "first "));
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("content", "second")));
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("content", "")));
        runtime.observer.onComplete();
        runtime.observer.onComplete();

        List<AgentResponseChunk> chunks = sender.frames.stream().map(E2ARequestDispatcherTest::chunk).toList();
        assertThat(chunks).hasSize(5);
        assertThat(chunks.get(0).getPayload()).containsEntry("event_type", "chat.reasoning")
                .containsEntry("content", "considering").containsEntry("seq", 1)
                .containsEntry("stream_id", "chat-1");
        assertThat(chunks.get(1).getPayload()).containsEntry("event_type", "chat.delta")
                .containsEntry("content", "first ");
        assertThat(chunks.get(2).getPayload()).containsEntry("content", "second");
        assertThat(chunks.get(3).getPayload()).containsEntry("event_type", "context.usage")
                .containsEntry("estimated", true).containsKeys("tokens_used", "context_max");
        assertThat(chunks.get(4).getPayload()).containsEntry("event_type", "chat.final")
                .containsEntry("content", "first second").containsEntry("is_complete", true)
                .containsEntry("reasoning_content", "considering");
        assertThat(sender.frames.stream().filter(frame -> String.valueOf(frame).contains("chat.final"))).hasSize(1);
        assertThat(store.recentHistory(sessionId, 50)).extracting(record -> record.role())
                .containsExactly("user", "assistant");
        assertThat(store.recentHistory(sessionId, 50).get(1)).satisfies(record -> {
            assertThat(record.reasoningContent()).isEqualTo("considering");
            assertThat(record.reasoningUpdatedAt()).isPositive();
            assertThat(record.toMap()).containsKeys("reasoning_content", "reasoning_updated_at");
        });
        assertThat(store.get(sessionId).orElseThrow().processing()).isFalse();
        assertThat(store.getContextUsage(sessionId)).get().satisfies(usage -> {
            assertThat(usage.tokensUsed()).isPositive();
            // This fixture has no known model capacity; do not persist Core's generic fallback.
            assertThat(usage.contextMax()).isZero();
            assertThat(usage.estimated()).isTrue();
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void persistsMediaMetadataInHistoryAndAttachesImagesToTheServeRequest() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "media-token");
        Path image = temporaryDirectory.resolve("photo.png");
        Files.write(image, new byte[]{1, 2, 3});
        DeferredOrchestrator runtime = new DeferredOrchestrator();
        E2ARequestDispatcher dispatcher = dispatcher(runtime, ready(), store);
        RecordingSender sender = new RecordingSender();

        dispatcher.dispatch(new TestSession("ws-media"), envelope("chat-media", "chat.send", sessionId,
                Map.of("query", "看看这张图", "media_items", List.of(Map.of(
                        "type", "image", "filename", "photo.png",
                        "path", image.toString(), "mime_type", "image/png", "size_bytes", 3)))), sender);
        runtime.observer.onComplete();

        HistoryRecord userRecord = store.recentHistory(sessionId, 10).get(0);
        assertThat(userRecord.role()).isEqualTo("user");
        List<Map<String, Object>> mediaItems =
                (List<Map<String, Object>>) userRecord.eventPayload().get("media_items");
        assertThat(mediaItems).hasSize(1);
        assertThat(mediaItems.get(0))
                .containsEntry("type", "image")
                .containsEntry("filename", "photo.png")
                .containsEntry("path", image.toString())
                .containsEntry("mime_type", "image/png")
                .doesNotContainKeys("base64", "base64_data", "data_url");

        Object lastMessage = runtime.request.getMessages()
                .get(runtime.request.getMessages().size() - 1);
        Map<String, Object> metadata = lastMessage instanceof Map<?, ?> message
                ? (Map<String, Object>) message.get("metadata")
                : (Map<String, Object>) ((com.openjiuwen.core.foundation.llm.schema.BaseMessage) lastMessage)
                        .getMetadata();
        assertThat((List<Map<String, Object>>) metadata
                .get(UserPromptBuilder.MULTIMODAL_IMAGE_FILES_METADATA_KEY)).hasSize(1);
    }

    @Test
    void chatUsesPersistedSessionWorkspaceInsteadOfInboundMetadata() throws Exception {
        Path projectDirectory = Files.createDirectory(temporaryDirectory.resolve("selected-project")).toRealPath();
        FileSessionStore store = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        String sessionId = store.create(new SessionCreateRequest("workspace-token", "web", "alice", "",
                "agent", "work", "model", "project-1", projectDirectory.toString())).metadata().sessionId();
        DeferredOrchestrator runtime = new DeferredOrchestrator();
        E2ARequestDispatcher dispatcher = dispatcher(runtime, ready(), store);
        E2AEnvelope request = envelope("workspace-chat", "chat.send", sessionId, Map.of("query", "inspect files"));
        request.getParams().put("project_dir", temporaryDirectory.resolve("untrusted").toString());

        dispatcher.dispatch(new TestSession("ws-workspace"), request, new RecordingSender());

        assertThat(runtime.request.getMetadata())
                .containsEntry("project_id", "project-1")
                .containsEntry("project_dir", projectDirectory.toString())
                .containsEntry("workspace_dir", projectDirectory.toString());
        runtime.observer.onComplete();
    }

    @Test
    void chatAcceptsImageOnlyTurnWithoutText() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "image-only-token");
        DeferredOrchestrator runtime = new DeferredOrchestrator();
        E2ARequestDispatcher dispatcher = dispatcher(runtime, ready(), store);
        RecordingSender sender = new RecordingSender();
        Path image = Files.createFile(temporaryDirectory.resolve("upload.png"));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", "");
        params.put("media_items", List.of(Map.of(
                "path", image.toString(), "type", "image", "mime_type", "image/png")));

        dispatcher.dispatch(new TestSession("ws-image-only"),
                envelope("image-only", "chat.send", sessionId, params), sender);

        // The turn is accepted and waits on the orchestrator instead of failing
        // the blank-text validation; the image records ride on the user message.
        assertThat(sender.frames).isEmpty();
        assertThat(runtime.request).isNotNull();
        assertThat(runtime.request.getMessages()).isNotEmpty();
        Map<String, Object> lastMessage = runtime.request.getMessages()
                .get(runtime.request.getMessages().size() - 1);
        assertThat(lastMessage).containsEntry("role", "user");
        assertThat(asMap(lastMessage.get("metadata")))
                .containsKey(UserPromptBuilder.MULTIMODAL_IMAGE_FILES_METADATA_KEY);
        runtime.observer.onComplete();
        List<HistoryRecord> history = store.recentHistory(sessionId, 50);
        assertThat(history).extracting(HistoryRecord::role).containsExactly("user", "assistant");
        assertThat(history.get(0).content()).isEmpty();
    }

    @Test
    void chatStillRejectsEmptyTurnWithoutAttachments() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "empty-turn-token");
        DeferredOrchestrator runtime = new DeferredOrchestrator();
        E2ARequestDispatcher dispatcher = dispatcher(runtime, ready(), store);
        RecordingSender sender = new RecordingSender();

        dispatcher.dispatch(new TestSession("ws-empty-turn"),
                envelope("empty-turn", "chat.send", sessionId, Map.of("content", "")), sender);

        assertThat(unary(sender.frames.get(0)).getPayload())
                .containsEntry("code", "BAD_REQUEST")
                .containsEntry("error", "query or content is required");
        assertThat(runtime.request).isNull();
    }

    @Test
    void convertsProviderUsageAndPersistsTheAuthoritativeSnapshot() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "provider-usage-token");
        DeferredOrchestrator runtime = new DeferredOrchestrator();
        E2ARequestDispatcher dispatcher = dispatcher(runtime, ready(), store);
        RecordingSender sender = new RecordingSender();

        dispatcher.dispatch(new TestSession("ws-provider-usage"),
                envelope("usage-turn", "chat.send", sessionId, Map.of("query", "hello")), sender);
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "llm_usage", "payload", Map.of("usage_metadata", Map.of(
                        "input_tokens", 2048, "total_tokens", 2304, "model_name", "model")))));
        runtime.observer.onComplete();

        assertThat(sender.frames.stream().map(E2ARequestDispatcherTest::chunk)
                .map(AgentResponseChunk::getPayload).map(payload -> payload.get("event_type")))
                .containsExactly("context.usage", "chat.final");
        assertThat(store.getContextUsage(sessionId)).get().satisfies(usage -> {
            assertThat(usage.tokensUsed()).isEqualTo(2048);
            assertThat(usage.estimated()).isFalse();
            assertThat(usage.model()).isEqualTo("model");
        });
    }

    @Test
    void rejectsConcurrentChatAndInterruptCancelsOriginalStream() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "busy-token");
        DeferredOrchestrator runtime = new DeferredOrchestrator();
        E2ARequestDispatcher dispatcher = dispatcher(runtime, ready(), store);
        RecordingSender original = new RecordingSender();
        TestSession firstSocket = new TestSession("ws-first");
        dispatcher.dispatch(firstSocket,
                envelope("chat-active", "chat.send", sessionId, Map.of("query", "keep going")), original);
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "partial"));

        RecordingSender second = new RecordingSender();
        dispatcher.dispatch(new TestSession("ws-second"),
                envelope("chat-busy", "chat.send", sessionId, Map.of("query", "parallel")), second);
        assertThat(unary(second.frames.get(0)).getPayload()).containsEntry("code", "SESSION_BUSY");

        RecordingSender interrupt = new RecordingSender();
        dispatcher.dispatch(firstSocket,
                envelope("stop-1", "chat.interrupt", sessionId, Map.of()), interrupt);
        assertThat(runtime.cancelledSession).isEqualTo(sessionId);
        assertThat(chunk(original.frames.get(2)).getPayload())
                .containsEntry("event_type", "chat.final").containsEntry("cancelled", true)
                .containsEntry("content", "partial");
        assertThat(unary(interrupt.frames.get(0)).getPayload())
                .containsEntry("accepted", true).containsEntry("cancelled", true);
        assertThat(store.recentHistory(sessionId, 50).get(1).terminalStatus()).isEqualTo("cancelled");
    }

    @Test
    void suppliesRecentHistoryOnEveryChatSoEvictedRuntimesCanRestoreIt() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "restart-token");
        DeferredOrchestrator firstRuntime = new DeferredOrchestrator();
        E2ARequestDispatcher firstProcess = dispatcher(firstRuntime, ready(), store);
        firstProcess.dispatch(new TestSession("ws-old"),
                envelope("old", "chat.send", sessionId, Map.of("query", "old question")), new RecordingSender());
        firstRuntime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "old answer"));
        firstRuntime.observer.onComplete();

        DeferredOrchestrator restartedRuntime = new DeferredOrchestrator();
        E2ARequestDispatcher restarted = dispatcher(restartedRuntime, ready(), new FileSessionStore(temporaryDirectory));
        restarted.dispatch(new TestSession("ws-new"),
                envelope("new", "chat.send", sessionId, Map.of("query", "new question")), new RecordingSender());
        assertThat(restartedRuntime.request.getMessages()).satisfies(messages -> {
            assertThat(messages).extracting(message -> message.get("content"))
                    .startsWith("old question", "old answer");
            assertThat(messages.getLast().get("content").toString())
                    .contains("你收到一条消息：")
                    .contains("\"content\":\"new question\"")
                    .contains("\"timezone\":\"Asia/Shanghai\"");
        });
        restartedRuntime.observer.onComplete();

        restarted.dispatch(new TestSession("ws-next"),
                envelope("next", "chat.send", sessionId, Map.of("query", "next question")), new RecordingSender());
        assertThat(restartedRuntime.request.getMessages()).hasSize(4);
        assertThat(restartedRuntime.request.getMessages()).extracting(message -> message.get("content"))
                .startsWith("old question", "old answer", "new question");
        assertThat(restartedRuntime.request.getMessages().getLast().get("content").toString())
                .contains("\"content\":\"next question\"");
    }

    @Test
    void returnsHistoryPageAndUnknownMethodWithoutAgent() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "history-token");
        store.appendHistory(sessionId, com.openjiuwen.swarm.common.session.HistoryRecord.user(
                "old-request", "web", "saved", 1.0D));
        E2ARequestDispatcher dispatcher = dispatcher(null, null, store);
        RecordingSender history = new RecordingSender();
        dispatcher.dispatch(new TestSession("ws-history"),
                envelope("history-1", "history.get", sessionId, Map.of("page_idx", 1)), history);
        assertThat(chunk(history.frames.get(0)).getPayload())
                .containsEntry("event_type", "history.message").containsKey("message");
        assertThat(asMap(chunk(history.frames.get(0)).getPayload().get("message")))
                .containsEntry("content", "saved").doesNotContainEntry("event_type", "history.message");
        assertThat(chunk(history.frames.get(1)).getPayload())
                .containsEntry("event_type", "history.message").containsEntry("status", "done")
                .containsEntry("total_pages", 1);

        RecordingSender unknown = new RecordingSender();
        dispatcher.dispatch(new TestSession("ws-unknown"),
                envelope("unknown-1", "team.run", sessionId, Map.of()), unknown);
        assertThat(unary(unknown.frames.get(0)).getPayload()).containsEntry("code", "METHOD_NOT_IMPLEMENTED");
    }

    @Test
    void streamsPersistsAndRestoresCompleteToolCallChain() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "tool-chain-token");
        DeferredOrchestrator runtime = new DeferredOrchestrator();
        E2ARequestDispatcher dispatcher = dispatcher(runtime, ready(), store);
        RecordingSender sender = new RecordingSender();

        dispatcher.dispatch(new TestSession("ws-tools"),
                envelope("tool-turn", "chat.send", sessionId, Map.of("query", "read it")), sender);
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "llm_reasoning", "payload", Map.of("content", "I should inspect the file."))));
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "llm_output", "payload", Map.of("tool_calls", List.of(Map.of(
                        "index", 0, "id", "call-read", "type", "function",
                        "function", Map.of("name", "read_file", "arguments", "{\"path\":\"note.txt\"}")))))));
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "tool_output", "payload", Map.of("tool_name", "read_file",
                        "tool_call_id", "call-read", "content", Map.of("content", "hello")))));
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "The file says hello."));
        runtime.observer.onComplete();

        assertThat(sender.frames.stream().map(E2ARequestDispatcherTest::chunk)
                .map(AgentResponseChunk::getPayload).map(payload -> payload.get("event_type")))
                .containsExactly("chat.reasoning", "chat.tool_call", "chat.tool_result", "chat.delta",
                        "context.usage", "chat.final");
        assertThat(runtime.cancelledSession).isNull();
        assertThat(store.recentHistory(sessionId, 50)).extracting(record -> record.eventType())
                .containsExactly("", "chat.tool_call", "chat.tool_result", "chat.final");

        DeferredOrchestrator restartedRuntime = new DeferredOrchestrator();
        E2ARequestDispatcher restarted = dispatcher(restartedRuntime, ready(), new FileSessionStore(temporaryDirectory));
        restarted.dispatch(new TestSession("ws-tools-restart"),
                envelope("after-tools", "chat.send", sessionId, Map.of("query", "continue")),
                new RecordingSender());
        assertThat(restartedRuntime.request.getMessages()).satisfies(messages -> {
            assertThat(messages).extracting(message -> message.get("role"))
                    .containsExactly("user", "assistant", "tool", "assistant", "user");
            assertThat(messages.get(1)).containsKey("tool_calls")
                    .containsEntry("reasoning_content", "I should inspect the file.");
            assertThat(messages.get(2)).containsEntry("tool_call_id", "call-read");
            assertThat(messages.get(2).get("content").toString()).contains("hello");
        });
        restartedRuntime.observer.onComplete();
    }

    @Test
    void enrichesAndSendsFileAttachmentWithoutPrematurelyEndingTheChat() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "file-event-token");
        DeferredOrchestrator runtime = new DeferredOrchestrator();
        E2ARequestDispatcher dispatcher = dispatcher(runtime, ready(), store);
        RecordingSender sender = new RecordingSender();
        dispatcher.dispatch(new TestSession("ws-file"),
                envelope("file-turn", "chat.send", sessionId, Map.of("query", "deliver it")), sender);
        QueryChunk result = new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("type", "tool_result",
                "payload", Map.of("tool_name", "send_file_to_user", "tool_call_id", "deliver",
                        "raw_output", Map.of("success", true, "files", List.of(Map.of(
                                "path", "/project/game.html", "name", "game.html",
                                "size", 12, "mime_type", "text/html"))))));
        runtime.observer.onNext(result);
        runtime.observer.onNext(result);
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "Attachment ready."));
        runtime.observer.onComplete();
        var payloads = sender.frames.stream().map(E2ARequestDispatcherTest::chunk)
                .map(AgentResponseChunk::getPayload).toList();
        assertThat(payloads).extracting(payload -> payload.get("event_type"))
                .containsExactly("chat.tool_result", "chat.file", "chat.delta", "context.usage", "chat.final");
        assertThat(payloads.get(1)).containsEntry("session_id", sessionId)
                .containsEntry("request_id", "file-turn").containsEntry("seq", 2);
        assertThat(payloads.getLast()).containsEntry("content", "Attachment ready.");
        assertThat(new FileSessionStore(temporaryDirectory).recentHistory(sessionId, 50))
                .extracting(HistoryRecord::eventType)
                .containsExactly("", "chat.tool_result", "chat.file", "chat.final");
    }

    @Test
    void pausesForToolApprovalAndResumesWithRemoteToolResultExactlyOnce() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "approval-token");
        DeferredOrchestrator runtime = new DeferredOrchestrator();
        E2ARequestDispatcher dispatcher = dispatcher(runtime, ready(), store);
        RecordingSender initial = new RecordingSender();

        dispatcher.dispatch(new TestSession("ws-approval"),
                envelope("approval-turn", "chat.send", sessionId, Map.of("query", "run it")), initial);
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "llm_output", "payload", Map.of("tool_calls", List.of(Map.of(
                        "index", 0, "id", "call-risky", "type", "function",
                        "function", Map.of("name", "run_external_script", "arguments", "{}")))))));
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of(
                "type", "__interaction__", "message", "Permission approval required",
                "toolCallId", "call-risky", "toolName", "run_external_script")));
        runtime.observer.onComplete();

        assertThat(initial.frames.stream().map(E2ARequestDispatcherTest::chunk)
                .map(AgentResponseChunk::getPayload).map(payload -> payload.get("event_type")))
                .containsExactly("chat.tool_call", "chat.ask_user_question");
        assertThat(chunk(initial.frames.get(1)).getPayload())
                .containsEntry("source", "permission_interrupt").containsEntry("tool_name", "run_external_script");
        assertThat(initial.frames.toString()).doesNotContain("chat.final");

        RecordingSender blocked = new RecordingSender();
        dispatcher.dispatch(new TestSession("ws-blocked"),
                envelope("blocked", "chat.send", sessionId, Map.of("query", "another request")), blocked);
        assertThat(unary(blocked.frames.get(0)).getPayload()).containsEntry("code", "APPROVAL_PENDING");

        RecordingSender resumed = new RecordingSender();
        dispatcher.dispatch(new TestSession("ws-resume"), envelope("resume", "chat.send", sessionId, Map.of(
                "query", "", "source", "permission_interrupt",
                "answers", List.of(Map.of("selected_options", List.of("approve"))))), resumed);
        assertThat(runtime.request.getMetadata()).containsKey("runtime.remoteToolResults");
        assertThat(asMap(runtime.request.getMetadata().get("runtime.remoteToolResults")))
                .containsEntry("call-risky", "approve");
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "tool_output", "payload", Map.of("tool_name", "run_external_script",
                        "tool_call_id", "call-risky", "content", Map.of("success", true)))));
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "done"));
        runtime.observer.onComplete();

        assertThat(resumed.frames.stream().map(E2ARequestDispatcherTest::chunk)
                .map(AgentResponseChunk::getPayload).map(payload -> payload.get("event_type")))
                .containsExactly("chat.tool_result", "chat.delta", "context.usage", "chat.final");
        assertThat(store.recentHistory(sessionId, 50)).extracting(HistoryRecord::eventType)
                .containsExactly("", "chat.tool_call", "chat.tool_result", "chat.final");
    }

    @Test
    void reportsMissingModelAndFinishesFailedStreamWithPartialText() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "error-token");
        DeferredOrchestrator unavailableRuntime = new DeferredOrchestrator();
        E2ARequestDispatcher unavailable = new E2ARequestDispatcher(
                provider(unavailableRuntime), provider(ready()), store, () -> false,
                synchronousExecutor());
        RecordingSender missingModel = new RecordingSender();
        unavailable.dispatch(new TestSession("ws-unconfigured"),
                envelope("chat-unconfigured", "chat.send", sessionId, Map.of("query", "hello")), missingModel);
        assertThat(unary(missingModel.frames.get(0)).getPayload())
                .containsEntry("code", "MODEL_NOT_CONFIGURED");

        DeferredOrchestrator runtime = new DeferredOrchestrator();
        E2ARequestDispatcher dispatcher = dispatcher(runtime, ready(), store);
        RecordingSender sender = new RecordingSender();
        dispatcher.dispatch(new TestSession("ws-mode"), envelope("chat-mode", "chat.send", sessionId,
                Map.of("query", "team", "mode", "team")), sender);
        assertThat(unary(sender.frames.remove(0)).getPayload())
                .containsEntry("code", "CAPABILITY_NOT_AVAILABLE");
        dispatcher.dispatch(new TestSession("ws-error"),
                envelope("chat-error", "chat.send", sessionId, Map.of("query", "retry")), sender);
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "partial"));
        runtime.observer.onError(new IllegalStateException("model failed"));
        runtime.observer.onComplete();

        assertThat(sender.frames.stream().map(E2ARequestDispatcherTest::chunk)
                .map(AgentResponseChunk::getPayload).map(payload -> payload.get("event_type")))
                .containsExactly("chat.delta", "chat.error", "chat.final");
        assertThat(chunk(sender.frames.get(2)).getPayload())
                .containsEntry("content", "partial").containsEntry("is_complete", true);
        assertThat(store.recentHistory(sessionId, 50).get(1))
                .satisfies(record -> {
                    assertThat(record.content()).isEqualTo("partial");
                    assertThat(record.terminalStatus()).isEqualTo("error");
                });
    }

    @Test
    void switchesThePersistedSessionModelAndPassesItToTheRuntime() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "model-switch-token");
        DeferredOrchestrator runtime = new DeferredOrchestrator();
        E2ARequestDispatcher dispatcher = dispatcher(runtime, ready(), store);

        dispatcher.dispatch(new TestSession("ws-model-switch"),
                envelope("model-switch", "chat.send", sessionId,
                        Map.of("query", "use the other model", "model_name", "model-b")),
                new RecordingSender());

        assertThat(runtime.request.getMetadata())
                .containsEntry("model_name", "model-b")
                .satisfies(metadata -> assertThat(metadata.get("model_revision")).asString().isNotBlank());
        assertThat(store.get(sessionId).orElseThrow().model()).isEqualTo("model-b");
        runtime.observer.onComplete();
    }

    @Test
    void disconnectCancelsAndReleasesTheActiveSession() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "disconnect-token");
        DeferredOrchestrator runtime = new DeferredOrchestrator();
        E2ARequestDispatcher dispatcher = dispatcher(runtime, ready(), store);
        TestSession disconnected = new TestSession("ws-disconnect");
        RecordingSender first = new RecordingSender();
        dispatcher.dispatch(disconnected,
                envelope("chat-disconnect", "chat.send", sessionId, Map.of("query", "first")), first);
        runtime.observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "saved partial"));
        disconnected.close();
        dispatcher.disconnect(disconnected.getId());

        assertThat(runtime.cancelledSession).isEqualTo(sessionId);
        assertThat(store.get(sessionId).orElseThrow().processing()).isFalse();
        assertThat(store.recentHistory(sessionId, 50).get(1).terminalStatus()).isEqualTo("cancelled");

        RecordingSender next = new RecordingSender();
        dispatcher.dispatch(new TestSession("ws-reconnected"),
                envelope("chat-reconnected", "chat.send", sessionId, Map.of("query", "second")), next);
        assertThat(next.frames).isEmpty();
        runtime.observer.onComplete();
    }

    @Test
    void controlsSessionLifecycleAndEnforcesOwnerIsolation() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "control-token");
        store.appendHistory(sessionId, HistoryRecord.user("first", "web", "question", 1.0D));
        store.appendHistory(sessionId, HistoryRecord.assistant("first", "web", "answer", 2.0D, "complete"));
        E2ARequestDispatcher dispatcher = dispatcher(null, null, store);
        TestSession socket = new TestSession("ws-control");

        RecordingSender renamed = new RecordingSender();
        dispatcher.dispatch(socket, envelope("rename", "session.rename", sessionId,
                Map.of("title", "New title")), renamed);
        assertThat(unary(renamed.frames.get(0)).getPayload()).containsEntry("title", "New title");

        RecordingSender pinned = new RecordingSender();
        dispatcher.dispatch(socket, envelope("pin", "session.pin", sessionId,
                Map.of("pinned", true)), pinned);
        assertThat(unary(pinned.frames.get(0)).getPayload())
                .containsEntry("pinned", true).containsEntry("pin_order", 1);

        RecordingSender forked = new RecordingSender();
        dispatcher.dispatch(socket, envelope("fork", "session.fork", sessionId,
                Map.of("create_token", "fork-control", "through_record_id", "first:assistant")), forked);
        String forkId = String.valueOf(unary(forked.frames.get(0)).getPayload().get("session_id"));
        assertThat(store.recentHistory(forkId, 50)).hasSize(2);

        RecordingSender rewound = new RecordingSender();
        dispatcher.dispatch(socket, envelope("rewind", "session.rewind", sessionId,
                Map.of("turns", 1)), rewound);
        assertThat(unary(rewound.frames.get(0)).getPayload()).containsEntry("remaining_records", 0);

        String projectDir = temporaryDirectory.resolve("bound-project").toAbsolutePath().toString();
        RecordingSender rebound = new RecordingSender();
        dispatcher.dispatch(socket, envelope("rebind", "session.rebind_project", sessionId,
                Map.of("project_id", "proj_12345678", "project_dir", projectDir,
                        "work_mode", "code")), rebound);
        assertThat(unary(rebound.frames.get(0)).getPayload())
                .containsEntry("project_id", "proj_12345678").containsEntry("work_mode", "code");

        RecordingSender foreign = new RecordingSender();
        E2AEnvelope foreignRequest = envelope("foreign", "session.get_metadata", sessionId, Map.of());
        foreignRequest.setUserId("bob");
        dispatcher.dispatch(socket, foreignRequest, foreign);
        assertThat(unary(foreign.frames.get(0)).getPayload()).containsEntry("code", "SESSION_NOT_FOUND");

        RecordingSender deleted = new RecordingSender();
        dispatcher.dispatch(socket, envelope("delete", "session.delete", forkId, Map.of()), deleted);
        assertThat(unary(deleted.frames.get(0)).isOk()).isTrue();
        assertThat(store.get(forkId)).isEmpty();
    }

    @Test
    void slashRewindExecutesBeforeModelReadinessAndReturnsTerminalCommandEvent() throws Exception {
        Config.setConfig(Map.of());
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "slash-rewind-token");
        store.appendHistory(sessionId, HistoryRecord.user("turn", "web", "question", 1.0D));
        store.appendHistory(sessionId, HistoryRecord.assistant("turn", "web", "answer", 2.0D, "complete"));
        E2ARequestDispatcher dispatcher = dispatcher(null, null, store);
        RecordingSender sender = new RecordingSender();

        dispatcher.dispatch(new TestSession("ws-command"),
                envelope("slash-rewind", "chat.send", sessionId, Map.of("query", "/rewind")), sender);

        assertThat(sender.frames).hasSize(1);
        assertThat(chunk(sender.frames.getFirst()).getPayload())
                .containsEntry("event_type", "chat.final")
                .containsEntry("remaining_records", 0)
                .containsEntry("rewound_turns", 1);
        assertThat(store.recentHistory(sessionId, 50)).isEmpty();
    }

    @Test
    void evolutionProposalAndControlRpcsAreDurableAndIdempotent() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        String sessionId = create(store, "evolution-session-token");
        AtomicInteger applies = new AtomicInteger();
        EvolutionApplier applier = new EvolutionApplier() {
            @Override
            public ApplyReceipt apply(EvolutionWorkflow workflow) {
                applies.incrementAndGet();
                return new ApplyReceipt(Map.of("revision", "skill-revision-2"), null);
            }

            @Override
            public void rollback(EvolutionWorkflow workflow, ApplyReceipt receipt) {
            }
        };
        EvolutionWorkflowService service = new EvolutionWorkflowService(
                new FileEvolutionWorkflowStore(temporaryDirectory.resolve("evolution")), applier);
        E2ARequestDispatcher dispatcher = new E2ARequestDispatcher(
                provider((ServeOrchestrator) null), provider((AgentReadiness) null),
                store, () -> false, service);
        TestSession socket = new TestSession("ws-evolution");
        RecordingSender proposed = new RecordingSender();

        dispatcher.dispatch(socket, envelope("proposal-token", "chat.send", sessionId,
                Map.of("query", "/evolve report-skill improve formatting")), proposed);
        Map<String, Object> workflow = asMap(chunk(proposed.frames.getFirst()).getPayload().get("workflow"));
        String workflowId = String.valueOf(workflow.get("id"));
        assertThat(workflow).containsEntry("state", "proposed").doesNotContainKey("request_token_hash");

        RecordingSender approved = new RecordingSender();
        dispatcher.dispatch(socket, envelope("approve", "evolution.approve", sessionId,
                Map.of("workflow_id", workflowId)), approved);
        assertThat(asMap(unary(approved.frames.getFirst()).getPayload().get("result")))
                .containsEntry("state", "approved");

        RecordingSender applied = new RecordingSender();
        dispatcher.dispatch(socket, envelope("apply", "evolution.apply", sessionId,
                Map.of("workflow_id", workflowId)), applied);
        dispatcher.dispatch(socket, envelope("apply-retry", "evolution.apply", sessionId,
                Map.of("workflow_id", workflowId)), applied);
        assertThat(applies).hasValue(1);
        assertThat(applied.frames).allSatisfy(frame -> assertThat(
                asMap(unary(frame).getPayload().get("result"))).containsEntry("state", "applied"));

        EvolutionWorkflowService restarted = new EvolutionWorkflowService(
                new FileEvolutionWorkflowStore(temporaryDirectory.resolve("evolution")), applier);
        assertThat(restarted.list(sessionId)).singleElement()
                .satisfies(saved -> assertThat(saved.state().name()).isEqualTo("APPLIED"));
    }

    @Test
    void persistsCodeSessionAndRoutesChatPastTheFormerModeGuard() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        E2ARequestDispatcher dispatcher = dispatcher(null, null, store);
        RecordingSender created = new RecordingSender();
        dispatcher.dispatch(new TestSession("ws-code"), envelope("create-code", "session.create", "", Map.of(
                "create_token", "code-token", "mode", "agent", "work_mode", "code",
                "project_id", "default_code")), created);
        AgentResponse response = unary(created.frames.get(0));
        assertThat(response.isOk()).isTrue();
        String sessionId = String.valueOf(response.getPayload().get("session_id"));

        RecordingSender chat = new RecordingSender();
        dispatcher.dispatch(new TestSession("ws-code-chat"), envelope("code-chat", "chat.send", sessionId,
                Map.of("query", "hello", "work_mode", "code")), chat);
        assertThat(unary(chat.frames.get(0)).getPayload()).containsEntry("code", "MODEL_NOT_CONFIGURED");
    }

    @Test
    void kvcPrepareFollowsTheInjectedBridgeAndLiveConfigRefresh() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        String sessionId = create(store, "kvc-token");
        store.appendHistory(sessionId, HistoryRecord.user("turn", "web", "question", 1.0D));
        E2ARequestDispatcher dispatcher = dispatcher(null, null, store);
        AtomicBoolean affinityOn = new AtomicBoolean(true);
        KvCacheApplicationOwner owner = new KvCacheApplicationOwner() {
            @Override
            protected boolean affinityEnabled() {
                return affinityOn.get();
            }

            @Override
            protected KvCacheSessionLifecycleParticipant createParticipant(KVCacheRuntime runtime) {
                return new KvCacheSessionLifecycleParticipant(kvcRuntime(), new SessionKvCacheTaskGuard(),
                        synchronousExecutor());
            }
        };
        owner.activateFromConfig();
        assertThat(owner.state()).isEqualTo(KvCacheApplicationOwner.State.ENABLED);
        dispatcher.setKvCacheLifecycleBridge(new KvCacheLifecycleBridge(owner));
        RecordingSender sender = new RecordingSender();

        dispatcher.dispatch(new TestSession("ws-kvc"), envelope("kvc-1", "session.kvc.prepare", sessionId,
                Map.of("session_id", sessionId, "intent_id", "intent-1", "view_id", "view-1")), sender);
        assertThat(unary(sender.frames.get(0)).getPayload())
                .containsEntry("outcome", "scheduled").containsEntry("scheduled", true);

        affinityOn.set(false);
        dispatcher.dispatch(new TestSession("ws-kvc"), envelope("kvc-2", "session.kvc.prepare", sessionId,
                Map.of("session_id", sessionId, "intent_id", "intent-2")), sender);
        assertThat(unary(sender.frames.get(1)).getPayload())
                .containsEntry("outcome", "disabled").containsEntry("scheduled", false);

        affinityOn.set(true);
        dispatcher.dispatch(new TestSession("ws-kvc"), envelope("kvc-3", "session.kvc.prepare", sessionId,
                Map.of("session_id", sessionId, "intent_id", "intent-3")), sender);
        assertThat(unary(sender.frames.get(2)).getPayload()).containsEntry("outcome", "scheduled");
    }

    @Test
    void kvcPrepareRejectsUnknownSessionsAndDisabledBridgesStayStable() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        E2ARequestDispatcher dispatcher = dispatcher(null, null, store);
        RecordingSender sender = new RecordingSender();

        dispatcher.dispatch(new TestSession("ws-kvc-missing"), envelope("kvc-missing", "session.kvc.prepare",
                "", Map.of("session_id", "ghost-session")), sender);
        assertThat(unary(sender.frames.get(0)).getPayload()).containsEntry("code", "SESSION_NOT_FOUND");

        String sessionId = create(store, "kvc-off-token");
        dispatcher.dispatch(new TestSession("ws-kvc-off"), envelope("kvc-off", "session.kvc.prepare",
                sessionId, Map.of()), sender);
        assertThat(unary(sender.frames.get(1)).getPayload())
                .containsEntry("outcome", "disabled").containsEntry("scheduled", false);
    }

    private static KVCacheRuntime kvcRuntime() {
        return new KVCacheRuntime(new KVCacheConfig(0.5D, 0.5D, 0.5D), null,
                synchronousExecutor(), java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
    }

    private static E2ARequestDispatcher dispatcher(ServeOrchestrator orchestrator, AgentReadiness readiness,
            FileSessionStore store) {
        return new E2ARequestDispatcher(provider(orchestrator), provider(readiness), store, () -> true,
                synchronousExecutor());
    }

    @Test
    void pluginsReloadIsRejectedWithoutTheReloadService() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        E2ARequestDispatcher dispatcher = dispatcher(null, null, store);
        RecordingSender sender = new RecordingSender();

        dispatcher.dispatch(new TestSession("ws-plugins-unavailable"),
                envelope("plugins-reload-missing", "plugins.reload", "", Map.of()), sender);

        assertThat(unary(sender.frames.get(0)).getPayload())
                .containsEntry("code", "CAPABILITY_NOT_AVAILABLE");
    }

    @Test
    void pluginsReloadRejectsInvalidFileNamesAndMissingFiles() throws Exception {
        FileSessionStore store = new FileSessionStore(temporaryDirectory);
        // A started host with no plugins installed: the validation paths and
        // the REJECTED report flow are exercised without a live plugin.
        com.openjiuwen.swarm.plugin.host.PluginHost host =
                com.openjiuwen.swarm.plugin.host.PluginHost
                        .create(temporaryDirectory.resolve("data"))
                        .start(temporaryDirectory.resolve("data"),
                                com.openjiuwen.swarm.plugin.host.PluginHost.defaultHostFactoryProvider());
        try {
            com.openjiuwen.swarm.server.runtime.plugin.PluginReloadService reloadService =
                    new com.openjiuwen.swarm.server.runtime.plugin.PluginReloadService(
                            host,
                            com.openjiuwen.swarm.server.runtime.agent.ReloadableAgentHandler.wrap(
                                    AgentHandlerImpl::new));
            E2ARequestDispatcher dispatcher = new E2ARequestDispatcher(
                    provider(null), provider(null), store, () -> true,
                    new EvolutionWorkflowService(
                            new FileEvolutionWorkflowStore(temporaryDirectory.resolve("evolution")),
                            EvolutionApplier.unavailable()),
                    synchronousExecutor(), null, null, null, null, null, reloadService);
            RecordingSender sender = new RecordingSender();
            TestSession socket = new TestSession("ws-plugins");

            dispatcher.dispatch(socket, envelope("plugins-bad-name", "plugins.reload", "",
                    Map.of("jar_file_name", "../escape.jar")), sender);
            assertThat(unary(sender.frames.get(0)).getPayload()).containsEntry("code", "BAD_REQUEST");

            dispatcher.dispatch(socket, envelope("plugins-missing-jar", "plugins.reload", "",
                    Map.of("jar_file_name", "missing.jar")), sender);
            assertThat(unary(sender.frames.get(1)).getPayload()).containsEntry("code", "BAD_REQUEST");

            dispatcher.dispatch(socket, envelope("plugins-no-name", "plugins.reload", "", Map.of()), sender);
            assertThat(unary(sender.frames.get(2)).getPayload()).containsEntry("code", "BAD_REQUEST");
        } finally {
            host.stop();
        }
    }

    /** Minimal AgentHandler impl used only to satisfy the reload-service factory. */
    private static final class AgentHandlerImpl
            implements com.openjiuwen.service.spec.spi.AgentHandler {
        @Override public Optional<Object> prepareTask(ServeRequest request) {
            return Optional.empty();
        }

        @Override public void completeTask(Optional<Object> taskToken) {
        }

        @Override public QueryResponse query(ServeRequest request) {
            return new QueryResponse();
        }

        @Override public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            observer.onComplete();
        }
    }

    /**
     * Synchronous executor used by tests so that {@link E2ARequestDispatcher#sendActive}
     * writes chunks in deterministic order. Production wires a bounded daemon executor.
     */
    private static java.util.concurrent.ExecutorService synchronousExecutor() {
        return new java.util.concurrent.AbstractExecutorService() {
            @Override public void shutdown() { }
            @Override public java.util.List<Runnable> shutdownNow() { return java.util.List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return true; }
            @Override public boolean awaitTermination(long timeout, java.util.concurrent.TimeUnit unit) {
                return true;
            }
            @Override public void execute(Runnable command) { command.run(); }
        };
    }

    private static String create(FileSessionStore store, String token) {
        return store.create(new SessionCreateRequest(token, "web", "alice", "", "agent",
                "work", "model", "default", "")).metadata().sessionId();
    }

    private static E2AEnvelope envelope(String requestId, String method, String sessionId,
            Map<String, Object> params) {
        E2AEnvelope envelope = new E2AEnvelope();
        envelope.setRequestId(requestId);
        envelope.setChannel("web");
        envelope.setUserId("alice");
        envelope.setSessionId(sessionId);
        envelope.setMethod(method);
        envelope.setParams(new LinkedHashMap<>(params));
        envelope.setStream(true);
        return envelope;
    }

    private static AgentResponse unary(Map<String, Object> wire) {
        return WireCodec.parseAgentServerWireUnary(wire);
    }

    private static AgentResponseChunk chunk(Map<String, Object> wire) {
        return WireCodec.parseAgentServerWireChunk(wire);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    private static AgentReadiness ready() {
        return new AgentReadiness() {
            @Override public boolean isProcessUp() { return true; }
            @Override public boolean isAgentLoaded() { return true; }
        };
    }

    private static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
            @Override public T getObject() { return value; }
            @Override public T getIfAvailable() { return value; }
        };
    }

    private static final class RecordingSender implements E2ARequestDispatcher.WireSender {
        private final List<Map<String, Object>> frames = new java.util.concurrent.CopyOnWriteArrayList<>();
        @Override public void send(WebSocketSession session, Map<String, Object> wire) {
            frames.add(wire);
        }
    }

    private static final class DeferredOrchestrator implements ServeOrchestrator {
        private volatile ServeRequest request;
        private volatile QueryStreamObserver observer;
        private String cancelledSession;
        @Override public QueryResponse query(ServeRequest request) { return new QueryResponse(); }
        @Override public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            this.request = request;
            this.observer = observer;
        }
        @Override public void cancelActive(String conversationId) { cancelledSession = conversationId; }
        @Override public void resetConversation(String conversationId) { }
    }

    private static final class CapturingTeamTransport implements TeamMemberTransport {
        private final java.util.concurrent.CompletableFuture<Outcome> future =
                new java.util.concurrent.CompletableFuture<>();
        private EventSink events;

        @Override
        public java.util.concurrent.CompletableFuture<Outcome> invoke(Request request, EventSink events) {
            this.events = events;
            return future;
        }

        @Override
        public String type() {
            return "local";
        }
    }

    private static final class TestSession implements WebSocketSession {
        private final String id;
        private boolean open = true;
        private TestSession(String id) { this.id = id; }
        @Override public String getId() { return id; }
        @Override public URI getUri() { return URI.create("ws://127.0.0.1/ws"); }
        @Override public HttpHeaders getHandshakeHeaders() { return HttpHeaders.EMPTY; }
        @Override public Map<String, Object> getAttributes() { return Map.of(); }
        @Override public Principal getPrincipal() { return null; }
        @Override public InetSocketAddress getLocalAddress() { return null; }
        @Override public InetSocketAddress getRemoteAddress() { return null; }
        @Override public String getAcceptedProtocol() { return ""; }
        @Override public void setTextMessageSizeLimit(int messageSizeLimit) { }
        @Override public int getTextMessageSizeLimit() { return 65536; }
        @Override public void setBinaryMessageSizeLimit(int messageSizeLimit) { }
        @Override public int getBinaryMessageSizeLimit() { return 65536; }
        @Override public List<WebSocketExtension> getExtensions() { return List.of(); }
        @Override public void sendMessage(WebSocketMessage<?> message) { }
        @Override public boolean isOpen() { return open; }
        @Override public void close() { open = false; }
        @Override public void close(CloseStatus status) { open = false; }
    }
}
