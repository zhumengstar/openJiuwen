package com.openjiuwen.swarm.tests;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.lifecycle.AgentReadiness;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.e2a.GatewayNormalize;
import com.openjiuwen.swarm.common.e2a.WireCodec;
import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.swarm.common.project.FileProjectStore;
import com.openjiuwen.swarm.common.project.ProjectDiffService;
import com.openjiuwen.swarm.common.project.ProjectMetadata;
import com.openjiuwen.swarm.common.session.FileSessionStore;
import com.openjiuwen.swarm.gateway.AppGateway;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;
import com.openjiuwen.swarm.gateway.channel_manager.web.WebChannel;
import com.openjiuwen.swarm.gateway.channel_manager.web.WebChannelConfig;
import com.openjiuwen.swarm.gateway.channel_manager.web.WebHandlers;
import com.openjiuwen.swarm.gateway.channel_manager.web.WebInboundDisposition;
import com.openjiuwen.swarm.gateway.channel_manager.web.WebInboundDispatcher;
import com.openjiuwen.swarm.server.e2a.E2ARequestDispatcher;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.nio.file.Files;
import java.security.Principal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

@Tag("integration")
class WebUiTextChatIT {
    @TempDir
    Path temporaryDirectory;

    private WebChannel channel;
    private ServeOrchestrator runtime;
    private E2ARequestDispatcher dispatcher;

    @AfterEach
    void closeResources() {
        if (channel != null) {
            channel.stop().join();
        }
        if (dispatcher != null) {
            dispatcher.shutdown();
        }
        if (runtime instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        }
    }

    @Test
    void completesWebSocketSessionStreamHistoryAndIsolationLoop() throws Exception {
        int port = freePort();
        FileSessionStore store = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        runtime = new DelayedAgent();
        dispatcher = new E2ARequestDispatcher(provider(runtime), provider(ready()), store, () -> true);

        WebChannelConfig config = new WebChannelConfig();
        config.setEnabled(true);
        config.setHost("127.0.0.1");
        config.setPort(port);
        config.setPath("/ws");
        channel = new WebChannel(config, new RobotMessageRouter());
        WebHandlers.register(new WebHandlers.WebHandlersBindParams(channel, null, null, null,
                null, null, null, null, store));
        channel.onMessage((WebInboundDispatcher) message -> routeUpstream(message));
        channel.start().join();

        BrowserSocket first = BrowserSocket.connect(port);
        first.send(request("create-1", "session.create", Map.of(
                "create_token", "browser-token", "mode", "agent", "work_mode", "work")));
        Map<String, Object> created = first.await(frame -> "res".equals(frame.get("type"))
                && "create-1".equals(frame.get("id")));
        String sessionId = string(payload(created).get("session_id"));
        assertThat(sessionId).startsWith("session-");

        first.send(request("chat-1", "chat.send", Map.of(
                "session_id", sessionId, "mode", "agent", "work_mode", "work", "content", "hello")));
        Map<String, Object> accepted = first.await(frame -> "res".equals(frame.get("type"))
                && "chat-1".equals(frame.get("id")));
        assertThat(payload(accepted)).containsEntry("accepted", true).containsEntry("session_id", sessionId);
        Map<String, Object> reasoning = first.await(event("chat.reasoning"));
        Map<String, Object> firstDelta = first.await(event("chat.delta"));
        Map<String, Object> secondDelta = first.await(event("chat.delta"));
        Map<String, Object> terminal = first.await(event("chat.final"));
        assertThat(payload(reasoning)).containsEntry("content", "checking context").containsEntry("seq", 1);
        assertThat(payload(firstDelta)).containsEntry("content", "hello ").containsEntry("seq", 2);
        assertThat(payload(secondDelta)).containsEntry("content", "world").containsEntry("seq", 3);
        assertThat(payload(terminal)).containsEntry("content", "hello world").containsEntry("is_complete", true)
                .containsEntry("stream_id", "chat-1").containsEntry("reasoning_content", "checking context");

        first.send(request("history-1", "history.get", Map.of("session_id", sessionId, "page_idx", 1)));
        first.await(frame -> "res".equals(frame.get("type")) && "history-1".equals(frame.get("id")));
        Map<String, Object> userHistory = first.await(frame -> event("history.message").test(frame)
                && "user".equals(historyRecord(frame).get("role")));
        Map<String, Object> assistantHistory = first.await(frame -> event("history.message").test(frame)
                && "assistant".equals(historyRecord(frame).get("role")));
        Map<String, Object> historyDone = first.await(frame -> event("history.message").test(frame)
                && "done".equals(payload(frame).get("status")));
        assertThat(historyRecord(userHistory)).containsEntry("content", "hello");
        assertThat(historyRecord(assistantHistory)).containsEntry("content", "hello world")
                .containsEntry("reasoning_content", "checking context")
                .containsKey("reasoning_updated_at");
        assertThat(historyRecord(assistantHistory).get("event_type"))
                .isIn("chat.final", "history.message");
        assertThat(payload(historyDone)).containsEntry("total_pages", 1);

        first.send(request("list-1", "session.list", Map.of()));
        Map<String, Object> listed = first.await(frame -> "res".equals(frame.get("type"))
                && "list-1".equals(frame.get("id")));
        assertThat((List<?>) payload(listed).get("sessions")).hasSize(1);

        BrowserSocket second = BrowserSocket.connect(port);
        second.send(request("leak-check", "chat.send", Map.of(
                "session_id", sessionId, "mode", "agent", "work_mode", "work", "content", "blocked")));
        Map<String, Object> collision = second.await(frame -> "leak-check".equals(frame.get("id")));
        assertThat(collision).containsEntry("ok", false).containsEntry("code", "SESSION_IN_USE");
        assertThat(second.frames()).noneMatch(frame -> "chat.delta".equals(frame.get("event")));

        second.close();
        first.close();
    }

