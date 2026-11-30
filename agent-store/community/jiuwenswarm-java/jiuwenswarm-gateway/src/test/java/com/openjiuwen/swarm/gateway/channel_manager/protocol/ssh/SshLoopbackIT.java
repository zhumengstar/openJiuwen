package com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.openjiuwen.swarm.common.schema.Message;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.ServerSocket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.io.TempDir;

@Tag("integration")
class SshLoopbackIT {
    @TempDir Path temporary;

    @Test
    void authenticatesEphemeralKeyAndRelaysExecByOpaqueSessionId() throws Exception {
        int port = freePort();
        SshChannelConfig config = SshChannelConfig.fromDict(Map.of(
                "enabled", true, "listen_host", "127.0.0.1", "listen_port", port,
                "host_key_path", temporary.resolve("ssh/ssh_host_ed25519").toString(),
                "relay_timeout_sec", 10,
                "auth", Map.of("enabled", true, "ephemeral_key_ttl_sec", 30)));
        SshRelayBroker broker = new SshRelayBroker();
        SshChannel server = new SshChannel(config,
                new com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter(), null, broker);
        AtomicReference<Message> delivered = new AtomicReference<>();
        server.onMessage(message -> {
            delivered.set(message);
            String relayId = String.valueOf(message.getParams().get("relay_session_id"));
            SshRelaySession relay = broker.claim(relayId).orElseThrow();
            try {
                relay.getOutput().write("relayed\n".getBytes(StandardCharsets.UTF_8));
                relay.getOutput().flush();
                relay.complete(3);
            } catch (Exception error) {
                relay.complete(1);
            }
        });
        server.start().get(10, TimeUnit.SECONDS);

        SshClient client = SshClient.setUpDefaultClient();
        client.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
        client.start();
        try {
            String privateKey = server.issueEphemeralKey("alice", "alice", "tui-1", 30);
            KeyPair identity = parsePrivateKey(privateKey);
            try (var session = client.connect("alice", "127.0.0.1", port).verify(10, TimeUnit.SECONDS).getSession()) {
                session.addPublicKeyIdentity(identity);
                session.auth().verify(10, TimeUnit.SECONDS);
                ByteArrayOutputStream stdout = new ByteArrayOutputStream();
                ByteArrayOutputStream stderr = new ByteArrayOutputStream();
                try (var command = session.createExecChannel("status")) {
                    command.setIn(new ByteArrayInputStream(new byte[0]));
                    command.setOut(stdout);
                    command.setErr(stderr);
                    command.open().verify(10, TimeUnit.SECONDS);
                    command.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), Duration.ofSeconds(10));
                    await().atMost(Duration.ofSeconds(10))
                            .untilAsserted(() -> assertThat(command.getExitStatus()).isEqualTo(3));
                }
                assertThat(stdout.toString(StandardCharsets.UTF_8)).contains("relayed");
            }
            assertThat(delivered.get().getParams()).containsOnlyKeys("relay_session_id", "command");
            assertThat(delivered.get().getParams().values())
                    .noneMatch(SshRelaySession.class::isInstance);
        } finally {
            client.stop();
            server.stop().get(10, TimeUnit.SECONDS);
        }
    }

    private static KeyPair parsePrivateKey(String pem) throws Exception {
        Iterator<KeyPair> keys = SecurityUtils.loadKeyPairIdentities(null, NamedResource.ofName("ephemeral"),
                new ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8)), FilePasswordProvider.EMPTY).iterator();
        return keys.next();
    }

    private static int freePort() throws Exception {
        try {
            try (ServerSocket socket = new ServerSocket(0)) {
                return socket.getLocalPort();
            }
        } catch (SocketException ex) {
            Assumptions.assumeTrue(false,
                    "Loopback sockets are unavailable in this execution environment: " + ex.getMessage());
            return 0;
        }
    }
}
