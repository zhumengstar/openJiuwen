package com.openjiuwen.swarm.extensions.agentos.router;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.swarm.extensions.agentos.config.RouterConfig;
import com.openjiuwen.swarm.extensions.agentos.config.SshChannelEndpoint;
import com.openjiuwen.swarm.extensions.agentos.config.YuanrongSshSettings;
import com.openjiuwen.swarm.extensions.agentos.registry.RegistryClient;
import com.openjiuwen.swarm.extensions.agentos.registry.RegistryConfig;
import com.openjiuwen.swarm.extensions.agentos.runtime.AgentManager;
import com.openjiuwen.swarm.extensions.yuanrong.AgentFileDownloadChunk;
import com.openjiuwen.swarm.extensions.yuanrong.SandboxInfo;
import com.openjiuwen.swarm.extensions.yuanrong.YuanrongFrontendAgentClient;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh.SshRelayBroker;
import java.util.List;
import java.util.Map;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.openjiuwen.swarm.gateway.routing.WebSocketAgentServerClient;
import com.openjiuwen.swarm.gateway.lifecycle.ChannelSessionContext;
import com.openjiuwen.swarm.gateway.lifecycle.ChannelSessionEvent;

class AgentOsRouterClientTest {
    @TempDir Path temporary;
    @Test
    void managedStreamRemainsLazyAndReleasesExactlyOnce() {
        AtomicInteger consumed = new AtomicInteger();
        AtomicInteger released = new AtomicInteger();
        Stream<Integer> source = Stream.of(1, 2).peek(ignored -> consumed.incrementAndGet());

        try (Stream<Integer> managed = AgentOsRouterClient.managedStream(source, released::incrementAndGet)) {
            assertThat(consumed).hasValue(0);
            assertThat(managed.findFirst()).contains(1);
            assertThat(consumed).hasValue(1);
        }

        assertThat(released).hasValue(1);
    }

    @Test
    void uploadsToExplicitInstanceWithNormalizedPathAndAuthorization() {
        FakeYuanrongClient yuanrong = new FakeYuanrongClient();
        RegistryClient registry = new RegistryClient(new RegistryConfig("", 10, ""));
        AgentOsRouterClient router = new AgentOsRouterClient(config(), yuanrong, registry,
                new AgentManager(5, List.of("user_id", "agent_type")));
        try {
            router.connect("http://127.0.0.1:8080").join();
            Map<String, Object> result = router.uploadContainerFile("alice", "report.txt",
                    "hello".getBytes(), "docs", null, "", "instance-1",
                    Map.of("X-Token", "token")).join();

            assertThat(result).containsEntry("success", true);
            assertThat(yuanrong.instanceId).hasValue("instance-1");
            assertThat(yuanrong.path).hasValue("/home/agentos/docs/report.txt");
            assertThat(yuanrong.authorization).hasValue("Bearer token");
            assertThat(yuanrong.content.get()).containsExactly("hello".getBytes());
        } finally {
            router.close();
        }
    }

    @Test
    void coalescesFirstWebSocketConnectionAndClassifiesColdStartFailures() {
        FakeYuanrongClient yuanrong = new FakeYuanrongClient();
        AtomicInteger clients = new AtomicInteger();
        CompletableFuture<Void> connection = new CompletableFuture<>();
        AgentOsRouterClient router = new AgentOsRouterClient(config(), yuanrong,
                new RegistryClient(new RegistryConfig("", 10, "")),
                new AgentManager(5, List.of("user_id", "agent_type")), ignored -> {
                    clients.incrementAndGet();
                    return new WebSocketAgentServerClient() {
                        @Override public CompletableFuture<Void> connect(String uri) { return connection; }
                        @Override public CompletableFuture<Void> disconnect() { return CompletableFuture.completedFuture(null); }
                    };
                });
        try {
            router.connect("http://127.0.0.1:8080").join();
            var first = router.connectInstance("instance", 9000);
            var second = router.connectInstance("instance", 9000);
            assertThat(first).isSameAs(second);
            assertThat(clients).hasValue(1);
            connection.complete(null);
            assertThat(first.join()).isNotNull();
            assertThat(AgentOsRouterClient.isColdStartFailure(new IllegalStateException("HTTP 503"))).isTrue();
            assertThat(AgentOsRouterClient.isColdStartFailure(new IllegalArgumentException("bad request"))).isFalse();
        } finally {
            router.close();
        }
    }

