package com.openjiuwen.swarm.server.e2a;

import static org.assertj.core.api.Assertions.assertThat;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.lifecycle.AgentReadiness;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.extensions.ExtensionRegistry;
import com.openjiuwen.swarm.common.extensions.DefaultExtensionRegistry;
import com.openjiuwen.swarm.common.extensions.ExtensionConfig;
import com.openjiuwen.swarm.common.session.FileSessionStore;
import com.openjiuwen.swarm.common.session.SessionCreateRequest;
import com.openjiuwen.swarm.common.session.SessionStore;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

class E2AWireHandlerTest {
    @TempDir
    Path temporaryDirectory;

    private Path originalHome;

    @BeforeEach
    void configureTestModel() throws Exception {
        originalHome = Paths.getUserHome();
        Paths.setUserHome(temporaryDirectory.resolve("home"), false);
        Files.createDirectories(Paths.getConfigDir());
        Config.setConfig(Map.of("models", Map.of("defaults", List.of(Map.of(
                "model_client_config", Map.of("model_name", "test-model", "api_base",
                        "https://model.example/v1", "api_key", "test-secret",
                        "client_provider", "OpenAI"),
                "model_config_obj", Map.of(), "is_default", true)))));
    }

    @AfterEach
    void restoreHome() {
        Paths.setUserHome(originalHome, false);
    }

    @Test
    void sendsConnectionAckAndTextStreamAfterExtensionHook() throws Exception {
        RecordingOrchestrator orchestrator = new RecordingOrchestrator(Mode.UNARY);
        ExtensionRegistry registry = registry();
        E2AWireHandler handler = handler(orchestrator, readiness(true), registry);
        RecordingSession session = new RecordingSession();

        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage(frame(false, "request-1")));
        handler.afterConnectionClosed(session, CloseStatus.NORMAL);

