/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

import com.openjiuwen.service.spec.spi.AgentHandler;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Independently owned Agent Runtime entry backed by one runtime handler. */
public final class HandlerAgentRuntime implements AgentRuntime {
    private final AgentHandler handler;
    private final AutoCloseable ownedResource;
    private final Consumer<String> cancellation;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Create a pool runtime around an unstarted handler. */
    public HandlerAgentRuntime(AgentHandler handler) {
        this(handler, null, null);
    }

    /** Create a runtime with an additional resource closed after the handler. */
    public HandlerAgentRuntime(AgentHandler handler, AutoCloseable ownedResource) {
        this(handler, ownedResource, null);
    }

    /** Create a runtime with targeted cancellation and an additional owned resource. */
    public HandlerAgentRuntime(AgentHandler handler, AutoCloseable ownedResource, Consumer<String> cancellation) {
        this.handler = Objects.requireNonNull(handler, "handler");
        this.ownedResource = ownedResource;
        this.cancellation = cancellation;
    }

    /** Return the handler while this runtime is open. */
    public AgentHandler handler() {
        if (closed.get()) {
            throw new AgentPoolException("AGENT_CLOSED", "Agent runtime is closed");
        }
        return handler;
    }

    @Override
    public CompletionStage<Void> start() {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new AgentPoolException("AGENT_CLOSED", "Agent runtime is closed"));
        }
        if (started.compareAndSet(false, true)) {
            try {
                handler.start();
            } catch (RuntimeException | Error error) {
                started.set(false);
                return CompletableFuture.failedFuture(error);
            }
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public boolean isReady() {
        return started.get() && !closed.get();
    }

    @Override
    public CompletionStage<Void> cancel(String sessionId, String ownerId) {
        if (!closed.get()) {
            if (cancellation != null) {
                cancellation.accept(sessionId);
            }
            handler.clearSession(sessionId);
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletionStage<Void> close() {
        if (closed.compareAndSet(false, true)) {
            started.set(false);
            try {
                handler.stop();
            } finally {
                closeOwnedResource();
            }
        }
        return CompletableFuture.completedFuture(null);
    }

    private void closeOwnedResource() {
        if (ownedResource == null) {
            return;
        }
        try {
            ownedResource.close();
        } catch (Exception error) {
            throw new AgentPoolException("AGENT_CLOSE_FAILED", "Agent-owned runtime resource could not close", error);
        }
    }
}
