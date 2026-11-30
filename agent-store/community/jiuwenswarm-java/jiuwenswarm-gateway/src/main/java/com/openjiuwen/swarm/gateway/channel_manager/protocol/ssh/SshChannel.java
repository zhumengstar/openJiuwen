/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.common.concurrent.Threads;
import com.openjiuwen.swarm.gateway.channel_manager.BaseChannel;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;
import com.openjiuwen.swarm.gateway.extensions.agentos.auth.AgentOSSshKeyIssuer;
import com.openjiuwen.swarm.gateway.extensions.agentos.auth.KeyRegistry;
import com.openjiuwen.swarm.gateway.extensions.agentos.auth.SshKeyIssuer;
import com.openjiuwen.swarm.gateway.extensions.agentos.auth.SshPublicKeyAuthenticator;

/**
 * SSH server channel that delivers {@code ssh.relay} requests to MessageHandler.
 *
 * <p>Mirrors Python's {@code SshChannel(BaseChannel)} in
 * {@code channel_manager/protocol/ssh/ssh_connect.py}. SSH clients
 * connect to the MINA SSHD server, and each session is relayed to MessageHandler
 * as an {@code ssh.relay} request.
 *
 * <p>Python's {@code asyncssh} → Apache MINA SSHD; Python's {@code asyncio.Event}
 * → {@link CompletableFuture}; Python's {@code asyncio.create_task} cleanup loop
 * → {@link ScheduledExecutorService}.
 *
 * @since 0.2.0
 */
public class SshChannel extends BaseChannel {

    private static final Logger LOG = LoggerFactory.getLogger(SshChannel.class);

    {
        name = "ssh";
    }

    private final SshChannelConfig config;
    private SSHProxy proxy;
    private Consumer<Message> onMessageCallback;
    private final Map<String, SshSession> sessions = new ConcurrentHashMap<>();
    private final KeyRegistry keyRegistry;
    private final SshPublicKeyAuthenticator authenticator;
    private final SshKeyIssuer keyIssuer;
    private final boolean authEnabled;
    private final SshRelayBroker relayBroker;
    private ScheduledExecutorService cleanupExecutor;

    /**
     * Per-session tracking record (mirrors Python's {@code _SshSession}).
     */
    private static class SshSession {
        final String sessionId;
        final Object process;
        final String username;
        final String clientAddr;
        volatile SshRelaySession relay;

        SshSession(String sessionId, Object process, String username, String clientAddr) {
            this.sessionId = sessionId;
            this.process = process;
            this.username = username;
            this.clientAddr = clientAddr;
        }
    }

    /**
     * @param config      SSH channel config
     * @param router      message router
     * @param keyRegistry key registry (may be {@code null}, creates new)
     */
    public SshChannel(SshChannelConfig config, RobotMessageRouter router, KeyRegistry keyRegistry,
            SshRelayBroker relayBroker) {
        super(config, router);
        this.config = config;
        this.keyRegistry = keyRegistry != null ? keyRegistry : new KeyRegistry();
        this.authenticator = new SshPublicKeyAuthenticator(this.keyRegistry);
        this.keyIssuer = new AgentOSSshKeyIssuer(
                this.keyRegistry,
                config.getAuth().getEphemeralKeyType() != null
                        ? config.getAuth().getEphemeralKeyType() : "ssh-ed25519");
        this.authEnabled = config.getAuth().isEnabled();
        this.relayBroker = relayBroker != null ? relayBroker : new SshRelayBroker();
    }

    public SshChannel(SshChannelConfig config, RobotMessageRouter router, KeyRegistry keyRegistry) {
        this(config, router, keyRegistry, null);
    }

    public SshChannel(SshChannelConfig config, RobotMessageRouter router) {
        this(config, router, null);
    }

    public String getChannelId() {
        return name;
    }

    public KeyRegistry getKeyRegistry() {
        return keyRegistry;
    }

