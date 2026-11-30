/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Process-local broker for SSH streams. Only opaque session ids cross the message boundary.
 */
public final class SshRelayBroker implements AutoCloseable {
    private final ConcurrentMap<String, SshRelaySession> sessions = new ConcurrentHashMap<>();

    public void register(SshRelaySession session) {
        if (session == null) throw new IllegalArgumentException("relay session cannot be null");
        SshRelaySession previous = sessions.putIfAbsent(session.getSessionId(), session);
        if (previous != null && previous != session) {
            throw new IllegalStateException("relay session already registered");
        }
    }

    public Optional<SshRelaySession> find(String sessionId) {
        return Optional.ofNullable(sessions.get(sessionId));
    }

    /** Atomically claim a relay so that it can only be handled once. */
    public Optional<SshRelaySession> claim(String sessionId) {
        if (sessionId == null) return Optional.empty();
        return Optional.ofNullable(sessions.remove(sessionId));
    }

    public void remove(String sessionId) {
        SshRelaySession relay = sessions.remove(sessionId);
        if (relay != null) relay.cancelRelay();
    }

    public int size() { return sessions.size(); }

    @Override
    public void close() {
        sessions.values().forEach(SshRelaySession::cancelRelay);
        sessions.clear();
    }
}
