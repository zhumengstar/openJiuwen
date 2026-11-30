/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.apache.sshd.server.SshServer;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.server.auth.AsyncAuthException;
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.command.CommandFactory;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.Signal;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.server.session.ServerSession;
import org.apache.sshd.server.shell.ShellFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.i2p.crypto.eddsa.spec.EdDSAGenParameterSpec;
import net.i2p.crypto.eddsa.spec.EdDSANamedCurveTable;

import com.openjiuwen.swarm.gateway.extensions.agentos.auth.AuthResult;
import com.openjiuwen.swarm.gateway.extensions.agentos.auth.KeyRegistry;
import com.openjiuwen.swarm.gateway.extensions.agentos.auth.KeyRegistryEntry;
import com.openjiuwen.swarm.gateway.extensions.agentos.auth.SshPublicKeyAuthenticator;
import com.openjiuwen.swarm.common.concurrent.Threads;

/**
 * SSH proxy server: accept clients and hand off to MessageHandler via agent hooks.
 *
 * <p>Mirrors Python's {@code SSHProxy} class in
 * {@code channel_manager/protocol/ssh/server.py}. Uses Apache MINA SSHD's
 * {@link SshServer} (replacing Python's {@code asyncssh.create_server}).
 *
 * <p>The Python version's {@code ProxySSHServer} class overrides {@code asyncssh.SSHServer}
 * callbacks ({@code connection_made}, {@code begin_auth}, {@code validate_public_key},
 * {@code validate_password}). In MINA SSHD the equivalents are
 * {@link PublickeyAuthenticator} and {@link org.apache.sshd.server.auth.password.PasswordAuthenticator},
 * which are registered on the server instance.
 *
 * @since 0.2.0
 */
public class SSHProxy {

    private static final Logger LOG = LoggerFactory.getLogger(SSHProxy.class);

    private final ProxyConfig config;
    private final SSHAgentHooks agentHooks;
    private final KeyRegistry keyRegistry;
    private final SshPublicKeyAuthenticator authenticator;
    private final boolean authEnabled;

    private volatile SshServer sshd;
    private final ExecutorService relayExecutor = Threads.newCachedDaemonExecutor("ssh-relay-");
    private final ConcurrentHashMap<String, KeyRegistryEntry> connectionAuth = new ConcurrentHashMap<>();

    public SSHProxy(ProxyConfig config, SSHAgentHooks agentHooks,
                    KeyRegistry keyRegistry, SshPublicKeyAuthenticator authenticator,
                    boolean authEnabled) {
        this.config = config;
        this.agentHooks = agentHooks;
        this.keyRegistry = keyRegistry;
        this.authenticator = authenticator != null ? authenticator
                : (keyRegistry != null ? new SshPublicKeyAuthenticator(keyRegistry) : null);
        this.authEnabled = authEnabled;
    }

    public CompletableFuture<Void> start() {
        return CompletableFuture.runAsync(() -> {
            try {
                sshd = SshServer.setUpDefaultServer();
                sshd.setHost(config.getListenHost());
                sshd.setPort(config.getListenPort());

                Path hostKeyPath = Path.of(config.getHostKeyPath());
                Files.createDirectories(hostKeyPath.getParent());
                restrictPermissions(hostKeyPath.getParent(), true);
                SimpleGeneratorHostKeyProvider keyProvider = new SimpleGeneratorHostKeyProvider(hostKeyPath);
                keyProvider.setAlgorithm(SecurityUtils.EDDSA);
                // The provider defaults to an RSA-sized integer key length. Ed25519
                // generators require the curve name instead of integer initialization.
                keyProvider.setKeySize(0);
                keyProvider.setKeySpec(new EdDSAGenParameterSpec(EdDSANamedCurveTable.ED_25519));
                // SimpleGeneratorHostKeyProvider generates the file lazily on the first
                // load, which can happen after SshServer.start().  Materialize it now so
                // the permission check never races the first client connection.
                if (!keyProvider.loadKeys(null).iterator().hasNext()) {
                    throw new IllegalStateException("unable to generate SSH host key");
                }
                restrictPermissions(hostKeyPath, false);
                sshd.setKeyPairProvider(keyProvider);

                if (authEnabled && authenticator != null) {
                    sshd.setPublickeyAuthenticator(new PublicKeyAuth());
                    sshd.setPasswordAuthenticator((username, password, session) -> false);
                } else {
                    sshd.setPublickeyAuthenticator((username, key, session) -> true);
                    sshd.setPasswordAuthenticator((username, password, session) -> false);
                }

                sshd.setShellFactory(new RelayShellFactory());
                sshd.setCommandFactory(new RelayCommandFactory());

                sshd.start();
                LOG.info("[SSHChannel] listening on {}:{} -> MessageHandler (southbound via agent client)",
                        config.getListenHost(), config.getListenPort());
            } catch (Exception e) {
                throw new RuntimeException("Failed to start SSH proxy: " + e.getMessage(), e);
            }
        }, relayExecutor);
    }

