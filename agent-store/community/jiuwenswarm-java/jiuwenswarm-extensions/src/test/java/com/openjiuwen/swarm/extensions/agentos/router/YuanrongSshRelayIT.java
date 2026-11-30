package com.openjiuwen.swarm.extensions.agentos.router;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.swarm.extensions.agentos.config.RouterConfig;
import com.openjiuwen.swarm.extensions.agentos.config.YuanrongSshSettings;
import com.openjiuwen.swarm.extensions.agentos.registry.RegistryConfig;
import com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh.SshRelaySession;
import com.openjiuwen.swarm.gateway.extensions.agentos.auth.AgentOSSshKeyIssuer;
import com.openjiuwen.swarm.gateway.extensions.agentos.auth.KeyRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import net.i2p.crypto.eddsa.spec.EdDSAGenParameterSpec;
import net.i2p.crypto.eddsa.spec.EdDSANamedCurveTable;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.Signal;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("integration")
class YuanrongSshRelayIT {
    @TempDir Path temporary;

    @Test
    void relaysExecStdoutStderrAndExitCodeWithPinnedHostFingerprint() throws Exception {
        int port = freePort();
        KeyPairGenerator generator = SecurityUtils.getKeyPairGenerator(SecurityUtils.EDDSA);
        generator.initialize(new EdDSAGenParameterSpec(EdDSANamedCurveTable.ED_25519));
        var hostKey = generator.generateKeyPair();
        SshServer server = server(port, hostKey);
        server.start();

        Path keyDirectory = Files.createDirectories(temporary.resolve("keys/alice"));
        String clientKey = new AgentOSSshKeyIssuer(new KeyRegistry()).issueEphemeralKey(
                "alice", "alice", "test", 60);
        Files.writeString(keyDirectory.resolve("id_ed25519"), clientKey);
        YuanrongSshSettings settings = new YuanrongSshSettings(port, "yr:{instance}:{user_id}", 5,
                temporary.resolve("keys/{user_id}").toString(), "", KeyUtils.getFingerPrint(hostKey.getPublic()),
                false, 1, 0);
        YuanrongSshRelay southbound = new YuanrongSshRelay(config(settings));
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        SshRelaySession relay = new SshRelaySession("relay-1", new ByteArrayInputStream(new byte[0]),
                stdout, stderr, () -> { });
        relay.setCommand("status");
        try {
            assertThat(southbound.relay(relay, "instance-1", "alice").get(10, TimeUnit.SECONDS)).isEqualTo(7);
            assertThat(stdout.toString(StandardCharsets.UTF_8)).contains("south:status");
            assertThat(stderr.toString(StandardCharsets.UTF_8)).contains("warning");
        } finally {
            southbound.close();
            server.stop(true);
        }
    }

    @Test
    void rejectsUntrustedHostAndMissingTrustConfiguration() throws Exception {
        int port = freePort();
        KeyPairGenerator generator = SecurityUtils.getKeyPairGenerator(SecurityUtils.EDDSA);
        generator.initialize(new EdDSAGenParameterSpec(EdDSANamedCurveTable.ED_25519));
        SshServer server = server(port, generator.generateKeyPair());
        server.start();
        Path keyDirectory = Files.createDirectories(temporary.resolve("keys/alice"));
        Files.writeString(keyDirectory.resolve("id_ed25519"),
                new AgentOSSshKeyIssuer(new KeyRegistry()).issueEphemeralKey("alice", "alice", "test", 60));
        SshRelaySession relay = new SshRelaySession("relay-2", new ByteArrayInputStream(new byte[0]),
                new ByteArrayOutputStream(), new ByteArrayOutputStream(), () -> { });
        relay.setCommand("status");

        YuanrongSshRelay wrongFingerprint = new YuanrongSshRelay(config(new YuanrongSshSettings(port,
                "yr:{instance}", 2, temporary.resolve("keys/{user_id}").toString(), "", "SHA256:wrong",
                false, 1, 0)));
        try {
            assertThatThrownBy(() -> wrongFingerprint.relay(relay, "instance", "alice").join())
                    .hasRootCauseMessage("Server key did not validate");
        } finally {
            wrongFingerprint.close();
        }

        YuanrongSshRelay noTrust = new YuanrongSshRelay(config(new YuanrongSshSettings(port,
                "yr:{instance}", 2, temporary.resolve("keys/{user_id}").toString(), "", "",
                false, 1, 0)));
        try {
            assertThatThrownBy(() -> noTrust.relay(relay, "instance", "alice").join())
                    .hasRootCauseMessage("known_hosts or host_fingerprint is required for YuanRong SSH");
        } finally {
            noTrust.close();
            server.stop(true);
        }
    }

