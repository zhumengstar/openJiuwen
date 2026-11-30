/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.router;

import com.openjiuwen.swarm.common.concurrent.Threads;
import com.openjiuwen.swarm.extensions.agentos.config.RouterConfig;
import com.openjiuwen.swarm.extensions.agentos.config.YuanrongSshSettings;
import com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh.SshRelaySession;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.channel.PtyCapableChannelSession;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.keyverifier.KnownHostsServerKeyVerifier;
import org.apache.sshd.client.keyverifier.RejectAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One northbound stream to one YuanRong SSH session, with strict host-key defaults. */
final class YuanrongSshRelay implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(YuanrongSshRelay.class);
    private final RouterConfig config;
    private final ExecutorService executor = Threads.newCachedDaemonExecutor("agentos-ssh-relay-");

    YuanrongSshRelay(RouterConfig config) {
        this.config = config;
    }

    CompletableFuture<Integer> relay(SshRelaySession relay, String instanceId, String userId) {
        CompletableFuture<Integer> result = new CompletableFuture<>();
        AtomicReference<ClientChannel> channelRef = new AtomicReference<>();
        AtomicReference<ClientSession> sessionRef = new AtomicReference<>();
        AtomicReference<SshClient> clientRef = new AtomicReference<>();
        result.whenComplete((code, error) -> {
            relay.setResizeHandler(null);
            closeAll(channelRef, sessionRef, clientRef);
        });
        attempt(relay, instanceId, userId, 0, result, channelRef, sessionRef, clientRef);
        relay.setRelayTask(result);
        return result;
    }

    private void attempt(SshRelaySession relay, String instanceId, String userId, int attempt,
            CompletableFuture<Integer> result, AtomicReference<ClientChannel> channelRef,
            AtomicReference<ClientSession> sessionRef, AtomicReference<SshClient> clientRef) {
        if (result.isDone()) return;
        CompletableFuture.supplyAsync(() -> relayOnce(relay, instanceId, userId,
                channelRef, sessionRef, clientRef), executor).whenComplete((code, error) -> {
                    if (error == null) {
                        result.complete(code);
                        return;
                    }
                    closeAll(channelRef, sessionRef, clientRef);
                    YuanrongSshSettings ssh = settings();
                    if (attempt + 1 >= Math.max(1, ssh.retryCount()) || result.isDone()) {
                        result.completeExceptionally(unwrap(error));
                        return;
                    }
                    long delay = Math.max(1L, (long) (ssh.retryIntervalSeconds() * 1000));
                    CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS, executor).execute(
                            () -> attempt(relay, instanceId, userId, attempt + 1, result,
                                    channelRef, sessionRef, clientRef));
                });
    }

    private int relayOnce(SshRelaySession relay, String instanceId, String userId,
            AtomicReference<ClientChannel> channelRef, AtomicReference<ClientSession> sessionRef,
            AtomicReference<SshClient> clientRef) {
        YuanrongSshSettings ssh = settings();
        URI endpoint = URI.create(config.frontendEndpoint());
        String host = endpoint.getHost();
        if (host == null || host.isBlank()) throw new IllegalArgumentException("invalid YuanRong frontend endpoint");
        String username = ssh.userTemplate().replace("{instance}", instanceId)
                .replace("{user_id}", safeUser(userId));
        Path keyDirectory = Path.of(ssh.clientKeysDirectory().replace("{user_id}", safeUser(userId)));
        Path privateKey = keyDirectory.resolve("id_ed25519");
        if (!Files.isRegularFile(privateKey)) {
            throw new IllegalStateException("YuanRong SSH client key is missing");
        }
        long timeoutMillis = Math.max(1L, (long) (ssh.connectTimeoutSeconds() * 1000));
        try {
            SshClient client = SshClient.setUpDefaultClient();
            configureVerifier(client, ssh, keyDirectory);
            client.start();
            clientRef.set(client);
            ClientSession session = client.connect(username, host, ssh.port())
                    .verify(timeoutMillis).getSession();
            sessionRef.set(session);
            session.addPublicKeyIdentity(loadKey(privateKey));
            session.auth().verify(timeoutMillis);

            ClientChannel channel = relay.getCommand() == null || relay.getCommand().isBlank()
                    ? session.createShellChannel() : session.createExecChannel(relay.getCommand());
            SshRelaySession.TerminalSize initialSize = relay.getTerminalSize();
            PtyCapableChannelSession pty = channel instanceof PtyCapableChannelSession capable ? capable : null;
            if (pty != null) configurePty(pty, initialSize);
            channelRef.set(channel);
            channel.setIn(relay.getInput());
            channel.setOut(relay.getOutput());
            channel.setErr(relay.getError());
            channel.open().verify(timeoutMillis);
            if (pty != null) {
                relay.setResizeHandler(size -> sendWindowChange(pty, size));
                SshRelaySession.TerminalSize latestSize = relay.getTerminalSize();
                if (!latestSize.equals(initialSize)) sendWindowChange(pty, latestSize);
            }
            // EOF only means that the remote process closed its output.  MINA
            // can deliver the SSH exit-status immediately afterwards, so EOF
            // must not win the completion race and turn a non-zero status into
            // the default zero value.
            var events = channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED, ClientChannelEvent.EXIT_STATUS,
                    ClientChannelEvent.EXIT_SIGNAL),
                    Duration.ofSeconds(Math.max(1L, (long) config.agentTimeoutSeconds())));
            if (events.contains(ClientChannelEvent.TIMEOUT)) return 124;
            Integer status = channel.getExitStatus();
            return status == null ? 0 : status;
        } catch (Exception error) {
            throw new IllegalStateException("YuanRong SSH relay failed", error);
        }
    }

    private static void configurePty(PtyCapableChannelSession channel, SshRelaySession.TerminalSize size) {
        channel.setUsePty(true);
        channel.setPtyType(size.terminalType());
        channel.setPtyColumns(size.columns());
        channel.setPtyLines(size.lines());
        channel.setPtyWidth(size.width());
        channel.setPtyHeight(size.height());
    }

    private static void sendWindowChange(PtyCapableChannelSession channel, SshRelaySession.TerminalSize size) {
        try {
            channel.sendWindowChange(size.columns(), size.lines(), size.width(), size.height());
        } catch (java.io.IOException error) {
            LOG.warn("[AgentOS] YuanRong SSH terminal resize failed: {}", error.getMessage());
        }
    }

    private void configureVerifier(SshClient client, YuanrongSshSettings ssh, Path keyDirectory) {
        String expected = ssh.hostFingerprint() == null ? "" : ssh.hostFingerprint().strip();
        if (!expected.isEmpty()) {
            client.setServerKeyVerifier((session, remote, key) -> expected.equals(KeyUtils.getFingerPrint(key)));
            return;
        }
        String configured = ssh.knownHostsPath() == null ? "" : ssh.knownHostsPath().strip();
        Path knownHosts = configured.isEmpty() ? keyDirectory.resolve("known_hosts") : Path.of(configured);
        if (Files.isRegularFile(knownHosts)) {
            client.setServerKeyVerifier(new KnownHostsServerKeyVerifier(
                    RejectAllServerKeyVerifier.INSTANCE, knownHosts));
            return;
        }
        if (!ssh.allowInsecureHostKey()) {
            throw new IllegalStateException("known_hosts or host_fingerprint is required for YuanRong SSH");
        }
        LOG.warn("[AgentOS] INSECURE YuanRong SSH host-key verification is disabled");
        client.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
    }

    private static KeyPair loadKey(Path path) throws Exception {
        try (InputStream input = Files.newInputStream(path)) {
            Iterator<KeyPair> iterator = SecurityUtils.loadKeyPairIdentities(null,
                    NamedResource.ofName(path.getFileName().toString()), input, FilePasswordProvider.EMPTY).iterator();
            if (!iterator.hasNext()) throw new IllegalArgumentException("no SSH key identity found");
            return iterator.next();
        }
    }

    private YuanrongSshSettings settings() {
        return config.ssh() == null ? YuanrongSshSettings.DEFAULT : config.ssh();
    }

    private static void closeAll(AtomicReference<ClientChannel> channelRef,
            AtomicReference<ClientSession> sessionRef, AtomicReference<SshClient> clientRef) {
        ClientChannel channel = channelRef.getAndSet(null);
        if (channel != null) channel.close(false);
        ClientSession session = sessionRef.getAndSet(null);
        if (session != null) session.close(false);
        SshClient client = clientRef.getAndSet(null);
        if (client != null) client.stop();
    }

    private static String safeUser(String value) {
        String safe = value == null ? "" : value.replaceAll("[^A-Za-z0-9_.-]", "_");
        return safe.isBlank() ? "default" : safe;
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) current = current.getCause();
        return current;
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
