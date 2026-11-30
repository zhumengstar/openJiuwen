/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Typed ownership token for one active use of an agent runtime.
 *
 * @since 0.2.5
 */
public final class AgentLease implements AutoCloseable {
    @FunctionalInterface
    interface Releaser {
        boolean release(UUID leaseId, String ownerId);
    }

    private final UUID leaseId;
    private final AgentPoolKey poolKey;
    private final String sessionId;
    private final String channelId;
    private final String ownerId;
    private final Instant acquiredAt;
    private final AgentRuntime runtime;
    private final Releaser releaser;
    private final AtomicBoolean closed = new AtomicBoolean();

    AgentLease(UUID leaseId, AgentPoolKey poolKey, String sessionId, String channelId, String ownerId,
            Instant acquiredAt, AgentRuntime runtime, Releaser releaser) {
        this.leaseId = Objects.requireNonNull(leaseId, "leaseId");
        this.poolKey = Objects.requireNonNull(poolKey, "poolKey");
        this.sessionId = requireText(sessionId, "sessionId");
        this.channelId = requireText(channelId, "channelId");
        this.ownerId = requireText(ownerId, "ownerId");
        this.acquiredAt = Objects.requireNonNull(acquiredAt, "acquiredAt");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.releaser = Objects.requireNonNull(releaser, "releaser");
    }

    public UUID leaseId() {
        return leaseId;
    }

    public AgentPoolKey poolKey() {
        return poolKey;
    }

    public String sessionId() {
        return sessionId;
    }

    public String channelId() {
        return channelId;
    }

    public String ownerId() {
        return ownerId;
    }

    public Instant acquiredAt() {
        return acquiredAt;
    }

    public AgentRuntime runtime() {
        return runtime;
    }

    public boolean isClosed() {
        return closed.get();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            releaser.release(leaseId, ownerId);
        }
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.trim();
    }
}
