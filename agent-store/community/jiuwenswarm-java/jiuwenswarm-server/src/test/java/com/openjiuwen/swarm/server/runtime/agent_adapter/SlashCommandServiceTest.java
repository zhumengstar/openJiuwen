/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.common.session.FileSessionStore;
import com.openjiuwen.swarm.common.session.HistoryRecord;
import com.openjiuwen.swarm.common.session.SessionCreateRequest;
import com.openjiuwen.swarm.common.session.SessionMetadata;
import com.openjiuwen.swarm.server.runtime.agent_adapter.SlashCommandService.AuthorizationDecision;
import com.openjiuwen.swarm.server.runtime.agent_adapter.SlashCommandService.CommandRequest;
import com.openjiuwen.swarm.server.runtime.agent_adapter.UserTurn.UserTurnRec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

class SlashCommandServiceTest {
    @TempDir
    Path temporaryDirectory;

    private FileSessionStore sessions;
    private RecordingOrchestrator orchestrator;
    private SessionMetadata session;

    @BeforeEach
    void setUp() {
        sessions = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        orchestrator = new RecordingOrchestrator();
        session = sessions.create(new SessionCreateRequest("token", "web", "user-1", "title",
                "agent", "work", "model", "default", temporaryDirectory.toString())).metadata();
        sessions.appendHistory(session.sessionId(), HistoryRecord.user("r1", "web", "hello", 1));
        sessions.appendHistory(session.sessionId(), HistoryRecord.assistant(
                "r1", "web", "world", 2, "complete", "", 0, Map.of()));
    }

    @Test
    void deniedCommandDoesNotMutateSession() {
        SlashCommandService service = service((request, intent) -> AuthorizationDecision.deny("not allowed"));
        var result = service.execute(request("/rewind", Map.of("principal", "user-1"), "retry"));

        assertThat(result.success()).isFalse();
        assertThat(result.code()).isEqualTo("COMMAND_FORBIDDEN");
        assertThat(sessions.recentHistory(session.sessionId(), 10)).hasSize(2);
        assertThat(orchestrator.resetSession).isNull();
    }

    @Test
    void rewindMutatesHistoryThenResetsRuntime() {
        SlashCommandService service = service((request, intent) -> AuthorizationDecision.allow());
        var result = service.execute(request("/rewind", Map.of("principal", "user-1"), "retry"));

        assertThat(result.success()).isTrue();
        assertThat(result.payload()).containsEntry("remaining_records", 0);
        assertThat(orchestrator.resetSession).isEqualTo(session.sessionId());
    }

    @Test
    void compactUsesTypedBoundaryAndReturnsCapabilityError() {
        SlashCommandService service = new SlashCommandService(sessions, orchestrator,
                SlashCommandService.ContextCompactor.unavailable(), null,
                (request, intent) -> AuthorizationDecision.allow());
        var result = service.execute(request("/compact summary", Map.of("principal", "user-1"), "retry"));

        assertThat(result.success()).isFalse();
        assertThat(result.code()).isEqualTo("CAPABILITY_NOT_AVAILABLE");
    }

    @Test
    void promptCommandIsParsedButNotExecuted() {
        SlashCommandService service = service((request, intent) -> AuthorizationDecision.allow());
        var result = service.execute(request("/statusline show branch", Map.of("principal", "user-1"), "retry"));
        assertThat(result.handled()).isFalse();
    }

    private SlashCommandService service(SlashCommandService.CommandAuthorizer authorizer) {
        return new SlashCommandService(sessions, orchestrator,
                (sessionId, options) -> Map.of("compacted", true), null, authorizer);
    }

    private CommandRequest request(String text, Map<String, Object> permission, String token) {
        UserTurnRec turn = new UserTurnRec(text, "web", "en", Map.of(), List.of(), List.of(), Map.of(),
                session.sessionId(), "default", temporaryDirectory.toString(), "agent", "work",
                permission, null);
        return new CommandRequest(turn, "user-1", token);
    }

    private static final class RecordingOrchestrator implements ServeOrchestrator {
        private String resetSession;

        @Override
        public QueryResponse query(ServeRequest request) {
            return null;
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        }

        @Override
        public void cancelActive(String conversationId) {
        }

        @Override
        public void resetConversation(String conversationId) {
            resetSession = conversationId;
        }
    }
}