        assertThat(session.frames).hasSize(4);
        assertThat(session.frames.get(0)).contains("connection.ack");
        assertThat(session.frames.get(1)).contains("e2a.chunk", "chat.delta", "piece", "request-1");
        assertThat(session.frames.get(2)).contains("context.usage", "local_estimate");
        assertThat(session.frames.get(3)).contains("e2a.complete", "chat.final", "cancelled");
        assertThat(orchestrator.request).isNotNull();
        assertThat(orchestrator.request.lastUserQuery())
                .startsWith("你收到一条消息：\n")
                .contains("\"source\":\"web\"", "\"content\":\"hello\"", "\"type\":\"user input\"");
    }

    @Test
    void handlesInvalidJsonReadinessAndMissingOrchestrator() throws Exception {
        RecordingSession invalid = new RecordingSession();
        handler(null, null, null).handleTextMessage(invalid, new TextMessage("{"));
        assertThat(invalid.frames).singleElement()
                .satisfies(frame -> assertThat(frame).contains("E2A.INVALID_JSON"));

        RecordingSession unavailable = new RecordingSession();
        handler(new RecordingOrchestrator(Mode.UNARY), readiness(false), null)
                .handleTextMessage(unavailable, new TextMessage(frame(false, "request-2")));
        assertThat(unavailable.frames).singleElement()
                .satisfies(frame -> assertThat(frame).contains("MODEL_NOT_CONFIGURED"));

        RecordingSession missing = new RecordingSession();
        handler(null, readiness(true), null).handleTextMessage(missing, new TextMessage(frame(false, "")));
        assertThat(missing.frames).singleElement()
                .satisfies(frame -> assertThat(frame).contains("MODEL_NOT_CONFIGURED"));
    }

    @Test
    void isolatesBeforeHookFailureAndUnaryExecutionFailure() throws Exception {
        DefaultExtensionRegistry registry = registry();
        registry.registerHook(com.openjiuwen.swarm.common.extensions.AgentServerHookEvents.BEFORE_CHAT_REQUEST,
                ignored -> CompletableFuture.failedFuture(new IllegalStateException("hook denied")), 0);
        RecordingSession hookFailure = new RecordingSession();
        handler(new RecordingOrchestrator(Mode.UNARY), readiness(true), registry)
                .handleTextMessage(hookFailure, new TextMessage(frame(false, "request-3")));
        assertThat(hookFailure.frames).singleElement()
                .satisfies(frame -> assertThat(frame).contains("EXTENSION_HOOK_ERROR", "hook denied"));

        RecordingSession executionFailure = new RecordingSession();
        handler(new RecordingOrchestrator(Mode.FAIL_UNARY), readiness(true), null)
                .handleTextMessage(executionFailure, new TextMessage(frame(false, "request-4")));
        assertThat(executionFailure.frames).hasSize(2);
        assertThat(executionFailure.frames.get(0)).contains("AGENT_EXECUTION_ERROR", "query failed");
        assertThat(executionFailure.frames.get(1)).contains("chat.final");
    }

    @Test
    void forwardsStreamingChunksCompletionAndErrorsAndHonorsClosedSession() throws Exception {
        RecordingSession stream = new RecordingSession();
        handler(new RecordingOrchestrator(Mode.STREAM), readiness(true), null)
                .handleTextMessage(stream, new TextMessage(frame(true, "request-5")));
        assertThat(stream.frames).hasSize(3).allMatch(value -> value.contains("e2a."));
        assertThat(stream.frames.get(0)).contains("piece");
        assertThat(stream.frames.get(1)).contains("context.usage", "local_estimate");
        assertThat(stream.frames.get(2)).contains("chat.final", "cancelled");

        RecordingSession streamError = new RecordingSession();
        handler(new RecordingOrchestrator(Mode.STREAM_ERROR), readiness(true), null)
                .handleTextMessage(streamError, new TextMessage(frame(true, "request-6")));
        assertThat(streamError.frames).hasSize(2);
        assertThat(streamError.frames.get(0)).contains("chat.error", "AGENT_STREAM_ERROR", "stream failed");
        assertThat(streamError.frames.get(1)).contains("chat.final");

        RecordingSession closed = new RecordingSession();
        closed.open = false;
        handler(new RecordingOrchestrator(Mode.STREAM), readiness(true), null)
                .handleTextMessage(closed, new TextMessage(frame(true, "request-7")));
        assertThat(closed.frames).isEmpty();
    }

    private E2AWireHandler handler(ServeOrchestrator orchestrator, AgentReadiness readiness,
            ExtensionRegistry registry) {
        FileSessionStore fileStore = new FileSessionStore(temporaryDirectory.resolve(UUID.randomUUID().toString()));
        fileStore.create(new SessionCreateRequest("token", "web", "alice", "", "agent",
                "work", "test-model", "default", ""));
        String allocated = fileStore.list(1, 0).sessions().get(0).sessionId();
        SessionStore store = fileStore;
        if (!"session-1".equals(allocated)) {
            // Tests use a stable wire id; seed its metadata by rewriting the frame helper through a delegating store.
            store = new AliasedSessionStore(fileStore, allocated);
        }
        E2ARequestDispatcher dispatcher = new E2ARequestDispatcher(
                provider(orchestrator), provider(readiness), store, () -> true,
                synchronousExecutor());
        return new E2AWireHandler(provider(orchestrator), provider(readiness), provider(registry),
                dispatcher, synchronousExecutor(), /* wrapSessions */ false);
    }

    /**
     * Synchronous executor used by handler/dispatcher factories so tests observe frames
     * in deterministic order. Production wires a bounded daemon executor instead.
     */
    private static java.util.concurrent.ExecutorService synchronousExecutor() {
        java.util.concurrent.AbstractExecutorService sync = new java.util.concurrent.AbstractExecutorService() {
            @Override public void shutdown() { }
            @Override public java.util.List<Runnable> shutdownNow() { return java.util.List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return true; }
            @Override public boolean awaitTermination(long timeout, java.util.concurrent.TimeUnit unit) { return true; }
            @Override public void execute(Runnable command) { command.run(); }
        };
        return sync;
    }

    private static DefaultExtensionRegistry registry() {
        return new DefaultExtensionRegistry(new ExtensionConfig(Map.of(),
                org.slf4j.LoggerFactory.getLogger(E2AWireHandlerTest.class)));
    }

    private static AgentReadiness readiness(boolean ready) {
        return new AgentReadiness() {
            @Override public boolean isProcessUp() { return true; }
            @Override public boolean isAgentLoaded() { return ready; }
        };
    }

    private static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
            @Override public T getObject() { return value; }
            @Override public T getIfAvailable() { return value; }
        };
    }

    private static String frame(boolean stream, String requestId) {
        return Json.stringify(Map.of(
                "protocol_version", "1.0", "request_id", requestId, "channel", "web",
                "session_id", "session-1", "user_id", "alice", "method", "chat.send",
                "is_stream", stream, "params", Map.of("query", "hello")));
    }

    private enum Mode { UNARY, FAIL_UNARY, STREAM, STREAM_ERROR }

    private static final class RecordingOrchestrator implements ServeOrchestrator {
        private final Mode mode;
        private ServeRequest request;
        private RecordingOrchestrator(Mode mode) { this.mode = mode; }
        @Override public QueryResponse query(ServeRequest request) {
            this.request = request;
            if (mode == Mode.FAIL_UNARY) throw new IllegalStateException("query failed");
            return new QueryResponse(Map.of("content", "answer"), request.getConversationId());
        }
        @Override public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            this.request = request;
            if (mode == Mode.FAIL_UNARY) {
                throw new IllegalStateException("query failed");
            }
            if (mode == Mode.STREAM_ERROR) {
                observer.onError(new IllegalStateException("stream failed"));
                return;
            }
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("content", "piece")));
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of("content", "interrupted")));
            observer.onComplete();
        }
        @Override public void cancelActive(String conversationId) { }
        @Override public void resetConversation(String conversationId) { }
    }

    private static final class AliasedSessionStore implements com.openjiuwen.swarm.common.session.SessionStore {
        private final FileSessionStore delegate;
        private final String allocated;
        private AliasedSessionStore(FileSessionStore delegate, String allocated) {
            this.delegate = delegate;
            this.allocated = allocated;
        }
        private String id(String value) { return "session-1".equals(value) ? allocated : value; }
        @Override public com.openjiuwen.swarm.common.session.SessionCreateResult create(SessionCreateRequest request) {
            return delegate.create(request);
        }
        @Override public java.util.Optional<com.openjiuwen.swarm.common.session.SessionMetadata> get(String id) {
            return delegate.get(id(id));
        }
        @Override public com.openjiuwen.swarm.common.session.SessionPage list(int limit, int offset) {
            return delegate.list(limit, offset);
        }
        @Override public void markProcessing(String id, boolean value) { delegate.markProcessing(id(id), value); }
        @Override public void appendHistory(String id, com.openjiuwen.swarm.common.session.HistoryRecord record) {
            delegate.appendHistory(id(id), record);
        }
        @Override public com.openjiuwen.swarm.common.session.HistoryPage historyPage(String id, int page, int size) {
            return delegate.historyPage(id(id), page, size);
        }
        @Override public List<com.openjiuwen.swarm.common.session.HistoryRecord> recentHistory(String id, int limit) {
            return delegate.recentHistory(id(id), limit);
        }
        @Override public java.util.Optional<com.openjiuwen.swarm.common.session.SessionContextUsage>
                getContextUsage(String id) {
            return delegate.getContextUsage(id(id));
        }
        @Override public void saveContextUsage(String id,
                com.openjiuwen.swarm.common.session.SessionContextUsage usage) {
            delegate.saveContextUsage(id(id), usage);
        }
    }

    private static final class RecordingSession implements WebSocketSession {
        private final List<String> frames = new ArrayList<>();
        private boolean open = true;
        @Override public String getId() { return "ws-1"; }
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
        @Override public void sendMessage(WebSocketMessage<?> message) {
            frames.add(String.valueOf(message.getPayload()));
        }
        @Override public boolean isOpen() { return open; }
        @Override public void close() { open = false; }
        @Override public void close(CloseStatus status) { open = false; }
    }
}