    @Test
    void relaysShellPtyAndRuntimeTerminalResize() throws Exception {
        int port = freePort();
        KeyPairGenerator generator = SecurityUtils.getKeyPairGenerator(SecurityUtils.EDDSA);
        generator.initialize(new EdDSAGenParameterSpec(EdDSANamedCurveTable.ED_25519));
        var hostKey = generator.generateKeyPair();
        ResizeCommand command = new ResizeCommand();
        SshServer server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(port);
        server.setKeyPairProvider(KeyPairProvider.wrap(hostKey));
        server.setPublickeyAuthenticator((username, key, session) -> true);
        server.setPasswordAuthenticator((username, password, session) -> false);
        server.setShellFactory(channel -> command);
        server.start();

        Path keyDirectory = Files.createDirectories(temporary.resolve("pty-keys/alice"));
        Files.writeString(keyDirectory.resolve("id_ed25519"),
                new AgentOSSshKeyIssuer(new KeyRegistry()).issueEphemeralKey("alice", "alice", "pty", 60));
        YuanrongSshSettings settings = new YuanrongSshSettings(port, "yr:{instance}", 5,
                temporary.resolve("pty-keys/{user_id}").toString(), "",
                KeyUtils.getFingerPrint(hostKey.getPublic()), false, 1, 0);
        YuanrongSshRelay southbound = new YuanrongSshRelay(config(settings));
        SshRelaySession relay = new SshRelaySession("relay-pty", new ByteArrayInputStream(new byte[0]),
                new ByteArrayOutputStream(), new ByteArrayOutputStream(), () -> { });
        relay.updateTerminalSize(new SshRelaySession.TerminalSize("xterm-256color", 100, 40, 800, 600));
        try {
            CompletableFuture<Integer> result = southbound.relay(relay, "instance", "alice");
            assertThat(command.started.get(10, TimeUnit.SECONDS))
                    .containsEntry(Environment.ENV_TERM, "xterm-256color")
                    .containsEntry(Environment.ENV_COLUMNS, "100")
                    .containsEntry(Environment.ENV_LINES, "40");

            relay.updateTerminalSize(new SshRelaySession.TerminalSize("xterm-256color", 132, 50, 1024, 768));

            assertThat(command.resized.get(10, TimeUnit.SECONDS))
                    .containsEntry(Environment.ENV_COLUMNS, "132")
                    .containsEntry(Environment.ENV_LINES, "50");
            assertThat(result.get(10, TimeUnit.SECONDS)).isZero();
        } finally {
            southbound.close();
            server.stop(true);
        }
    }

    private static RouterConfig config(YuanrongSshSettings settings) {
        return new RouterConfig("http://127.0.0.1", "urn:test", 1, 5,
                new RegistryConfig("", 5, ""), "default", 5, 5,
                List.of("user_id", "agent_type"), "/tmp", 0, 30,
                settings, null, "", 5, false);
    }

    private static SshServer server(int port, java.security.KeyPair hostKey) {
        SshServer server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(port);
        server.setKeyPairProvider(KeyPairProvider.wrap(hostKey));
        server.setPublickeyAuthenticator((username, key, session) -> true);
        server.setPasswordAuthenticator((username, password, session) -> false);
        server.setCommandFactory((channel, command) -> new FixedCommand(command));
        server.setShellFactory(channel -> new FixedCommand("shell"));
        return server;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) { return socket.getLocalPort(); }
    }

    private static final class FixedCommand implements Command {
        private final String command;
        private OutputStream output;
        private OutputStream error;
        private ExitCallback callback;

        private FixedCommand(String command) { this.command = command; }
        @Override public void setInputStream(InputStream input) { }
        @Override public void setOutputStream(OutputStream output) { this.output = output; }
        @Override public void setErrorStream(OutputStream error) { this.error = error; }
        @Override public void setExitCallback(ExitCallback callback) { this.callback = callback; }
        @Override public void start(ChannelSession channel, Environment environment) throws IOException {
            output.write(("south:" + command + "\n").getBytes(StandardCharsets.UTF_8));
            output.flush();
            error.write("warning\n".getBytes(StandardCharsets.UTF_8));
            error.flush();
            callback.onExit(7);
        }
        @Override public void destroy(ChannelSession channel) { }
    }

    private static final class ResizeCommand implements Command {
        private final CompletableFuture<java.util.Map<String, String>> started = new CompletableFuture<>();
        private final CompletableFuture<java.util.Map<String, String>> resized = new CompletableFuture<>();
        private ExitCallback callback;

        @Override public void setInputStream(InputStream input) { }
        @Override public void setOutputStream(OutputStream output) { }
        @Override public void setErrorStream(OutputStream error) { }
        @Override public void setExitCallback(ExitCallback callback) { this.callback = callback; }
        @Override public void start(ChannelSession channel, Environment environment) {
            started.complete(java.util.Map.copyOf(environment.getEnv()));
            environment.addSignalListener((ignored, signal) -> {
                resized.complete(java.util.Map.copyOf(environment.getEnv()));
                callback.onExit(0);
            }, Signal.WINCH);
        }
        @Override public void destroy(ChannelSession channel) { }
    }
}
