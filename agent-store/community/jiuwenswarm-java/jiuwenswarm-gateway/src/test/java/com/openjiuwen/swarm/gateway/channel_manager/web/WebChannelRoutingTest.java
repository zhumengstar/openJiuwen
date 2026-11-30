package com.openjiuwen.swarm.gateway.channel_manager.web;

import static org.assertj.core.api.Assertions.assertThat;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.project.FileProjectStore;
import com.openjiuwen.swarm.common.session.FileSessionStore;
import com.openjiuwen.swarm.common.session.SessionCreateRequest;
import com.openjiuwen.swarm.common.session.SessionContextUsage;
import com.openjiuwen.swarm.gateway.AppGateway;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.UpgradeRequest;
import org.eclipse.jetty.websocket.api.UpgradeResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.net.SocketAddress;
import java.time.Duration;

class WebChannelRoutingTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void slowConsumerTimesOutAndDoesNotBlockOtherConnections() {
        WebChannelConfig config = new WebChannelConfig();
        config.setEnabled(true);
        config.setSendTimeoutMillis(20);
        WebChannel channel = new WebChannel(config, new RobotMessageRouter());
        TestSession slow = (TestSession) socket(new ArrayList<>());
        slow.stall = true;
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> channel.sendResponse(slow, "slow", true,
                Map.of(), null, null).join()).hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);
        assertThat(slow.isOpen()).isFalse();
        List<String> output = new ArrayList<>();
        channel.sendResponse(socket(output), "healthy", true, Map.of(), null, null).join();
        assertThat(output).singleElement().asString().contains("healthy");
    }

    @Test
    void controlReplyGoesToRequesterNotToTheSessionOwner() {
        WebChannel channel = channel();
        channel.onMessage((WebInboundDispatcher) message ->
                CompletableFuture.completedFuture(WebInboundDisposition.HANDLED));
        List<String> ownerFrames = new ArrayList<>();
        List<String> requesterFrames = new ArrayList<>();
        Session owner = socket(ownerFrames);
        Session requester = socket(requesterFrames);
        channel.bindSession(owner, "team-session");
        channel.handleRawMessage(requester, request("snapshot-request", "team.snapshot",
                Map.of("session_id", "team-session")), Map.of()).join();
        Message reply = new Message("snapshot-request", "res", "web", "team-session", Map.of(), 1.0D, true);
        reply.setPayload(Map.of("members", List.of(), "members_source", "db"));
        channel.send(reply).join();
        assertThat(ownerFrames).isEmpty();
        assertThat(requesterFrames).singleElement().asString().contains("snapshot-request", "members_source");
    }

    @Test
    void chatIsForwardedAsStreamAndStillReceivesLocalAck() {
        WebChannel channel = channel();
        List<Message> forwarded = new ArrayList<>();
        channel.onMessage(message -> {
            forwarded.add(AppGateway.normalizeGatewayMessage(message));
            return CompletableFuture.completedFuture(WebInboundDisposition.CONTINUE_LOCAL);
        });
        channel.registerMethod("chat.send", (socket, requestId, params, sessionId) -> channel.sendResponse(
                socket, requestId, true, Map.of("accepted", true, "session_id", sessionId), null, null));
        List<String> output = new ArrayList<>();
        Session socket = socket(output);

        channel.handleRawMessage(socket, request("chat-1", "chat.send", Map.of(
                "session_id", "session-one", "content", "hello")), Map.of()).join();

        assertThat(forwarded).singleElement().satisfies(message -> {
            assertThat(message.isStream()).isTrue();
            assertThat(message.getParams()).containsEntry("is_stream", true).containsEntry("query", "hello");
        });
        assertThat(output).hasSize(1);
        assertThat(output.get(0)).contains("\"accepted\":true", "\"session_id\":\"session-one\"");
    }

    @Test
    void sessionCreateIsForwardedOnlyOnceWithoutLocalFallback() {
        WebChannel channel = channel();
        List<Message> forwarded = new ArrayList<>();
        channel.onMessage(message -> {
            forwarded.add(message);
            return CompletableFuture.completedFuture(WebInboundDisposition.HANDLED);
        });
        List<String> output = new ArrayList<>();

        channel.handleRawMessage(socket(output), request("create-1", "session.create",
                Map.of("create_token", "token")), Map.of()).join();

        assertThat(forwarded).hasSize(1);
        assertThat(output).isEmpty();
    }

    @Test
    void routesEventsToOwningSocketRejectsConcurrentWindowAndCleansDisconnect() {
        WebChannel channel = channel();
        channel.onMessage((WebInboundDispatcher) message ->
                CompletableFuture.completedFuture(WebInboundDisposition.HANDLED));
        List<String> firstOutput = new ArrayList<>();
        List<String> secondOutput = new ArrayList<>();
        Session first = socket(firstOutput);
        Session second = socket(secondOutput);
        channel.handleRawMessage(first, request("request-one", "chat.send",
                Map.of("session_id", "session-one", "content", "one")), Map.of()).join();
        channel.handleRawMessage(second, request("request-two", "chat.send",
                Map.of("session_id", "session-two", "content", "two")), Map.of()).join();

        Message delta = new Message("request-one", "event", "web", "session-one", Map.of(), 1.0D, true);
        delta.setPayload(new LinkedHashMap<>(Map.of(
                "event_type", "chat.delta", "content", "only-first", "seq", 1,
                "stream_id", "request-one")));
        channel.send(delta).join();

        assertThat(firstOutput).hasSize(1);
        assertThat(firstOutput.get(0)).contains("only-first", "\"seq\":1", "request-one");
        assertThat(secondOutput).isEmpty();

        channel.handleRawMessage(second, request("collision", "chat.send",
                Map.of("session_id", "session-one", "content", "blocked")), Map.of()).join();
        assertThat(secondOutput).hasSize(1);
        assertThat(secondOutput.get(0)).contains("SESSION_IN_USE");

        channel.removeClientRoutes(first);
        channel.handleRawMessage(second, request("after-close", "chat.send",
                Map.of("session_id", "session-one", "content", "allowed")), Map.of()).join();
        assertThat(secondOutput).hasSize(1);
    }

    @Test
    void exposesOnlyMaskedEnvironmentModelConfigurationAndEmptyMvpProjects() {
        WebChannel channel = channel();
        WebHandlers.register(new WebHandlers.WebHandlersBindParams(
                channel, null, null, null, null, null, null, null));
        channel.onMessage((WebInboundDispatcher) message ->
                CompletableFuture.completedFuture(WebInboundDisposition.CONTINUE_LOCAL));
        List<String> output = new ArrayList<>();
        Session socket = socket(output);

        channel.handleRawMessage(socket, request("config-1", "config.get", Map.of()), Map.of()).join();
        channel.handleRawMessage(socket, request("models-1", "models.list", Map.of()), Map.of()).join();
        channel.handleRawMessage(socket, request("projects-1", "project.list", Map.of()), Map.of()).join();

        Map<String, Object> configPayload = payload(Json.parseMap(output.get(0)));
        assertThat(configPayload.get("api_key")).isIn("", "********");
        assertThat(configPayload).containsKey("api_key_configured");
        String configuredKey = System.getenv("LLM_API_KEY");
        if (configuredKey != null && configuredKey.length() >= 8) {
            assertThat(output.get(0)).doesNotContain(configuredKey);
        }
        Map<String, Object> modelPayload = payload(Json.parseMap(output.get(1)));
        assertThat(modelPayload).containsKeys("models", "active_model");
        assertThat(payload(Json.parseMap(output.get(2))))
                .containsEntry("projects", List.of()).containsEntry("total", 0);
    }

    @Test
    void savesListsAndValidatesModelWithoutExposingItsSecret() throws Exception {
        Path originalHome = Paths.getUserHome();
        Paths.setUserHome(temporaryDirectory, false);
        java.nio.file.Files.createDirectories(Paths.getConfigDir());
        Config.setConfig(new LinkedHashMap<>());
        try {
            List<String> probedModels = new ArrayList<>();
            WebChannel channel = channel();
            WebHandlers.register(new WebHandlers.WebHandlersBindParams(
                    channel, null, null, null, null, null, null, null, null,
                    profile -> probedModels.add(profile.modelName())));
            channel.onMessage((WebInboundDispatcher) message ->
                    CompletableFuture.completedFuture(WebInboundDisposition.CONTINUE_LOCAL));
            List<String> output = new ArrayList<>();
            Session socket = socket(output);
            Map<String, Object> model = Map.of(
                    "model_name", "test-model",
                    "api_base", "https://models.example/v1",
                    "api_key", "test-secret-value",
                    "model_provider", "OpenAI",
                    "is_default", true);

            channel.handleRawMessage(socket, request("validate", "config.validate_model", Map.of(
                    "model", "test-model",
                    "api_base", "https://models.example/v1",
                    "api_key", "test-secret-value",
                    "model_provider", "OpenAI")), Map.of()).join();
            channel.handleRawMessage(socket, request("save", "config.save_all",
                    Map.of("models", List.of(model))), Map.of()).join();
            channel.handleRawMessage(socket, request("list", "models.list", Map.of()), Map.of()).join();
            channel.handleRawMessage(socket, request("config", "config.get", Map.of()), Map.of()).join();

            assertThat(probedModels).containsExactly("test-model");
            assertThat(output).allSatisfy(frame -> assertThat(frame).doesNotContain("test-secret-value"));
            assertThat(payload(Json.parseMap(output.get(0)))).containsEntry("valid", true);
            assertThat(payload(Json.parseMap(output.get(1))))
                    .containsEntry("models_count", 1).containsEntry("applied_without_restart", true);
            Map<String, Object> listed = payload(Json.parseMap(output.get(2)));
            assertThat(String.valueOf(listed.get("models"))).contains("********").doesNotContain("test-secret-value");
            assertThat(payload(Json.parseMap(output.get(3))))
                    .containsEntry("model_configured", true)
                    .containsEntry("setup_guide_enabled", "false");
        } finally {
            Paths.setUserHome(originalHome, false);
        }
    }

    @Test
    void persistsWebUiPermissionModeAndReportsItBack() throws Exception {
        Path originalHome = Paths.getUserHome();
        Paths.setUserHome(temporaryDirectory, false);
        java.nio.file.Files.createDirectories(Paths.getConfigDir());
        Config.setConfig(new LinkedHashMap<>());
        try {
            WebChannel channel = channel();
            WebHandlers.register(new WebHandlers.WebHandlersBindParams(
                    channel, null, null, null, null, null, null, null));
            channel.onMessage((WebInboundDispatcher) message ->
                    CompletableFuture.completedFuture(WebInboundDisposition.CONTINUE_LOCAL));
            List<String> output = new ArrayList<>();
            Session socket = socket(output);

            channel.handleRawMessage(socket, request("default", "config.set",
                    Map.of("permissions_enabled", "true")), Map.of()).join();
            channel.handleRawMessage(socket, request("read-default", "config.get", Map.of()), Map.of()).join();
            assertThat(payload(Json.parseMap(output.get(0))))
                    .containsEntry("updated", List.of("permissions_enabled"));
            assertThat(payload(Json.parseMap(output.get(1))))
                    .containsEntry("permissions_enabled", "true");

            channel.handleRawMessage(socket, request("full", "config.set",
                    Map.of("permissions_enabled", "false")), Map.of()).join();
            channel.handleRawMessage(socket, request("read-full", "config.get", Map.of()), Map.of()).join();
            assertThat(payload(Json.parseMap(output.get(3))))
                    .containsEntry("permissions_enabled", "false");
            channel.handleRawMessage(socket, request("profile-default", "config.set",
                    Map.of("permissions_profile", "default")), Map.of()).join();
            channel.handleRawMessage(socket, request("profile-read", "config.get", Map.of()), Map.of()).join();
            assertThat(payload(Json.parseMap(output.get(5))))
                    .containsEntry("permissions_enabled", "true").containsEntry("permissions_profile", "default");
            channel.handleRawMessage(socket, request("profile-full", "config.set",
                    Map.of("permissions_profile", "full_access")), Map.of()).join();
            channel.handleRawMessage(socket, request("profile-read-full", "config.get", Map.of()), Map.of()).join();
            assertThat(payload(Json.parseMap(output.get(7))))
                    .containsEntry("permissions_enabled", "false").containsEntry("permissions_profile", "full_access");
            channel.handleRawMessage(socket, request("profile-invalid", "config.set",
                    Map.of("permissions_profile", "automatic")), Map.of()).join();
            assertThat(Json.parseMap(output.get(8))).containsEntry("ok", false);
        } finally {
            Paths.setUserHome(originalHome, false);
        }
    }

    @Test
    void metadataReadDoesNotClaimSessionButValidatedSwitchDoes() {
        FileSessionStore store = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        String sessionId = store.create(new SessionCreateRequest("switch-token", "web", "alice", "",
                "agent", "work", "model", "default", "")).metadata().sessionId();
        store.saveContextUsage(sessionId, SessionContextUsage.of(8192, 512, false, "model"));
        WebChannel channel = channel();
        WebHandlers.register(new WebHandlers.WebHandlersBindParams(
                channel, null, null, null, null, null, null, null, store));
        channel.onMessage((WebInboundDispatcher) message -> {
            Object method = message.getMetadata().get("method");
            return CompletableFuture.completedFuture("chat.send".equals(method)
                    ? WebInboundDisposition.HANDLED : WebInboundDisposition.CONTINUE_LOCAL);
        });
        List<String> firstOutput = new ArrayList<>();
        List<String> secondOutput = new ArrayList<>();
        Session first = socket(firstOutput);
        Session second = socket(secondOutput);

        channel.handleRawMessage(first, request("metadata", "session.get_metadata",
                Map.of("session_id", sessionId)), Map.of()).join();
        channel.handleRawMessage(second, request("before-switch", "chat.send",
                Map.of("session_id", sessionId, "content", "allowed")), Map.of()).join();
        assertThat(secondOutput).isEmpty();

        channel.removeClientRoutes(second);
        channel.handleRawMessage(first, request("switch", "session.switch",
                Map.of("session_id", sessionId)), Map.of()).join();
        assertThat(firstOutput.get(firstOutput.size() - 1)).contains("context.usage", "context_max", "8192",
                "tokens_used", "512");
        channel.handleRawMessage(second, request("after-switch", "chat.send",
                Map.of("session_id", sessionId, "content", "blocked")), Map.of()).join();
        assertThat(secondOutput).singleElement().asString().contains("SESSION_IN_USE");
    }

    @Test
    void persistsProjectCrudAndAttributesBoundSessions() {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        FileProjectStore projects = new FileProjectStore(temporaryDirectory.resolve("agent/projects.json"),
                temporaryDirectory.resolve("workspace"));
        WebChannel channel = channel();
        WebHandlers.register(new WebHandlers.WebHandlersBindParams(
                channel, null, null, null, null, null, null, null, sessions,
                profile -> { }, projects));
        channel.onMessage((WebInboundDispatcher) message ->
                CompletableFuture.completedFuture(WebInboundDisposition.CONTINUE_LOCAL));
        List<String> output = new ArrayList<>();
        Session socket = socket(output);

        channel.handleRawMessage(socket, request("create-project", "project.create",
                Map.of("name", "Project One", "work_mode", "work")), Map.of()).join();
        Map<String, Object> created = payload(Json.parseMap(output.get(0)));
        String projectId = String.valueOf(created.get("project_id"));
        assertThat(projectId).matches("proj_[0-9a-f]{8}");

        channel.handleRawMessage(socket, request("create-session", "session.create", Map.of(
                "create_token", "project-session", "project_id", projectId,
                "work_mode", "work", "user_id", "alice")), Map.of()).join();
        channel.handleRawMessage(socket, request("project-sessions", "project.get_sessions",
                Map.of("project_id", projectId)), Map.of()).join();
        assertThat(String.valueOf(payload(Json.parseMap(output.get(2))).get("sessions")))
                .contains(projectId, "alice");

        channel.handleRawMessage(socket, request("rename-project", "project.rename",
                Map.of("project_id", projectId, "name", "Renamed")), Map.of()).join();
        channel.handleRawMessage(socket, request("pin-project", "project.pin",
                Map.of("project_id", projectId, "pinned", true)), Map.of()).join();
        channel.handleRawMessage(socket, request("remove-project", "project.remove",
                Map.of("project_id", projectId)), Map.of()).join();
        channel.handleRawMessage(socket, request("restore-project", "project.restore",
                Map.of("project_id", projectId)), Map.of()).join();
        channel.handleRawMessage(socket, request("list-projects", "project.list", Map.of()), Map.of()).join();

        assertThat(payload(Json.parseMap(output.get(3)))).containsEntry("name", "Renamed");
        assertThat(payload(Json.parseMap(output.get(4))))
                .containsEntry("pinned", true).containsEntry("pin_order", 1);
        assertThat(payload(Json.parseMap(output.get(5))))
                .containsEntry("hidden", true).containsEntry("affected_sessions", 1);
        assertThat(payload(Json.parseMap(output.get(6)))).containsEntry("hidden", false);
        assertThat(String.valueOf(payload(Json.parseMap(output.get(7))).get("projects")))
                .contains(projectId, "Renamed", "default", "default_code");
    }

    @Test
    void exposesReadOnlyGitStatusAndPersistsProbeSnapshot() {
        FileSessionStore sessions = new FileSessionStore(temporaryDirectory.resolve("sessions"));
        FileProjectStore projects = new FileProjectStore(temporaryDirectory.resolve("agent/projects.json"),
                temporaryDirectory.resolve("workspace"));
        String projectId = projects.createOrRestore("Code project", "", "code").project().projectId();
        WebChannel channel = channel();
        WebHandlers.register(new WebHandlers.WebHandlersBindParams(
                channel, null, null, null, null, null, null, null, sessions,
                profile -> { }, projects));
        channel.onMessage((WebInboundDispatcher) message ->
                CompletableFuture.completedFuture(WebInboundDisposition.CONTINUE_LOCAL));
        List<String> output = new ArrayList<>();
        Session socket = socket(output);

        channel.handleRawMessage(socket, request("git-status", "project.git.status",
                Map.of("project_id", projectId)), Map.of()).join();
        channel.handleRawMessage(socket, request("git-probe", "project.git.probe",
                Map.of("project_id", projectId)), Map.of()).join();

        assertThat(String.valueOf(payload(Json.parseMap(output.get(0)))))
                .contains(projectId, "is_git=false", "work_mode=code");
        assertThat(projects.get(projectId)).get().satisfies(project ->
                assertThat(project.git()).containsEntry("status", "not_initialized")
                        .containsEntry("enabled", false));
    }

    @Test
    void exposesConfinedDirectoryListCreateAndSelectRpcs() throws Exception {
        Path root = java.nio.file.Files.createDirectory(temporaryDirectory.resolve("allowed"));
        java.nio.file.Files.createDirectory(root.resolve("existing"));
        WebChannel channel = channel();
        WebHandlers.register(new WebHandlers.WebHandlersBindParams(
                channel, null, null, null, null, null, null, null, null,
                profile -> { }, null, new WorkspaceDirectoryService(List.of(root))));
        channel.onMessage((WebInboundDispatcher) message ->
                CompletableFuture.completedFuture(WebInboundDisposition.CONTINUE_LOCAL));
        List<String> output = new ArrayList<>();
        Session socket = socket(output);

        channel.handleRawMessage(socket, request("list", "path.list_directories",
                Map.of("path", root.toString())), Map.of()).join();
        channel.handleRawMessage(socket, request("create", "path.create_directory",
                Map.of("parent_path", root.toString(), "name", "new-project")), Map.of()).join();
        channel.handleRawMessage(socket, request("select", "path.select_directory",
                Map.of("path", root.resolve("new-project").toString())), Map.of()).join();

        assertThat(String.valueOf(payload(Json.parseMap(output.get(0))).get("entries"))).contains("existing");
        assertThat(payload(Json.parseMap(output.get(1)))).containsEntry("created", true);
        assertThat(payload(Json.parseMap(output.get(2))))
                .containsEntry("path", root.resolve("new-project").toRealPath().toString())
                .containsEntry("cancelled", false);
    }

    @Test
    void opensNativeDirectoryPickerWhenNoExplicitPathIsProvided() throws Exception {
        Path root = java.nio.file.Files.createDirectory(temporaryDirectory.resolve("allowed-native"));
        Path selected = java.nio.file.Files.createDirectory(temporaryDirectory.resolve("selected-native"));
        WorkspaceDirectoryService directories = new WorkspaceDirectoryService(List.of(root),
                initial -> CompletableFuture.completedFuture(java.util.Optional.of(selected)));
        WebChannel channel = channel();
        WebHandlers.register(new WebHandlers.WebHandlersBindParams(
                channel, null, null, null, null, null, null, null, null,
                profile -> { }, null, directories));
        channel.onMessage((WebInboundDispatcher) message ->
                CompletableFuture.completedFuture(WebInboundDisposition.CONTINUE_LOCAL));
        List<String> output = new ArrayList<>();
        Session socket = socket(output);

        channel.handleRawMessage(socket, request("native-select", "path.select_directory",
                Map.of("initial_dir", root.toString())), Map.of()).join();

        assertThat(payload(Json.parseMap(output.get(0))))
                .containsEntry("path", selected.toRealPath().toString())
                .containsEntry("cancelled", false);
    }

    private static WebChannel channel() {
        WebChannelConfig config = new WebChannelConfig();
        config.setEnabled(true);
        return new WebChannel(config, new RobotMessageRouter());
    }

    private static Session socket(List<String> output) {
        return new TestSession(output);
    }

    private static String request(String id, String method, Map<String, Object> params) {
        return Json.stringify(Map.of("type", "req", "id", id, "method", method, "params", params));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payload(Map<String, Object> frame) {
        return (Map<String, Object>) frame.get("payload");
    }

    private static final class TestSession implements Session {
        private final List<String> output;
        private boolean open = true;
        private boolean stall;
        private Duration idleTimeout = Duration.ofSeconds(60);
        private TestSession(List<String> output) { this.output = output; }
        @Override public void demand() { }
        @Override public void sendBinary(ByteBuffer data, Callback callback) { callback.succeed(); }
        @Override public void sendPartialBinary(ByteBuffer data, boolean last, Callback callback) { callback.succeed(); }
        @Override public void sendText(String text, Callback callback) { output.add(text); if (!stall) callback.succeed(); }
        @Override public void sendPartialText(String text, boolean last, Callback callback) {
            output.add(text); callback.succeed();
        }
        @Override public void sendPing(ByteBuffer data, Callback callback) { callback.succeed(); }
        @Override public void sendPong(ByteBuffer data, Callback callback) { callback.succeed(); }
        @Override public void close(int statusCode, String reason, Callback callback) {
            open = false; callback.succeed();
        }
        @Override public void disconnect() { open = false; }
        @Override public SocketAddress getLocalSocketAddress() { return null; }
        @Override public SocketAddress getRemoteSocketAddress() { return null; }
        @Override public String getProtocolVersion() { return "13"; }
        @Override public UpgradeRequest getUpgradeRequest() { return null; }
        @Override public UpgradeResponse getUpgradeResponse() { return null; }
        @Override public boolean isOpen() { return open; }
        @Override public boolean isSecure() { return false; }
        @Override public Duration getIdleTimeout() { return idleTimeout; }
        @Override public void setIdleTimeout(Duration duration) { idleTimeout = duration; }
        @Override public int getInputBufferSize() { return 4096; }
        @Override public void setInputBufferSize(int size) { }
        @Override public int getOutputBufferSize() { return 4096; }
        @Override public void setOutputBufferSize(int size) { }
        @Override public long getMaxBinaryMessageSize() { return 65536; }
        @Override public void setMaxBinaryMessageSize(long size) { }
        @Override public long getMaxTextMessageSize() { return 65536; }
        @Override public void setMaxTextMessageSize(long size) { }
        @Override public long getMaxFrameSize() { return 65536; }
        @Override public void setMaxFrameSize(long size) { }
        @Override public boolean isAutoFragment() { return true; }
        @Override public void setAutoFragment(boolean autoFragment) { }
        @Override public int getMaxOutgoingFrames() { return -1; }
        @Override public void setMaxOutgoingFrames(int maxOutgoingFrames) { }
    }
}
