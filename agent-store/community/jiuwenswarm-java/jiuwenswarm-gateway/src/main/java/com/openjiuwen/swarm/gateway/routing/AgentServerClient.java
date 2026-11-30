/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.routing;

import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Abstract WebSocket client interface between the Gateway and the AgentServer.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.routing.agent_client.AgentServerClient} ABC (60-93).
 *
 * @since 0.2.0
 */
public interface AgentServerClient {

    /**
     * Establish a WebSocket connection to the AgentServer.
     *
     * @param uri {@code ws://} or {@code wss://} URI
     * @return a future that completes when the connection.ack handshake finishes
     * @since 0.2.0
     */
    CompletableFuture<Void> connect(String uri);

    /**
     * Disconnect from the AgentServer.
     *
     * @return a future that completes when the connection is closed
     * @since 0.2.0
     */
    CompletableFuture<Void> disconnect();

    /**
     * Cache/update a server-config snapshot — no-op for the default WebSocket client.
     *
     * @param config server config
     * @param env environment map (nullable)
     * @since 0.2.0
     */
    void setOrUpdateServerConfig(Map<String, Object> config, Map<String, String> env);

    /**
     * Send an envelope and await the full unary response.
     *
     * @param envelope envelope (will be forced to {@code is_stream=false})
     * @return future that completes with the parsed response
     * @since 0.2.0
     */
    CompletableFuture<AgentResponse> sendRequest(E2AEnvelope envelope);

    /**
     * Send an envelope and receive a streaming response.
     *
     * <p>Mirrors Python's {@code AsyncIterator[AgentResponseChunk]} return type. Java surfaces this as a
     * {@link Stream} that completes when the server sends the {@code is_complete} chunk (plus the trailing grace
     * window). The stream must be closed by the caller to release the in-flight queue slot.
     *
     * @param envelope envelope (will be forced to {@code is_stream=true})
     * @return a stream of chunks
     * @since 0.2.0
     */
    Stream<AgentResponseChunk> sendRequestStream(E2AEnvelope envelope);

    /**
     * Register a server-push bypass handler.
     *
     * <p>Frames whose metadata carries {@code E2A_WIRE_SERVER_PUSH_KEY} are dispatched to this handler and bypass
     * the request_id queue entirely.
     *
     * @param handler handler (nullable to clear)
     * @since 0.2.0
     */
    void setServerPushHandler(Function<Map<String, Object>, CompletableFuture<Void>> handler);
}