    @Test
    void disconnectCancelsAndDrainsTrackedConnectionAttempt() {
        CompletableFuture<Void> pendingConnection = new CompletableFuture<>();
        AgentOsRouterClient router = new AgentOsRouterClient(config(), new FakeYuanrongClient(),
                new RegistryClient(new RegistryConfig("", 10, "")),
                new AgentManager(5, List.of("user_id", "agent_type")), ignored -> new WebSocketAgentServerClient() {
                    @Override public CompletableFuture<Void> connect(String uri) { return pendingConnection; }
                    @Override public CompletableFuture<Void> disconnect() {
                        return CompletableFuture.completedFuture(null);
                    }
                });
        router.connect("http://127.0.0.1:8080").join();
        CompletableFuture<WebSocketAgentServerClient> tracked = router.connectInstance("pending", 9000);

        assertThat(router.disconnect()).succeedsWithin(java.time.Duration.ofSeconds(1));
        assertThat(tracked).isCancelled();

        router.close();
    }

    @Test
    void tuiLifecycleRequiresIdentityWhenAuthIsDisabledAndTracksConnections() {
        FakeYuanrongClient yuanrong = new FakeYuanrongClient();
        AgentManager manager = new AgentManager(5, List.of("user_id", "agent_type"));
        AgentOsRouterClient router = new AgentOsRouterClient(config(), yuanrong,
                new RegistryClient(new RegistryConfig("", 10, "")), manager);
        AgentOsRouterExtension extension = new AgentOsRouterExtension(router, config());
        AtomicInteger closeCode = new AtomicInteger();
        ChannelSessionContext anonymous = new ChannelSessionContext("tui", "/cli", "local", Map.of(), "",
                (code, reason) -> closeCode.set(code));
        assertThat(extension.onChannelLifecycle(ChannelSessionEvent.CONNECTED, anonymous)).isCompletedExceptionally();
        assertThat(closeCode).hasValue(1008);

        ChannelSessionContext alice = new ChannelSessionContext("tui", "/cli", "local", Map.of(), "alice", null);
        extension.onChannelLifecycle(ChannelSessionEvent.CONNECTED, alice).join();
        assertThat(manager.getUserConnectionCount("alice")).isOne();
        extension.onChannelLifecycle(ChannelSessionEvent.DISCONNECTED, alice).join();
        assertThat(manager.getUserConnectionCount("alice")).isZero();
        extension.shutdown().join();
    }