    @Test
    void selectsCodeProjectStreamsAnEditAndRestoresTurnDiffAfterSessionSwitch() throws Exception {
        int port = freePort();
        Path sessionsRoot = Files.createDirectories(temporaryDirectory.resolve("sessions"));
        Path repository = Files.createDirectories(temporaryDirectory.resolve("repository"));
        git(repository, "init", "--initial-branch=main", ".");
        git(repository, "config", "user.name", "JiuwenSwarm Test");
        git(repository, "config", "user.email", "test@example.invalid");
        Files.writeString(repository.resolve("README.md"), "before\n");
        git(repository, "add", "README.md");
        git(repository, "commit", "-m", "initial");

        FileSessionStore store = new FileSessionStore(sessionsRoot);
        FileProjectStore projects = new FileProjectStore(temporaryDirectory.resolve("projects.json"),
                temporaryDirectory.resolve("managed-projects"));
        ProjectMetadata project = projects.createOrRestore("Temporary code project",
                repository.toString(), "code").project();
        ProjectDiffService diffs = new ProjectDiffService(sessionsRoot);
        runtime = new CodeEditingAgent(repository);
        dispatcher = new E2ARequestDispatcher(provider(runtime), provider(ready()), store, () -> true, diffs);

        WebChannelConfig config = new WebChannelConfig();
        config.setEnabled(true);
        config.setHost("127.0.0.1");
        config.setPort(port);
        config.setPath("/ws");
        channel = new WebChannel(config, new RobotMessageRouter());
        WebHandlers.register(new WebHandlers.WebHandlersBindParams(channel, null, null, null,
                null, null, null, null, store, null, projects,
                new com.openjiuwen.swarm.gateway.channel_manager.web.WorkspaceDirectoryService(), diffs));
        channel.onMessage((WebInboundDispatcher) this::routeUpstream);
        channel.start().join();

        BrowserSocket browser = BrowserSocket.connect(port, "/ws");
        browser.send(request("create-code", "session.create", Map.of(
                "create_token", "code-token", "mode", "agent", "work_mode", "code",
                "project_id", project.projectId(), "project_dir", repository.toString())));
        String sessionId = string(payload(browser.await(frame -> "create-code".equals(frame.get("id"))))
                .get("session_id"));

        BrowserSocket gitSocket = BrowserSocket.connect(port, "/ws/git");
        gitSocket.send(request("watch", "project.git.diff_watch", Map.of(
                "project_id", project.projectId(), "session_id", sessionId,
                "scope", "summary", "include_last_turn", true)));
        Map<String, Object> watchResponse = gitSocket.await(frame -> "watch".equals(frame.get("id")));
        assertThat(watchResponse).containsEntry("ok", true);

        browser.send(request("chat-code", "chat.send", Map.of(
                "session_id", sessionId, "mode", "agent", "work_mode", "code",
                "content", "Update README")));
        browser.await(frame -> "chat-code".equals(frame.get("id")));
        browser.await(event("chat.final"));
        Map<String, Object> changed = gitSocket.await(event("project.git.diff_changed"));
        assertThat(map(payload(changed).get("current"))).containsEntry("is_dirty", true);
        assertThat(Files.readString(repository.resolve("README.md"))).isEqualTo("after\n");
        assertThat(((CodeEditingAgent) runtime).lastRequest.getMetadata())
                .containsEntry("project_dir", repository.toString())
                .containsEntry("work_mode", "code");

        browser.send(request("other-session", "session.create", Map.of(
                "create_token", "other-token", "mode", "agent", "work_mode", "work")));
        browser.await(frame -> "other-session".equals(frame.get("id")));
        browser.send(request("switch-code", "session.switch", Map.of("session_id", sessionId)));
        browser.await(frame -> "switch-code".equals(frame.get("id")));
        browser.send(request("turn-list", "project.git.turn_diff_list", Map.of(
                "project_id", project.projectId(), "session_id", sessionId, "limit", 0)));
        Map<String, Object> turnsResponse = browser.await(frame -> "turn-list".equals(frame.get("id")));
        List<?> turns = (List<?>) payload(turnsResponse).get("turns");
        assertThat(turns).hasSize(1);
        assertThat(map(turns.get(0))).containsEntry("request_id", "chat-code")
                .containsEntry("status", "completed");
        assertThat(map(map(turns.get(0)).get("stats"))).containsEntry("files_changed", 1);

        assertThat(new ProjectDiffService(sessionsRoot)
                .listTurns(sessionId, 1, 0, true, true)).hasSize(1);
        gitSocket.close();
        browser.close();
    }

