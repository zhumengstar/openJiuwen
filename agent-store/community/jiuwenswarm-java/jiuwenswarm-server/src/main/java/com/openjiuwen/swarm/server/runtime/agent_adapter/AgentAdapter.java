/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import com.openjiuwen.swarm.common.schema.agent.AgentRequest;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Minimal capability set every SDK adapter must satisfy.
 *
 * <p>Mirrors Python's {@code AgentAdapter} {@code Protocol} in
 * {@code jiuwenswarm/server/runtime/agent_adapter/agent_adapters.py}.
 * The Facade ({@code interface.py}) depends only on this interface;
 * individual adapter modules implement it without any coupling to each
 * other.
 *
 * <h2>Stream shape</h2>
 * {@link #processMessageStream(AgentRequest, Map)} returns a generic
 * {@code Object} that the caller iterates. The canonical implementations
 * return either a JDK {@link java.util.stream.Stream} or a
 * {@link reactor.core.publisher.Flux}; the runtime side of the Facade
 * is responsible for picking the iterator.
 *
 * @since 0.2.5
 */
public interface AgentAdapter extends AutoCloseable {

    /**
     * Initialize the underlying SDK agent from config.
     *
     * <p>Called once on startup and again after skill install/uninstall.
     *
     * @param config  initial configuration (may be {@code null})
     * @param mode    primary mode (e.g. {@code agent}, {@code code},
     *                {@code team})
     * @param subMode optional sub-mode (e.g. {@code normal}, {@code plan})
     */
    CompletableFuture<Void> createInstance(Map<String, Object> config, String mode, String subMode);

    /** Return the currently initialized SDK agent, or {@code null} before initialization. */
    Object getInstance();

    /** Return the initialized SDK agent, building it from the last configuration when necessary. */
    CompletableFuture<Object> ensureInstance();

    /**
     * Hot-reload configuration without restarting the process.
     *
     * @param configBase        optional complete config snapshot; if
     *                          provided, use it instead of reading
     *                          {@code config.yaml}
     * @param envOverrides      optional environment variable overrides;
     *                          only override keys present in the request
     * @param targetSessionId   optional session id to limit the
     *                          session-scoped reload fan-out
     */
    CompletableFuture<Void> reloadAgentConfig(Map<String, Object> configBase,
                                              Map<String, Object> envOverrides,
                                              String targetSessionId);

    /**
     * Execute a single non-streaming request and return the response.
     *
     * @param request the agent request
     * @param inputs  pre-built inputs dict carrying {@code conversation_id}
     *                and {@code query}
     */
    CompletableFuture<AgentResponse> processMessageImpl(AgentRequest request, Map<String, Object> inputs);

    /**
     * Execute a streaming request; yield response chunks.
     *
     * <p>Returns a generic publisher so the Facade can stay
     * implementation-agnostic (Stream / Flux / Iterable).
     */
    Object processMessageStreamImpl(AgentRequest request, Map<String, Object> inputs);

    /** Stream one turn without converting the runtime callback into a buffered collection. */
    void streamMessage(AgentRequest request, Map<String, Object> inputs,
                       AgentAdapterStreamObserver observer);

    /**
     * Handle interrupt requests (pause / resume / cancel / supplement).
     */
    CompletableFuture<AgentResponse> processInterrupt(AgentRequest request);

    /**
     * Handle a user answer for evolution approval or permission
     * approval.
     */
    CompletableFuture<AgentResponse> handleUserAnswer(AgentRequest request);

    /**
     * Handle a person's reply to a pending swarmflow human-session turn.
     *
     * <p>Builds a {@code HumanAgentMessage(target="swarmflow:<run_id>:<corr>")}
     * and delivers it via {@code team_manager.interact} (the agent-core
     * thin route).
     */
    CompletableFuture<AgentResponse> handleSwarmflowReply(AgentRequest request);

    /**
     * Handle heartbeat requests.
     */
    CompletableFuture<AgentResponse> handleHeartbeat(AgentRequest request);

    /** Compact the runtime context when the selected runtime exposes that capability. */
    CompletableFuture<Map<String, Object>> compact(String sessionId, Map<String, Object> options);

    /** Cancel current work and clear runtime conversation state for one session. */
    CompletableFuture<Void> reset(String sessionId);

    /** Release adapter-owned streams, models, tools, and runtime handles exactly once. */
    @Override
    void close();
}