    @Test
    void routesAgentSwitchUnaryStreamingFilesAndDeletion() throws Exception {
        Path aliceWorkspace = Files.createDirectories(temporary.resolve("alice"));
        FakeYuanrongClient yuanrong = new FakeYuanrongClient();
        RegistryClient registry = new RegistryClient(new RegistryConfig("", 10, "node-a"));
        AgentManager manager = new AgentManager(5, List.of("user_id", "agent_type"));
        AtomicReference<FakeWebSocketClient> socket = new AtomicReference<>();
        AgentOsRouterClient router = new AgentOsRouterClient(config(temporary), yuanrong, registry, manager,
                ignored -> {
                    FakeWebSocketClient client = new FakeWebSocketClient();
                    socket.set(client);
                    return client;
                });
        try {
            router.setKeyIssuer((user, username, session, ttl) -> "private-key");
            router.connect("http://127.0.0.1:8080").join();
            router.setServerPushHandler(message -> CompletableFuture.completedFuture(null));

            Map<String, Object> listed = router.thirdAgentList("alice", "").join();
            assertThat(listed).containsEntry("ok", true);
            assertThat(router.thirdAgentList("", "").join()).containsEntry("code", "BAD_REQUEST");

            Map<String, Object> switched = router.thirdAgentSwitch("alice", "custom", "session-1").join();
            assertThat(switched).containsEntry("ok", true);
            assertThat(String.valueOf(switched.get("payload"))).contains("private-key", "sandbox-1");
            assertThat(router.getCurrentAgentType("alice")).isEqualTo("custom");
            assertThat(aliceWorkspace).isDirectory();

            E2AEnvelope unary = envelope("alice", "session-1", "custom");
            unary.getParams().put("mode", "team");
            AgentResponse response = router.sendRequest(unary).join();
            assertThat(response.isOk()).isTrue();
            assertThat(response.getPayload()).containsEntry("content", "reply");
            assertThat(unary.getChannelContext()).containsEntry("sandbox_id", "sandbox-1");
            assertThat(unary.getParams()).doesNotContainKey("external_cli_agents");
            assertThat(socket.get().uri.get()).contains("instance=sandbox-1", "port=22");

            E2AEnvelope streaming = envelope("alice", "session-1", "custom");
            try (Stream<AgentResponseChunk> stream = router.sendRequestStream(streaming)) {
                assertThat(stream).extracting(chunk -> chunk.getPayload().get("content"))
                        .containsExactly("one", "two");
            }

            assertThat(router.resolveInstanceIdForFiles("alice", "custom", "session-1", "").join())
                    .isEqualTo("sandbox-1");
            assertThat(router.downloadContainerFile("alice", "/home/agentos/file", -1, 0, "custom", "session-1", "",
                    Map.of()).join().eof()).isTrue();
            assertThat(router.listContainerFiles("alice", "/home/agentos", true, 2, "custom", "session-1", "",
                    Map.of()).join()).singleElement().satisfies(file -> assertThat(file)
                            .containsEntry("path", "/home/agentos/file"));
            assertThat(router.deleteAgent("alice", "custom", Map.of("session_id", "session-1")).join()).isTrue();
            assertThat(router.deleteAgent("alice", "custom", Map.of("session_id", "session-1")).join()).isFalse();
            assertThat(yuanrong.deletions).hasValue(1);
        } finally {
            router.close();
        }
    }

    @Test
    void reportsRoutingValidationAndSshBrokerFailures() {
        FakeYuanrongClient yuanrong = new FakeYuanrongClient();
        AgentOsRouterClient router = new AgentOsRouterClient(config(temporary), yuanrong,
                new RegistryClient(new RegistryConfig("", 10, "")),
                new AgentManager(5, List.of("user_id", "agent_type")));
        try {
            router.connect("http://127.0.0.1:8080").join();
            assertThat(router.thirdAgentSwitch("", "custom", "s").join()).containsEntry("code", "BAD_REQUEST");
            router.setKeyIssuer((user, username, session, ttl) -> { throw new IllegalStateException("denied"); });
            assertThat(router.thirdAgentSwitch("alice", "custom", "s").join())
                    .containsEntry("code", "SSH_KEY_ISSUE_FAILED");
            assertThat(router.resolveInstanceIdForFiles("", "custom", "", "")).isCompletedExceptionally();
            assertThatThrownBy(() -> router.listContainerFiles("alice", "/", false, -1,
                    "custom", "", "instance", Map.of()))
                    .isInstanceOf(AgentOsFileTransferException.class);

            E2AEnvelope missingUser = envelope("", "s", "custom");
            assertThat(router.sendRequest(missingUser).join().isOk()).isFalse();
            assertThat(router.sendRequestStream(missingUser).findFirst()).isPresent()
                    .get().extracting(AgentResponseChunk::isComplete).isEqualTo(true);

            E2AEnvelope relay = envelope("alice", "s", "custom");
            relay.setMethod("ssh.relay");
            relay.getParams().put("relay_session_id", "missing");
            assertThat(router.sendRequest(relay).join().isOk()).isFalse();
            router.setRelayBroker(new SshRelayBroker());
            assertThat(router.sendRequest(relay).join().isOk()).isFalse();
            assertThat(router.reapIdleOnce().join()).isZero();
        } finally {
            router.close();
        }
    }

    private static RouterConfig config() {
        return new RouterConfig("http://127.0.0.1:8080", "urn:test", 1, 10,
                new RegistryConfig("", 10, ""), "default", 60, 5,
                List.of("user_id", "agent_type"), "/tmp", 0, 30,
                null, null, "", 10, false);
    }