    public CompletableFuture<Void> stop() {
        return CompletableFuture.runAsync(() -> {
            if (sshd != null) {
                try {
                    sshd.stop();
                    LOG.info("[SSHChannel] SSH proxy stopped");
                } catch (Exception e) {
                    LOG.warn("[SSHChannel] SSH proxy stop failed: {}", e.getMessage());
                }
                sshd = null;
            }
            relayExecutor.shutdownNow();
        }, relayExecutor);
    }

    public CompletableFuture<Void> waitClosed() {
        return CompletableFuture.runAsync(() -> {
            if (sshd != null) {
                try {
                    while (!sshd.isClosed()) {
                        Thread.sleep(200);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, relayExecutor);
    }

    // ── public-key authenticator ─────────────────────────

    private class PublicKeyAuth implements PublickeyAuthenticator {
        @Override
        public boolean authenticate(String username, PublicKey key, ServerSession session)
                throws AsyncAuthException {
            String fingerprint = computeFingerprint(key);
            AuthResult result = authenticator.verify(fingerprint, username);
            if (!result.isSuccess()) {
                LOG.warn("[SSHChannel] public key rejected: fingerprint={} username={} error={}",
                        fingerprint, username, result.getError());
                return false;
            }
            KeyRegistryEntry entry = authenticator.lookupEntry(fingerprint);
            if (entry == null) {
                return false;
            }
            connectionAuth.put(session.toString(), entry);
            LOG.info("[SSHChannel] public key accepted: user_id={} username={} source={}",
                    entry.getUserId(), entry.getUsername(), entry.getSource());
            return true;
        }
    }

    /**
     * Compute the SSH public-key fingerprint (SHA-256 format).
     */
    private static String computeFingerprint(PublicKey key) {
        return key == null ? "unknown" : KeyUtils.getFingerPrint(key);
    }

    // ── shell / command factories ────────────────────────

    private class RelayShellFactory implements ShellFactory {
        @Override
        public Command createShell(ChannelSession channel) throws IOException {
            return new RelayCommand(channel, null);
        }
    }

    private class RelayCommandFactory implements CommandFactory {
        @Override
        public Command createCommand(ChannelSession channel, String command) throws IOException {
            return new RelayCommand(channel, command);
        }
    }

    /**
     * Relay command that handles one SSH client connection.
     *
     * <p>Mirrors Python's {@code _handle_ssh_client}: registers a session, submits the relay,
     * waits for completion, then unregisters.
     */
    private class RelayCommand implements Command {

        private final ChannelSession channel;
        private final String command;
        private InputStream in;
        private OutputStream out;
        private OutputStream err;
        private ExitCallback exitCallback;

        RelayCommand(ChannelSession channel, String command) {
            this.channel = channel;
            this.command = command;
        }

        @Override
        public void setInputStream(InputStream in) {
            this.in = in;
        }

        @Override
        public void setOutputStream(OutputStream out) {
            this.out = out;
        }

        public void setErrorStream(OutputStream err) {
            this.err = err;
        }

        @Override
        public void setExitCallback(ExitCallback callback) {
            this.exitCallback = callback;
        }

        @Override
        public void start(ChannelSession channel, Environment env) throws IOException {
            if (agentHooks == null) {
                try {
                    out.write("SSH channel is not configured\r\n".getBytes());
                    out.flush();
                } catch (Exception ignored) {
                }
                if (exitCallback != null) {
                    exitCallback.onExit(1, "not configured", false);
                }
                return;
            }

            ServerSession session = channel.getSession();
            String clientAddr = clientAddr(session);
            String username = session.getUsername();
            if (username == null || username.isEmpty()) {
                username = "unknown";
            }

            KeyRegistryEntry authEntry = connectionAuth.get(session.toString());
            String userId;
            String source;
            if (authEntry != null) {
                userId = authEntry.getUserId();
                username = authEntry.getUsername();
                source = authEntry.getSource();
            } else {
                userId = username;
                source = "none";
            }

            String cmd = (command != null && !command.strip().isEmpty()) ? command.strip() : null;
            if (cmd != null) {
                LOG.info("[SSHChannel] exec accepted: cmd={}", cmd);
            }

            String sessionId = "ssh_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            final String finalUsername = username;
            final String finalUserId = userId;
            final String finalClientAddr = clientAddr;
            final String finalCmd = cmd;
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("username", finalUsername);
            metadata.put("user_id", finalUserId);
            metadata.put("client_addr", finalClientAddr);
            metadata.put("ssh_session_id", sessionId);
            metadata.put("auth_source", source);
            if (finalCmd != null) {
                metadata.put("command", finalCmd);
            }

            RelayTransport transport = new RelayTransport(in, out, err, channel, terminalSize(env));
            env.addSignalListener((ignored, signal) -> transport.updateTerminalSize(terminalSize(env)), Signal.WINCH);
            CompletableFuture.runAsync(() -> {
                int exitCode = 1;
                try {
                    agentHooks.registerSession(sessionId, transport, finalUsername, finalClientAddr).join();
                    agentHooks.submitRelay(sessionId, metadata).join();
                    exitCode = agentHooks.waitRelayDone(sessionId).join();
                } catch (Exception e) {
                    LOG.error("[SSHChannel] session error: session={} error={}", sessionId, e.getMessage());
                    try {
                        out.write(("Proxy error: " + e.getMessage() + "\n").getBytes());
                        out.flush();
                    } catch (Exception ignored) {
                    }
                    exitCode = 1;
                } finally {
                    try {
                        agentHooks.unregisterSession(sessionId).join();
                    } catch (Exception e) {
                        LOG.warn("[SSHChannel] unregister session failed: {}", e.getMessage());
                    }
                    if (exitCallback != null) {
                        exitCallback.onExit(exitCode, "", false);
                    }
                }
            }, relayExecutor);
        }

        @Override
        public void destroy(ChannelSession channel) throws Exception {
            channel.close(false);
        }
    }

    /** Streams, PTY state and close control kept inside the process-local relay broker. */
    public static final class RelayTransport {
        private final InputStream input;
        private final OutputStream output;
        private final OutputStream error;
        private final ChannelSession channel;
        private final AtomicReference<SshRelaySession.TerminalSize> terminalSize;
        private final AtomicReference<Consumer<SshRelaySession.TerminalSize>> resizeListener = new AtomicReference<>();

        RelayTransport(InputStream input, OutputStream output, OutputStream error,
                ChannelSession channel, SshRelaySession.TerminalSize terminalSize) {
            this.input = input;
            this.output = output;
            this.error = error;
            this.channel = channel;
            this.terminalSize = new AtomicReference<>(terminalSize);
        }

        public InputStream input() { return input; }
        public OutputStream output() { return output; }
        public OutputStream error() { return error; }
        public SshRelaySession.TerminalSize terminalSize() { return terminalSize.get(); }

        public void setResizeListener(Consumer<SshRelaySession.TerminalSize> listener) {
            resizeListener.set(listener);
            if (listener != null) listener.accept(terminalSize.get());
        }

        void updateTerminalSize(SshRelaySession.TerminalSize size) {
            terminalSize.set(size);
            Consumer<SshRelaySession.TerminalSize> listener = resizeListener.get();
            if (listener != null) listener.accept(size);
        }

        public void close() {
            try {
                channel.close(false);
            } catch (RuntimeException ignored) {
                // Session may already have been closed by MINA.
            }
        }
    }

    private static SshRelaySession.TerminalSize terminalSize(Environment environment) {
        Map<String, String> values = environment.getEnv();
        return new SshRelaySession.TerminalSize(values.get(Environment.ENV_TERM),
                positiveInt(values.get(Environment.ENV_COLUMNS), 80),
                positiveInt(values.get(Environment.ENV_LINES), 24), 0, 0);
    }

    private static int positiveInt(String value, int fallback) {
        try {
            int parsed = Integer.parseInt(value);
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException | NullPointerException ignored) {
            return fallback;
        }
    }

    private static void restrictPermissions(Path path, boolean directory) {
        try {
            if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(path, directory
                        ? java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")
                        : java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            }
        } catch (IOException error) {
            throw new IllegalStateException("unable to secure SSH host key permissions", error);
        }
    }

    /**
     * Extract client address from the SSH server session.
     */
    private static String clientAddr(ServerSession session) {
        try {
            SocketAddress peer = session.getClientAddress();
            if (peer != null) {
                return peer.toString();
            }
        } catch (Exception ignored) {
        }
        return "unknown";
    }
}