    private CompletableFuture<WebInboundDisposition> routeUpstream(Message message) {
        String method = message.getReqMethod() == null ? "" : message.getReqMethod().value();
        if (!List.of("session.create", "chat.send", "chat.interrupt", "history.get").contains(method)) {
            return CompletableFuture.completedFuture(WebInboundDisposition.CONTINUE_LOCAL);
        }
        Message normalized = AppGateway.normalizeGatewayMessage(message);
        E2AEnvelope envelope = GatewayNormalize.messageToE2aOrFallback(normalized);
        CompletableFuture.runAsync(() -> {
            try {
                dispatcher.dispatch(new ServerSocketSession("server-" + normalized.getChannelId()), envelope,
                        (ignored, wire) -> deliver(envelope, normalized.getSessionId(), wire));
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
        return CompletableFuture.completedFuture("session.create".equals(method)
                ? WebInboundDisposition.HANDLED : WebInboundDisposition.CONTINUE_LOCAL);
    }

    private void deliver(E2AEnvelope envelope, String routeSessionId, Map<String, Object> wire) {
        Message outbound;
        if (envelope.isStream()) {
            AgentResponseChunk chunk = WireCodec.parseAgentServerWireChunk(wire);
            outbound = new Message(chunk.getRequestId(), "event", chunk.getChannelId(), routeSessionId,
                    Map.of(), System.currentTimeMillis() / 1000.0D, true);
            outbound.setPayload(chunk.getPayload());
            Object eventType = chunk.getPayload() == null ? null : chunk.getPayload().get("event_type");
            if (eventType != null) {
                outbound.setEventType(EventType.fromRaw(String.valueOf(eventType)));
            }
        } else {
            AgentResponse response = WireCodec.parseAgentServerWireUnary(wire);
            outbound = new Message(response.getRequestId(), "res", response.getChannelId(), routeSessionId,
                    Map.of(), System.currentTimeMillis() / 1000.0D, response.isOk());
            outbound.setPayload(response.getPayload());
        }
        channel.send(outbound).join();
    }

    private static Predicate<Map<String, Object>> event(String name) {
        return frame -> "event".equals(frame.get("type")) && name.equals(frame.get("event"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payload(Map<String, Object> frame) {
        Object value = frame.get("payload");
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> historyRecord(Map<String, Object> frame) {
        Map<String, Object> outer = payload(frame);
        Object value = outer.get("message");
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : outer;
    }

    private static String request(String id, String method, Map<String, Object> params) {
        return Json.stringify(Map.of("type", "req", "id", id, "method", method, "params", params));
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            return socket.getLocalPort();
        }
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static void git(Path root, String... args) throws Exception {
        String[] command = new String[args.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = root.toString();
        System.arraycopy(args, 0, command, 3, args.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor()).as(output).isZero();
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

    private static final class DelayedAgent implements ServeOrchestrator, AutoCloseable {
        private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        @Override public QueryResponse query(ServeRequest request) { return new QueryResponse(); }
        @Override public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            executor.schedule(() -> observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                    "type", "llm_reasoning", "payload", Map.of("content", "checking context")))),
                    10, TimeUnit.MILLISECONDS);
            executor.schedule(() -> observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "hello ")),
                    20, TimeUnit.MILLISECONDS);
            executor.schedule(() -> observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK,
                    Map.of("content", "world"))), 40, TimeUnit.MILLISECONDS);
            // onComplete is value-returning, so the bare method reference matches both the
            // Runnable and Callable overloads of schedule; pin it to Runnable.
            executor.schedule((Runnable) observer::onComplete, 60, TimeUnit.MILLISECONDS);
        }
        @Override public void cancelActive(String conversationId) { }
        @Override public void resetConversation(String conversationId) { }
        @Override public void close() { executor.shutdownNow(); }
    }

    private static final class CodeEditingAgent implements ServeOrchestrator, AutoCloseable {
        private final Path repository;
        private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        private volatile ServeRequest lastRequest;

        private CodeEditingAgent(Path repository) {
            this.repository = repository;
        }

        @Override public QueryResponse query(ServeRequest request) { return new QueryResponse(); }

        @Override public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            lastRequest = request;
            executor.schedule(() -> {
                try {
                    Files.writeString(repository.resolve("README.md"), "after\n");
                    observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "updated"));
                    observer.onComplete();
                } catch (Exception error) {
                    observer.onError(error);
                }
            }, 20, TimeUnit.MILLISECONDS);
        }

        @Override public void cancelActive(String conversationId) { }
        @Override public void resetConversation(String conversationId) { }
        @Override public void close() { executor.shutdownNow(); }
    }

    private static final class BrowserSocket implements WebSocket.Listener {
        private final List<Map<String, Object>> frames = new CopyOnWriteArrayList<>();
        private final Object signal = new Object();
        private WebSocket socket;

        static BrowserSocket connect(int port) {
            return connect(port, "/ws");
        }

        static BrowserSocket connect(int port, String path) {
            BrowserSocket listener = new BrowserSocket();
            listener.socket = HttpClient.newHttpClient().newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + path), listener).join();
            return listener;
        }

        void send(String text) {
            socket.sendText(text, true).join();
        }

        Map<String, Object> await(Predicate<Map<String, Object>> predicate) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            synchronized (signal) {
                while (true) {
                    for (Map<String, Object> frame : new ArrayList<>(frames)) {
                        if (predicate.test(frame) && frames.remove(frame)) {
                            return frame;
                        }
                    }
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        throw new AssertionError("Timed out waiting for WebSocket frame; received=" + frames);
                    }
                    TimeUnit.NANOSECONDS.timedWait(signal, remaining);
                }
            }
        }

        List<Map<String, Object>> frames() {
            return List.copyOf(frames);
        }

        void close() {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }

        @Override public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            if (last) {
                frames.add(Json.parseMap(data.toString()));
                synchronized (signal) {
                    signal.notifyAll();
                }
            }
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }
    }

    private static final class ServerSocketSession implements WebSocketSession {
        private final String id;
        private ServerSocketSession(String id) { this.id = id; }
        @Override public String getId() { return id; }
        @Override public URI getUri() { return URI.create("ws://127.0.0.1:18093/ws"); }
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
        @Override public boolean isOpen() { return true; }
        @Override public void close() { }
        @Override public void close(CloseStatus status) { }
    }
}