    private static RouterConfig config(Path workspace) {
        return new RouterConfig("http://127.0.0.1:8080", "urn:test", 1, 10,
                new RegistryConfig("", 10, "node-a"), "default", 60, 5,
                List.of("user_id", "agent_type"), workspace.toString(), 0, 30,
                new YuanrongSshSettings(2222, "yr:{instance}", 5, temporaryKeys(workspace),
                        "", "", true, 1, 0),
                new SshChannelEndpoint("127.0.0.1", 2200), "", 10, false);
    }

    private static String temporaryKeys(Path workspace) {
        return workspace.resolve("keys/{user_id}").toString();
    }

    private static E2AEnvelope envelope(String user, String session, String agentType) {
        E2AEnvelope envelope = new E2AEnvelope();
        envelope.setRequestId("request-1");
        envelope.setChannel("web");
        envelope.setSessionId(session);
        envelope.setUserId(user);
        envelope.getParams().put("agent_type", agentType);
        return envelope;
    }

    private static final class FakeYuanrongClient extends YuanrongFrontendAgentClient {
        private final AtomicReference<String> instanceId = new AtomicReference<>();
        private final AtomicReference<String> path = new AtomicReference<>();
        private final AtomicReference<String> authorization = new AtomicReference<>();
        private final AtomicReference<byte[]> content = new AtomicReference<>();
        private final AtomicInteger deletions = new AtomicInteger();

        private FakeYuanrongClient() {
            super("http://127.0.0.1:8080", "urn:test", 1, 10, 10, "default", 60);
        }

        @Override
        public CompletableFuture<Void> connect(String uri) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> disconnect() {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Map<String, Object>> uploadAgentFile(String instanceId, String path,
                byte[] data, Map<String, String> authHeaders) {
            this.instanceId.set(instanceId);
            this.path.set(path);
            this.content.set(data.clone());
            this.authorization.set(authHeaders.get("Authorization"));
            return CompletableFuture.completedFuture(Map.of("success", true));
        }

        @Override
        public CompletableFuture<SandboxInfo> createSandbox(String namespace, String name, String workspace,
                Map<String, Object> runtimeSpec, Map<String, String> envVars, List<Map<String, Object>> mounts) {
            return CompletableFuture.completedFuture(new SandboxInfo("sandbox-1", "ready",
                    Map.of("address", "127.0.0.1")));
        }

        @Override
        public CompletableFuture<Void> deleteSandbox(String sandboxId) {
            deletions.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<AgentFileDownloadChunk> downloadAgentFile(String instanceId, String path,
                long offset, int limit, Map<String, String> authHeaders) {
            return CompletableFuture.completedFuture(new AgentFileDownloadChunk(
                    "data".getBytes(StandardCharsets.UTF_8), path, offset, 4, 4,
                    "application/octet-stream", true));
        }

        @Override
        public CompletableFuture<List<Map<String, Object>>> listAgentFiles(String instanceId, String path,
                boolean recursive, int maxDepth, Map<String, String> authHeaders) {
            return CompletableFuture.completedFuture(List.of(Map.of("path", path + "/file")));
        }
    }

    private static final class FakeWebSocketClient extends WebSocketAgentServerClient {
        private final AtomicReference<String> uri = new AtomicReference<>();

        @Override public CompletableFuture<Void> connect(String uri) {
            this.uri.set(uri);
            return CompletableFuture.completedFuture(null);
        }
        @Override public CompletableFuture<Void> disconnect() { return CompletableFuture.completedFuture(null); }
        @Override public CompletableFuture<AgentResponse> sendRequest(E2AEnvelope envelope) {
            AgentResponse response = new AgentResponse(envelope.getRequestId(), envelope.getChannel());
            response.setOk(true);
            response.setPayload(Map.of("content", "reply"));
            return CompletableFuture.completedFuture(response);
        }
        @Override public Stream<AgentResponseChunk> sendRequestStream(E2AEnvelope envelope) {
            AgentResponseChunk first = new AgentResponseChunk(envelope.getRequestId(), envelope.getChannel());
            first.setPayload(Map.of("content", "one"));
            AgentResponseChunk second = new AgentResponseChunk(envelope.getRequestId(), envelope.getChannel());
            second.setPayload(Map.of("content", "two"));
            second.setComplete(true);
            return Stream.of(first, second);
        }
    }
}