    public SshPublicKeyAuthenticator getAuthenticator() {
        return authenticator;
    }

    public SshKeyIssuer getKeyIssuer() {
        return keyIssuer;
    }

    public SshRelayBroker getRelayBroker() { return relayBroker; }

    /**
     * Register a callback for inbound relay messages.
     */
    public void onMessage(Consumer<Message> callback) {
        this.onMessageCallback = callback;
    }

    @Override
    public CompletableFuture<Void> start() {
        if (running) {
            return CompletableFuture.completedFuture(null);
        }
        if (!config.isEnabled()) {
            LOG.info("[SSHChannel] disabled by config");
            return CompletableFuture.completedFuture(null);
        }
        if (!authEnabled && (!config.getAuth().isAllowInsecureAuth()
                || !isLoopback(config.getListenHost()))) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "SSH without authentication requires a loopback listen address and auth.allow_insecure_auth=true"));
        }
        if (!authEnabled) {
            LOG.warn("[SSHChannel] INSECURE loopback-only authentication bypass is enabled");
        }

        SSHAgentHooks hooks = buildAgentHooks();
        proxy = new SSHProxy(
                config.toProxyConfig(),
                hooks,
                keyRegistry,
                authenticator,
                authEnabled
        );

        running = true;

        return proxy.start().thenRun(() -> {
            if (authEnabled) {
                cleanupExecutor = Executors.newSingleThreadScheduledExecutor(
                        Threads.daemonFactory("ssh-key-cleanup-"));
                double interval = Math.max(1.0, config.getAuth().getCleanupIntervalSec());
                cleanupExecutor.scheduleAtFixedRate(this::cleanupExpiredKeys,
                        (long) interval, (long) interval, TimeUnit.SECONDS);
            }
            LOG.info("[SSHChannel] started (listen {}:{} -> MessageHandler; "
                            + "southbound relay via agent client; auth={})",
                    config.getListenHost(), config.getListenPort(), authEnabled);
        }).whenComplete((ignored, error) -> {
            if (error != null) running = false;
        });
    }

    @Override
    public CompletableFuture<Void> stop() {
        running = false;
        if (cleanupExecutor != null) {
            cleanupExecutor.shutdownNow();
            try {
                if (!cleanupExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                    LOG.warn("[SSHChannel] cleanup executor did not terminate cleanly");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            cleanupExecutor = null;
        }
        sessions.values().forEach(session -> {
            if (session.relay != null) session.relay.cancelRelay();
        });
        sessions.clear();
        relayBroker.close();
        if (proxy != null) {
            return proxy.stop().thenRun(() -> proxy = null);
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> send(Message msg) {
        LOG.debug("[SSHChannel] outbound message ignored (PTY relay channel): {}",
                msg.getId() != null ? msg.getId() : "");
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Delegate to AgentOS SSH key issuer (generate + register fingerprint).
     */
    public String issueEphemeralKey(String userId, String username, String sessionId, double ttlSec) {
        return keyIssuer.issueEphemeralKey(userId, username, sessionId, ttlSec);
    }

    // ── agent hooks wiring ───────────────────────────────

    private SSHAgentHooks buildAgentHooks() {
        return new SSHAgentHooks(
                this::registerSession,
                this::unregisterSession,
                this::submitRelay,
                this::waitRelayDone
        );
    }

    private CompletableFuture<Void> registerSession(String sessionId, Object process,
                                                     String username, String clientAddr) {
        sessions.put(sessionId, new SshSession(sessionId, process, username, clientAddr));
        return CompletableFuture.completedFuture(null);
    }

    private CompletableFuture<Void> unregisterSession(String sessionId) {
        SshSession session = sessions.remove(sessionId);
        relayBroker.remove(sessionId);
        if (session != null && session.relay != null && session.relay.cancelRelay()) {
            LOG.info("[SSHChannel] northbound session {} closed; cancelled southbound relay", sessionId);
        }
        return CompletableFuture.completedFuture(null);
    }

    private CompletableFuture<Integer> waitRelayDone(String sessionId) {
        SshSession session = sessions.get(sessionId);
        if (session == null || session.relay == null) {
            return CompletableFuture.completedFuture(1);
        }
        CompletableFuture<Integer> done = session.relay.getDone();
        return done.completeOnTimeout(124, Math.max(1L, (long) config.getRelayTimeoutSec()), TimeUnit.SECONDS)
                .whenComplete((code, error) -> {
                    if (code != null && code == 124) {
                    LOG.error("[SSHChannel] relay timeout for session {} (no southbound handler "
                            + "completed the relay within {}s); cancelling southbound relay",
                            sessionId, (long) config.getRelayTimeoutSec());
                    session.relay.cancelRelay();
                    session.relay.complete(124);
                    }
                });
    }

    private CompletableFuture<Void> submitRelay(String sessionId, Map<String, Object> metadata) {
        SshSession session = sessions.get(sessionId);
        if (session == null) {
            LOG.error("[SSHChannel] unknown relay session: {}", sessionId);
            return CompletableFuture.completedFuture(null);
        }

        if (!(session.process instanceof SSHProxy.RelayTransport transport)) {
            return CompletableFuture.failedFuture(new IllegalStateException("invalid process-local SSH relay transport"));
        }
        SshRelaySession relay = new SshRelaySession(sessionId, transport.input(), transport.output(),
                transport.error(), transport::close);
        relay.updateTerminalSize(transport.terminalSize());
        transport.setResizeListener(relay::updateTerminalSize);
        session.relay = relay;
        relayBroker.register(relay);

        if (onMessageCallback == null) {
            LOG.warn("[SSHChannel] no message callback registered; relay {} will exit with code 1", sessionId);
            relay.complete(1);
            return CompletableFuture.completedFuture(null);
        }

        String username = strOr(metadata.get("username"), "unknown").strip();
        if (username.isEmpty()) {
            username = "unknown";
        }
        String userId = strOr(metadata.get("user_id"), username).strip();
        if (userId.isEmpty()) {
            userId = username;
        }

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("relay_session_id", sessionId);
        String command = strOr(metadata.get("command"), "").strip();
        if (!command.isEmpty()) {
            params.put("command", command);
            relay.setCommand(command);
        }

        Message msg = new Message();
        msg.setId("ssh_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        msg.setType("req");
        msg.setChannelId(name);
        msg.setSessionId(sessionId);
        msg.setUserId(userId);
        msg.setParams(params);
        msg.setTimestamp(Instant.now().toEpochMilli() / 1000.0);
        msg.setOk(true);
        msg.setReqMethod(ReqMethod.SSH_RELAY);
        msg.setStream(false);
        msg.setMetadata(metadata);

        LOG.info("[SSHChannel] deliver to MessageHandler: session={} method={}",
                sessionId, ReqMethod.SSH_RELAY.value());

        try {
            onMessageCallback.accept(msg);
        } catch (Exception e) {
            LOG.error("[SSHChannel] on_message callback failed: {}", e.getMessage());
            relay.complete(1);
        }
        return CompletableFuture.completedFuture(null);
    }

    // ── cleanup loop ─────────────────────────────────────

    private void cleanupExpiredKeys() {
        try {
            int removed = keyRegistry.cleanupExpired();
            if (removed > 0) {
                LOG.debug("[SSHChannel] cleaned up {} expired key entries", removed);
            }
        } catch (Exception e) {
            LOG.warn("[SSHChannel] cleanup error: {}", e.getMessage());
        }
    }

    // ── util ─────────────────────────────────────────────

    private static String strOr(Object v, String def) {
        if (v == null) return def;
        String s = String.valueOf(v);
        return s;
    }

    private static boolean isLoopback(String host) {
        String value = host == null ? "" : host.strip();
        return "127.0.0.1".equals(value) || "::1".equals(value) || "localhost".equalsIgnoreCase(value);
    }
}
