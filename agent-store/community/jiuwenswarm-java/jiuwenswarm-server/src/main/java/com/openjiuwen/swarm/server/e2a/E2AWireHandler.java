/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.e2a;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.concurrent.Threads;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.extensions.AgentServerChatHookContext;
import com.openjiuwen.swarm.common.extensions.AgentServerHookEvents;
import com.openjiuwen.swarm.common.extensions.ExtensionRegistry;
import com.openjiuwen.swarm.common.session.FileSessionStore;
import com.openjiuwen.service.spec.lifecycle.AgentReadiness;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.SessionLimitExceededException;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * WebSocket ingress handler that bridges the gateway's E2A wire protocol to
 * the runtime's {@link com.openjiuwen.service.spec.spi.ServeOrchestrator}.
 *
 * <p>Connection lifecycle:
 * <ol>
 *   <li>On connect, immediately send a {@code connection.ack} event frame so
 *       the gateway's handshake completes</li>
 *   <li>On each inbound text frame, parse it as an {@link E2AEnvelope}, convert
 *       to a {@link com.openjiuwen.service.spec.dto.ServeRequest} via
 *       {@link E2AServeBridge}, then dispatch to the orchestrator (streaming
 *       or unary depending on {@link E2AEnvelope#isStream()})</li>
 *   <li>Send back E2A wire dicts produced by {@link E2AServeBridge}</li>
 * </ol>
 *
 * <p>Threading model:
 * <ul>
 *   <li>{@link #handleTextMessage} runs on the WS I/O thread (Tomcat) — it parses
 *       the envelope and immediately submits the dispatch body to {@link #dispatchExecutor}.
 *       This frees the I/O thread to keep reading ping/pong frames.</li>
 *   <li>Each outbound send goes through a {@link ConcurrentWebSocketSessionDecorator},
 *       which provides bounded concurrent-send queues with backpressure so that a
 *       long LLM stream cannot saturate the WS I/O thread and starve pong responses.</li>
 *   <li>{@link #getSendTimeLimit()} / {@link #getSendBufferSizeLimit()} override the
 *       Spring defaults (10s / 512 KiB) with larger caps suitable for chunked agent streams.</li>
 * </ul>
 *
 * <p>The endpoint remains active without an orchestrator so session creation and history restoration work
 * before model configuration. The typed dispatcher gates only {@code chat.send} on agent readiness.
 *
 * @since 0.2.0
 */
public class E2AWireHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(E2AWireHandler.class);

    /**
     * Send time limit (milliseconds) enforced by the per-session
     * {@link ConcurrentWebSocketSessionDecorator}. Long orchestrator stalls must surface
     * as exceptions rather than block the WS I/O thread (which would starve ping/pong).
     */
    static final int DECORATOR_SEND_TIME_LIMIT_MS = 30 * 1000;
    /** Buffer size limit (bytes) for the per-session send decorator. */
    static final int DECORATOR_BUFFER_BYTES = 5 * 1024 * 1024;
    /** Grace period for executor shutdown. */
    private static final long SHUTDOWN_AWAIT_SECONDS = 2;

    private final ObjectProvider<ExtensionRegistry> extensionRegistryProvider;
    private final E2ARequestDispatcher dispatcher;
    private final ExecutorService dispatchExecutor;
    /** When {@code true}, wrap incoming sessions with {@link ConcurrentWebSocketSessionDecorator}. */
    private final boolean wrapSessions;
    /** Per-connection wrapped sessions that use {@link ConcurrentWebSocketSessionDecorator}. */
    private final ConcurrentMap<String, WebSocketSession> sessions = new ConcurrentHashMap<>();

    /**
     * @param orchestratorProvider the serve orchestrator provider
     * @param readinessProvider    the agent readiness provider
     * @since 0.2.0
     */
    public E2AWireHandler(ObjectProvider<ServeOrchestrator> orchestratorProvider,
        ObjectProvider<AgentReadiness> readinessProvider,
        ObjectProvider<ExtensionRegistry> extensionRegistryProvider) {
        this(orchestratorProvider, readinessProvider, extensionRegistryProvider,
                new E2ARequestDispatcher(orchestratorProvider, readinessProvider, new FileSessionStore()),
                Threads.newCachedDaemonExecutor("e2a-dispatch-"),
                true);
    }

    /** Complete constructor with an explicit typed request dispatcher. */
    public E2AWireHandler(ObjectProvider<ServeOrchestrator> orchestratorProvider,
        ObjectProvider<AgentReadiness> readinessProvider,
        ObjectProvider<ExtensionRegistry> extensionRegistryProvider,
        E2ARequestDispatcher dispatcher) {
        this(orchestratorProvider, readinessProvider, extensionRegistryProvider, dispatcher,
                Threads.newCachedDaemonExecutor("e2a-dispatch-"),
                true);
    }

    /**
     * Backward-compatible constructor for callers that inject a custom dispatch executor.
     */
    public E2AWireHandler(ObjectProvider<ServeOrchestrator> orchestratorProvider,
        ObjectProvider<AgentReadiness> readinessProvider,
        ObjectProvider<ExtensionRegistry> extensionRegistryProvider,
        E2ARequestDispatcher dispatcher,
        ExecutorService dispatchExecutor) {
        this(orchestratorProvider, readinessProvider, extensionRegistryProvider, dispatcher,
                dispatchExecutor, true);
    }

    /**
     * Full constructor allowing production wiring to inject a bounded dispatch
     * executor (and tests to inject a synchronous one).
     *
     * @param orchestratorProvider  serve orchestrator provider
     * @param readinessProvider    agent readiness provider
     * @param extensionRegistryProvider extension registry provider
     * @param dispatcher           typed request dispatcher
     * @param dispatchExecutor     executor used to run the dispatch body off the WS I/O thread
     * @param wrapSessions         when {@code true}, wrap each session with
     *                             {@link ConcurrentWebSocketSessionDecorator}. Tests can pass
     *                             {@code false} to keep frame delivery synchronous.
     */
    public E2AWireHandler(ObjectProvider<ServeOrchestrator> orchestratorProvider,
        ObjectProvider<AgentReadiness> readinessProvider,
        ObjectProvider<ExtensionRegistry> extensionRegistryProvider,
        E2ARequestDispatcher dispatcher,
        ExecutorService dispatchExecutor,
        boolean wrapSessions) {
        this.extensionRegistryProvider = extensionRegistryProvider;
        this.dispatcher = dispatcher;
        this.dispatchExecutor = dispatchExecutor;
        this.wrapSessions = wrapSessions;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        log.info("E2A WS connection established: {}", session.getId());
        // Wrap with a bounded concurrent-send decorator so LLM chunk bursts cannot
        // serialize on the WS session monitor and starve Tomcat's pong responses.
        WebSocketSession effective = wrapSessions
                ? new ConcurrentWebSocketSessionDecorator(
                        session, DECORATOR_SEND_TIME_LIMIT_MS, DECORATOR_BUFFER_BYTES)
                : session;
        sessions.put(session.getId(), effective);
        sendConnectionAck(effective);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        String payload = message.getPayload();
        E2AEnvelope envelope;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> data = Json.MAPPER.readValue(payload, Map.class);
            envelope = E2AEnvelope.fromDict(data);
        } catch (Exception e) {
            log.warn("Failed to parse E2A envelope from ws frame: {}", e.getMessage());
            sendJsonError(session, null, "E2A.INVALID_JSON", e.getMessage());
            return;
        }
        if (envelope.getRequestId() == null || envelope.getRequestId().isBlank()) {
            envelope.setRequestId(UUID.randomUUID().toString());
        }
        // Use the per-connection wrapped session so concurrent outbound sends go
        // through the decorator's bounded queue.
        WebSocketSession effective = sessions.getOrDefault(session.getId(), session);
        final String reqId = envelope.getRequestId();
        final String method = envelope.getMethod();
        // Hand off the dispatch work so the WS I/O thread returns quickly and can
        // keep reading ping/pong frames during long orchestrator calls.
        CompletableFuture.runAsync(() -> {
            try {
                ExtensionRegistry registry = extensionRegistryProvider.getIfAvailable();
                if (registry != null && E2ARequestDispatcher.isChatMethod(method)) {
                    try {
                        registry.trigger(AgentServerHookEvents.BEFORE_CHAT_REQUEST,
                                new AgentServerChatHookContext(reqId, envelope.getChannel(),
                                        envelope.getSessionId(), method, envelope.getParams())).join();
                    } catch (RuntimeException hookErr) {
                        log.warn("AgentServer before-chat extension hook failed, request_id={}",
                                reqId, hookErr);
                        sendWireError(effective, envelope, "EXTENSION_HOOK_ERROR", hookErr.getMessage());
                        return;
                    }
                }
                dispatcher.dispatch(effective, envelope, this::sendJson);
            } catch (Exception e) {
                log.error("E2A request failed, request_id={}", reqId, e);
                sendWireError(effective, envelope, "AGENT_EXECUTION_ERROR", e.getMessage());
            }
        }, dispatchExecutor);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
        sessions.remove(session.getId());
        dispatcher.disconnect(session.getId());
        log.info("E2A WS connection closed: {} status={}", session.getId(), status);
    }

    @PreDestroy
    void shutdown() {
        dispatchExecutor.shutdown();
        try {
            if (!dispatchExecutor.awaitTermination(SHUTDOWN_AWAIT_SECONDS, TimeUnit.SECONDS)) {
                dispatchExecutor.shutdownNow();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            dispatchExecutor.shutdownNow();
        }
    }

    private void sendConnectionAck(WebSocketSession session) throws Exception {
        Map<String, Object> ack = new LinkedHashMap<>();
        ack.put("type", "event");
        ack.put("event", "connection.ack");
        ack.put("timestamp", System.currentTimeMillis() / 1000.0);
        sendJson(session, ack);
    }

    private void sendWireError(WebSocketSession session, E2AEnvelope envelope, String code, String message) {
        try {
            Map<String, Object> wire = E2AServeBridge.toWireError(envelope,
                "err-" + (envelope != null ? envelope.getRequestId() : UUID.randomUUID()), code, message);
            sendJson(session, wire);
        } catch (Exception e) {
            log.error("Failed to send E2A error wire: {}", e.getMessage());
        }
    }

    private void sendJsonError(WebSocketSession session, String requestId, String code, String message) {
        try {
            Map<String, Object> wire = com.openjiuwen.swarm.common.e2a.WireCodec.encodeJsonParseErrorWire(
                requestId != null ? requestId : "", "", message, "invalid-json");
            sendJson(session, wire);
        } catch (Exception e) {
            log.error("Failed to send json parse error wire: {}", e.getMessage());
        }
    }

    /**
     * Send one encoded E2A wire frame.
     *
     * <p>No {@code synchronized(session)} block here: concurrent sends are serialized
     * by the per-connection {@link ConcurrentWebSocketSessionDecorator}, which also
     * provides bounded backpressure and recovery when the underlying transport blocks.
     */
    private void sendJson(WebSocketSession session, Map<String, Object> data) throws Exception {
        try {
            session.sendMessage(new TextMessage(Json.stringify(data)));
        } catch (SessionLimitExceededException limitExceeded) {
            closeBlockedDelegate(session, limitExceeded);
            throw limitExceeded;
        }
    }

    private void closeBlockedDelegate(WebSocketSession session, SessionLimitExceededException limitExceeded) {
        if (!(session instanceof ConcurrentWebSocketSessionDecorator decorator)) {
            return;
        }
        try {
            decorator.getDelegate().close(limitExceeded.getStatus());
        } catch (Exception closeError) {
            limitExceeded.addSuppressed(closeError);
        }
    }

    /**
     * Push one server-initiated frame (e.g. a {@code trace.updated} hint) to
     * every connected E2A client.
     *
     * <p>Consumers route by {@code session_id} inside the payload; the push is
     * a watermark only — clients fetch new data over HTTP.</p>
     *
     * @param msg the encoded push frame
     * @return a future completing once every session was attempted
     */
    public java.util.concurrent.CompletableFuture<Void> sendPush(Map<String, Object> msg) {
        java.util.concurrent.CompletableFuture<Void> done =
                new java.util.concurrent.CompletableFuture<>();
        if (msg == null || sessions.isEmpty()) {
            done.complete(null);
            return done;
        }
        for (WebSocketSession session : sessions.values()) {
            try {
                sendJson(session, msg);
            } catch (Exception sendError) {
                log.warn("Failed to push server frame to session {}: {}",
                        session.getId(), sendError.getMessage());
            }
        }
        done.complete(null);
        return done;
    }
}
