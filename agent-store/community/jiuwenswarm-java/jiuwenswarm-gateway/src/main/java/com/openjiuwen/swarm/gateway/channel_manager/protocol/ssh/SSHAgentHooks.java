/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Hooks that connect the SSH proxy server to the SshChannel's session management.
 *
 * <p>Mirrors Python's {@code SSHAgentHooks} dataclass in
 * {@code channel_manager/protocol/ssh/server.py}.
 *
 * @since 0.2.0
 */
public class SSHAgentHooks {

    private final RegisterSession registerSession;
    private final UnregisterSession unregisterSession;
    private final SubmitRelay submitRelay;
    private final WaitRelayDone waitRelayDone;

    public SSHAgentHooks(
            RegisterSession registerSession,
            UnregisterSession unregisterSession,
            SubmitRelay submitRelay,
            WaitRelayDone waitRelayDone) {
        this.registerSession = registerSession;
        this.unregisterSession = unregisterSession;
        this.submitRelay = submitRelay;
        this.waitRelayDone = waitRelayDone;
    }

    public CompletableFuture<Void> registerSession(String sessionId, Object process,
                                                    String username, String clientAddr) {
        return registerSession.apply(sessionId, process, username, clientAddr);
    }

    public CompletableFuture<Void> unregisterSession(String sessionId) {
        return unregisterSession.apply(sessionId);
    }

    public CompletableFuture<Void> submitRelay(String sessionId, Map<String, Object> metadata) {
        return submitRelay.apply(sessionId, metadata);
    }

    public CompletableFuture<Integer> waitRelayDone(String sessionId) {
        return waitRelayDone.apply(sessionId);
    }

    @FunctionalInterface
    public interface RegisterSession {
        CompletableFuture<Void> apply(String sessionId, Object process, String username, String clientAddr);
    }

    @FunctionalInterface
    public interface UnregisterSession {
        CompletableFuture<Void> apply(String sessionId);
    }

    @FunctionalInterface
    public interface SubmitRelay {
        CompletableFuture<Void> apply(String sessionId, Map<String, Object> metadata);
    }

    @FunctionalInterface
    public interface WaitRelayDone {
        CompletableFuture<Integer> apply(String sessionId);
    }
}
