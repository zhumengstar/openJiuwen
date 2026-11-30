/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.routing;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.SensitiveDataFilter;
import com.openjiuwen.swarm.common.concurrent.Threads;
import com.openjiuwen.swarm.common.SwarmException;
import com.openjiuwen.swarm.common.e2a.E2AConstants;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.e2a.WireCodec;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.Spliterator;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * {@code websockets}-based {@link AgentServerClient} implementation.
 *
 * <p>Uses OkHttp WebSockets and named daemon threads for the receive loop while preserving
 * the AgentServer wire protocol.
 *
 * <p><b>Protocol summary (mirrors Python exactly):</b>
 * <ul>
 *   <li>Outgoing: {@link E2AEnvelope#toDict()} serialized as JSON</li>
 *   <li>Incoming unary: one E2AResponse-wire JSON parsed via
 *       {@link WireCodec#parseAgentServerWireUnary(Map)}</li>
 *   <li>Incoming streaming: multiple E2AResponse-wire chunks parsed via
 *       {@link WireCodec#parseAgentServerWireChunk(Map)}</li>
 * </ul>
 *
 * <p><b>Critical mechanisms preserved from Python:</b>
 * <ul>
 *   <li><b>connection.ack handshake</b> — after {@code connect()}, the first frame must be a JSON object with
 *       {@code type=="event"} and {@code event=="connection.ack"} (5-second timeout)</li>
 *   <li><b>request_id demuxer</b> — incoming frames routed to per-request_id queues under a queue lock</li>
 *   <li><b>server-push bypass</b> — frames whose {@code metadata[E2A_WIRE_SERVER_PUSH_KEY]} is truthy bypass the
 *       queue path and are dispatched to the registered handler</li>
 *   <li><b>cancelled-request-id straggler drop</b> — after a request finishes, its request_id is marked cancelled
 *       for 2.0s so the receiver silently drops late frames</li>
 *   <li><b>duplicate in-flight guard</b> — registering a queue for a request_id that already has one raises</li>
 *   <li><b>trailing-message grace</b> — after an {@code is_complete} chunk, the stream waits up to 0.7s for late
 *       chunks before terminating</li>
 *   <li><b>unary timeout</b> — 600s</li>
 * </ul>
 *
 * @since 0.2.0
 */
public class WebSocketAgentServerClient implements AgentServerClient, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(WebSocketAgentServerClient.class);

    /** Grace window to wait for trailing stream messages after {@code is_complete}. */
    static final double STREAM_TRAILING_MESSAGE_GRACE_SECONDS = 0.7;
    /** Unary request timeout. */
    static final double UNARY_REQUEST_TIMEOUT_SECONDS = 600.0;
    /** Max WebSocket frame size (8 MiB). */
    static final int WS_MAX_SIZE = 8 * (1 << 20);
    /** Cancelled-request-id hold time (seconds). */
    static final double CANCELLED_REQUEST_ID_HOLD_SECONDS = 2.0;
    /** connection.ack handshake timeout (seconds). */
    static final double CONNECTION_ACK_TIMEOUT_SECONDS = 5.0;
    /** Reconnect base backoff (seconds). Mirrors Python {@code _connect_with_retry}. */
    static final double RECONNECT_BASE_BACKOFF_SECONDS = 0.2;
    /** Reconnect max backoff (seconds). */
    static final double RECONNECT_MAX_BACKOFF_SECONDS = 5.0;
    /** Reconnect max attempts before giving up on a single lazy reconnect. */
    static final int RECONNECT_MAX_ATTEMPTS = 12;
    /** TCP probe timeout when checking AgentServer reachability before WS handshake. */
    static final int RECONNECT_TCP_PROBE_TIMEOUT_MS = 500;

    private final Double pingInterval;
    private final Double pingTimeout;

    private volatile String uri;
    private volatile WebSocket ws;
    /** Send lock — mirrors Python's {@code self._lock}. */
    private final Object sendLock = new Object();
    /** Reconnect lock — mirrors Python's {@code self._reconnect_lock}. */
    private final ReentrantLock reconnectLock = new ReentrantLock();
    private volatile boolean serverReady = false;
    /** Demultiplexing queues: request_id (normalized to String) → queue. */
    private final Map<String, LinkedBlockingQueue<Map<String, Object>>> messageQueues = new ConcurrentHashMap<>();
    /** Lock that serializes queue operations (mirrors Python's {@code _queue_lock}). */
    private final Object queueLock = new Object();
    /** Cancelled request_ids — late frames are silently dropped. */
    private final Set<String> cancelledRequestIds = ConcurrentHashMap.newKeySet();
    private volatile boolean running = false;
    private Thread receiverThread;
    /** Server-push bypass handler (nullable). */
    private volatile Function<Map<String, Object>, CompletableFuture<Void>> onServerPush;
    private final OkHttpClient client;
    /** Java 17-compatible executor for delayed cleanup tasks and server-push dispatch. */
    private final ExecutorService async = Threads.newCachedDaemonExecutor("ws-agent-client-");

    /**
     * @param pingInterval ping interval in seconds (nullable disables). Mapped to OkHttp's
     *                     {@link OkHttpClient.Builder#pingInterval(long, TimeUnit)} which
     *                     doubles as the pong deadline. Should comfortably exceed the
     *                     upstream agent's worst-case single-turn latency; the previous
     *                     20s default caused spurious ping/pong cancels under load.
     * @param pingTimeout  pong timeout in seconds (nullable disables)
     * @since 0.2.0
     */
    public WebSocketAgentServerClient(Double pingInterval, Double pingTimeout) {
        this.pingInterval = pingInterval;
        this.pingTimeout = pingTimeout;
        OkHttpClient.Builder b = new OkHttpClient.Builder();
        if (pingInterval != null) {
            b.pingInterval((long) (pingInterval * 1000), TimeUnit.MILLISECONDS);
        }
        b.readTimeout(0, TimeUnit.SECONDS); // no read timeout — receiver loop drives lifecycle
        this.client = b.build();
    }

    /**
     * Default constructor — {@code pingInterval=90s}, {@code pingTimeout=300s}.
     *
     * <p>The 90s default covers LLM p99 turn times (currently up to ~13.5s for chat
     * completion plus tool execution), leaving enough margin for the agent-server
     * WebSocket reader to recover from backpressure and respond to pongs.
     */
    public WebSocketAgentServerClient() {
        this(90.0, 300.0);
    }

    @Override
    public void setServerPushHandler(Function<Map<String, Object>, CompletableFuture<Void>> handler) {
        this.onServerPush = handler;
    }

    @Override
    public void setOrUpdateServerConfig(Map<String, Object> config, Map<String, String> env) {
        // No-op for the default WebSocket client (mirrors Python).
    }

    /** @return whether AgentServer has sent {@code connection.ack}. */
    public boolean isServerReady() {
        return serverReady;
    }

    @Override
    public CompletableFuture<Void> connect(String uri) {
        // Public connect is now a thin wrapper around connectNoRetry so the
        // AgentServerClient interface contract is unchanged. Lazy reconnects
        // (after a drop) go through connectWithRetry → connectNoRetry.
        return connectNoRetry(uri);
    }

    /**
     * Open a WebSocket to {@code uri} once, with no retry. Used by both the
     * initial {@link #connect} call and by {@link #connectWithRetry} for each
     * retry attempt. Throws via the returned future on failure.
     */
    private CompletableFuture<Void> connectNoRetry(String uri) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        if (ws != null) {
            disconnect().join();
        }
        LOG.info("connecting to AgentServer: {}", uri);
        this.uri = uri;
        this.serverReady = false;

        String origin = buildWsOrigin(uri);
        Request.Builder rb = new Request.Builder().url(uri);
        if (origin != null) {
            rb.header("Origin", origin);
        }
        Request request = rb.build();

        AtomicReference<CompletableFuture<Void>> handshakeFuture = new AtomicReference<>(future);
        AtomicBoolean handshakeDone = new AtomicBoolean(false);

        this.ws = client.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                LOG.info("ws connection open, awaiting connection.ack");
                // Schedule handshake timeout
                async.submit((Callable<Void>) () -> {
                    try {
                        Thread.sleep((long) (CONNECTION_ACK_TIMEOUT_SECONDS * 1000));
                        if (handshakeDone.compareAndSet(false, true)) {
                            LOG.warn("connection.ack handshake timed out after {}s",
                                    CONNECTION_ACK_TIMEOUT_SECONDS);
                            // Still proceed — receiver loop starts regardless
                            startReceiverLoop(webSocket);
                            future.complete(null);
                        }
                    } catch (InterruptedException ignored) {
                    }
                    return null;
                });
            }

            @Override
            public void onMessage(WebSocket webSocket, String text) {
                handleIncomingText(webSocket, text, handshakeDone, future);
            }

            @Override
            public void onMessage(WebSocket webSocket, ByteString bytes) {
                handleIncomingText(webSocket, bytes.utf8(), handshakeDone, future);
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                LOG.error("ws connection failure: {}", t.getMessage(), t);
                if (!handshakeDone.compareAndSet(false, true)) {
                    future.completeExceptionally(new SwarmException("ws connect failed: " + t.getMessage(), t));
                }
                // Mark the connection dead so the next sendRequest/sendRequestStream
                // triggers a lazy reconnect. Mirrors Python's _stop_receiver_after_fatal_error.
                markConnectionDead(t);
            }

            @Override
            public void onClosed(WebSocket webSocket, int code, String reason) {
                LOG.info("ws closed: {} {}", code, reason);
                // Mark the connection dead; the next sendRequest/sendRequestStream
                // will trigger a lazy reconnect (mirrors Python's _connect_with_retry).
                markConnectionDead(null);
            }
        });
        return future;
    }

    /**
     * Handle an incoming text frame. During handshake, the first frame is inspected for {@code connection.ack}.
     * After handshake, frames go to the demuxer.
     */
    @SuppressWarnings("unchecked")
    private void handleIncomingText(WebSocket webSocket, String text, AtomicBoolean handshakeDone,
            CompletableFuture<Void> connectFuture) {
        Map<String, Object> data;
        try {
            data = Json.MAPPER.readValue(text, Map.class);
        } catch (Exception e) {
            LOG.warn("failed to parse ws frame as JSON: {}", e.getMessage());
            return;
        }
        // Handshake path
        if (!handshakeDone.get()) {
            if (handshakeDone.compareAndSet(false, true)) {
                Object type = data.get("type");
                Object event = data.get("event");
                if ("event".equals(type) && "connection.ack".equals(event)) {
                    serverReady = true;
                    LOG.info("connection.ack received");
                } else {
                    LOG.warn("unexpected first frame (expected connection.ack): type={} event={}", type, event);
                }
                startReceiverLoop(webSocket);
                connectFuture.complete(null);
                return;
            }
        }
        // Demux path
        routeIncomingFrame(data);
    }

    /** Start the receiver loop thread. Mirrors {@code _message_receiver_loop}. */
    private void startReceiverLoop(WebSocket webSocket) {
        running = true;
        receiverThread = Threads.startDaemon("ws-agent-receiver", () -> {
            // OkHttp delivers frames via the listener, so the "loop" is event-driven.
            // The lifecycle flag is checked in routeIncomingFrame.
            LOG.debug("receiver loop active");
            while (running && webSocket != null) {
                try {
                    Thread.sleep(Long.MAX_VALUE);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            LOG.debug("receiver task stopped");
        });
    }

    /**
     * Demultiplex an incoming frame.
     *
     * <p>Mirrors Python's {@code _message_receiver_loop} body:
     * <ol>
     *   <li>Server-push bypass — if {@code metadata[E2A_WIRE_SERVER_PUSH_KEY]} is truthy, dispatch to the handler</li>
     *   <li>Normalize request_id to {@code str}</li>
     *   <li>Cancelled-request-id drop — silently skip if in {@link #cancelledRequestIds}</li>
     *   <li>Route to the per-request queue if present, else debug-log</li>
     * </ol>
     */
    private void routeIncomingFrame(Map<String, Object> data) {
        if (!running) {
            return;
        }
        // Server-push bypass
        Object meta = data.get("metadata");
        if (meta instanceof Map<?, ?> m) {
            Object pushFlag = m.get(E2AConstants.E2A_WIRE_SERVER_PUSH_KEY);
            if (pushFlag != null && Boolean.TRUE.equals(pushFlag) || (pushFlag instanceof String s
                    && !s.isEmpty() && !"false".equalsIgnoreCase(s))) {
                Function<Map<String, Object>, CompletableFuture<Void>> handler = onServerPush;
                if (handler != null) {
                    async.submit((Callable<Void>) () -> {
                        handler.apply(data);
                        return null;
                    });
                } else {
                    LOG.warn("server-push frame received but no handler registered — discarding");
                }
                return;
            }
        }
        // Demux by request_id
        String rid = wireRequestIdKey(data.get("request_id"));
        synchronized (queueLock) {
            if (cancelledRequestIds.contains(rid)) {
                LOG.debug("dropping straggler frame for cancelled request_id={}", rid);
                return;
            }
            LinkedBlockingQueue<Map<String, Object>> q = messageQueues.get(rid);
            if (q != null) {
                try {
                    q.put(data);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    LOG.warn("interrupted while enqueuing frame for request_id={}", rid);
                }
            } else {
                LOG.debug("no target queue for request_id={}", rid);
            }
        }
    }

    @Override
    public CompletableFuture<Void> disconnect() {
        return CompletableFuture.runAsync(() -> {
            running = false;
            if (receiverThread != null) {
                receiverThread.interrupt();
                try {
                    receiverThread.join(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                receiverThread = null;
            }
            synchronized (queueLock) {
                messageQueues.clear();
            }
            if (ws == null) {
                return;
            }
            try {
                boolean closed = ws.close(1000, "client disconnect");
                if (!closed) {
                    LOG.warn("ws.close() returned false");
                }
            } catch (Exception e) {
                LOG.warn("ws.close() failed: {}", e.getMessage());
            } finally {
                ws = null;
                uri = null;
            }
            LOG.info("disconnected from AgentServer");
        }, async);
    }

    /**
     * Mark the current WebSocket as dead so the next {@code sendRequest} /
     * {@code sendRequestStream} triggers a lazy reconnect. Mirrors Python's
     * {@code _stop_receiver_after_fatal_error}.
     */
    private void markConnectionDead(Throwable cause) {
        WebSocket old = this.ws;
        this.ws = null;
        this.serverReady = false;
        this.running = false;
        if (old != null) {
            try {
                old.close(1011, cause == null ? "connection dead" : cause.getMessage());
            } catch (Exception ignored) {
                // Best-effort close; the OkHttp listener will already have run onClosed.
            }
        }
        // Wake up any in-flight sendRequest queue.take() callers so they
        // fail fast (instead of timing out at UNARY_REQUEST_TIMEOUT_SECONDS).
        synchronized (queueLock) {
            for (Map.Entry<String, LinkedBlockingQueue<Map<String, Object>>> e : messageQueues.entrySet()) {
                LinkedBlockingQueue<Map<String, Object>> q = e.getValue();
                try {
                    q.put(java.util.Map.of(
                            "error", "AgentServer WebSocket connection closed",
                            "request_id", e.getKey()));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /**
     * Lazy reconnect: invoked before every {@code sendRequest} /
     * {@code sendRequestStream}. If the current WebSocket is null or not
     * running, acquire {@code reconnectLock} and call {@link #connectWithRetry}
     * with the last-known URI.
     *
     * <p>Mirrors Python's {@code _ensure_connected_for_request}. Lazy
     * reconnect (no permanent retry loop) trades a small first-call
     * latency after a drop for a simpler state machine.
     */
    private void ensureConnectedForRequest() {
        if (ws != null && running) {
            return;
        }
        String currentUri = this.uri;
        if (currentUri == null || currentUri.isEmpty()) {
            throw new SwarmException("未连接 AgentServer，请先调用 connect(uri)");
        }
        reconnectLock.lock();
        try {
            // Double-check after lock: another caller may have reconnected first.
            if (ws != null && running) {
                return;
            }
            LOG.info("[WebSocketAgentServerClient] WebSocket 已断开，准备按需重连: {}",
                    currentUri);
            connectWithRetry(currentUri);
        } finally {
            reconnectLock.unlock();
        }
    }

    /**
     * Connect with exponential backoff + TCP pre-probe. Mirrors Python's
     * {@code _connect_with_retry}.
     *
     * <p>Backoff starts at {@link #RECONNECT_BASE_BACKOFF_SECONDS} and doubles
     * up to {@link #RECONNECT_MAX_BACKOFF_SECONDS}. Each iteration first
     * probes the TCP port so we don't waste a WS handshake when the server
     * isn't listening yet.
     */
    private void connectWithRetry(String targetUri) {
        int port = extractPort(targetUri);
        double backoff = RECONNECT_BASE_BACKOFF_SECONDS;
        for (int attempt = 1; attempt <= RECONNECT_MAX_ATTEMPTS; attempt++) {
            if (!tcpPortReady(port, RECONNECT_TCP_PROBE_TIMEOUT_MS)) {
                if (attempt >= RECONNECT_MAX_ATTEMPTS) {
                    throw new SwarmException("AgentServer port " + port
                            + " not listening after " + attempt + " tries");
                }
                LOG.info("[App] AgentServer port {} not listening yet ({}/{}), retry in {}s...",
                        port, attempt, RECONNECT_MAX_ATTEMPTS, backoff);
                sleepUninterruptibly((long) (backoff * 1000));
                backoff = Math.min(backoff * 2, RECONNECT_MAX_BACKOFF_SECONDS);
                continue;
            }
            try {
                connectNoRetry(targetUri).join();
                LOG.info("[App] reconnected to AgentServer: {}", targetUri);
                return;
            } catch (Exception exc) {
                if (attempt >= RECONNECT_MAX_ATTEMPTS) {
                    throw new SwarmException("connect AgentServer failed after "
                            + attempt + " tries: " + exc.getMessage(), exc);
                }
                LOG.warn("[App] connect AgentServer failed ({}/{}): {}  retry in {}s...",
                        attempt, RECONNECT_MAX_ATTEMPTS, exc.getMessage(), backoff);
                sleepUninterruptibly((long) (backoff * 1000));
                backoff = Math.min(backoff * 2, RECONNECT_MAX_BACKOFF_SECONDS);
            }
        }
    }

    /**
     * Best-effort TCP probe: opens a {@link java.net.Socket} to {@code host:port}
     * and closes it. Returns true if the connection succeeds within
     * {@code timeoutMs}.
     */
    private static boolean tcpPortReady(int port, int timeoutMs) {
        if (port <= 0) {
            return true;
        }
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Extract the TCP port from a {@code ws://} or {@code wss://} URI. Returns
     * 0 if the URI is malformed (so {@link #tcpPortReady} short-circuits to
     * true and lets the WS handshake report the real error).
     */
    private static int extractPort(String uri) {
        try {
            java.net.URI parsed = java.net.URI.create(uri);
            int p = parsed.getPort();
            if (p > 0) {
                return p;
            }
            return "wss".equalsIgnoreCase(parsed.getScheme()) ? 443 : 80;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Thread.sleep that ignores {@link InterruptedException} (re-interrupts
     * afterwards). Mirrors the {@code await asyncio.sleep(backoff)} resilience
     * in Python {@code _connect_with_retry}.
     */
    private static void sleepUninterruptibly(long millis) {
        boolean interrupted = false;
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            interrupted = true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Kept for backwards compatibility (the old helper threw if the socket
     * was disconnected). The lazy-reconnect path now goes through
     * {@link #ensureConnectedForRequest} which reconnects on demand.
     */
    private void ensureConnected() {
        if (ws == null) {
            throw new SwarmException("未连接 AgentServer，请先调用 connect(uri)");
        }
    }

    @Override
    public CompletableFuture<AgentResponse> sendRequest(E2AEnvelope envelope) {
        return CompletableFuture.supplyAsync(() -> {
            // Lazy reconnect: if the WS is dead (e.g. AgentServer restarted),
            // transparently reconnect before sending. Mirrors Python's
            // _ensure_connected_for_request.
            ensureConnectedForRequest();
            envelope.setStream(false);
            String rid = wireRequestIdKey(envelope.getRequestId());
            LOG.info("[E2A][out][nostream] request_id={}", rid);
            if (LOG.isDebugEnabled()) {
                LOG.debug("[E2A][out][nostream] payload={}", toLogJson(envelope.toDict()));
            }
            // Duplicate-in-flight guard
            synchronized (queueLock) {
                if (messageQueues.containsKey(rid)) {
                    throw new SwarmException("duplicate in-flight unary request_id=" + rid
                            + " — refusing to register a second queue");
                }
            }
            LinkedBlockingQueue<Map<String, Object>> queue = new LinkedBlockingQueue<>();
            synchronized (queueLock) {
                messageQueues.put(rid, queue);
            }
            try {
                String payload = Json.stringify(envelope.toDict());
                synchronized (sendLock) {
                    boolean ok = ws.send(payload);
                    if (!ok) {
                        throw new SwarmException("ws.send() returned false for request_id=" + rid);
                    }
                }
                Map<String, Object> data;
                try {
                    data = queue.poll((long) (UNARY_REQUEST_TIMEOUT_SECONDS * 1000), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new SwarmException("unary request interrupted: request_id=" + rid, e);
                }
                if (data == null) {
                    throw new SwarmException("AgentServer 非流式请求超时 (request_id=" + rid + ", timeout="
                            + UNARY_REQUEST_TIMEOUT_SECONDS + "s)");
                }
                return WireCodec.parseAgentServerWireUnary(data);
            } finally {
                drainAndRemoveQueue(rid);
            }
        }, async);
    }

    @Override
    public Stream<AgentResponseChunk> sendRequestStream(E2AEnvelope envelope) {
        // Lazy reconnect: if the WS is dead, reconnect before sending.
        ensureConnectedForRequest();
        envelope.setStream(true);
        String rid = wireRequestIdKey(envelope.getRequestId());
        LOG.info("[E2A][out][stream] request_id={}", rid);
        if (LOG.isDebugEnabled()) {
            LOG.debug("[E2A][out][stream] payload={}", toLogJson(envelope.toDict()));
        }
        // Duplicate-in-flight guard
        synchronized (queueLock) {
            if (messageQueues.containsKey(rid)) {
                throw new SwarmException("duplicate in-flight stream request_id=" + rid
                        + " — refusing to register a second queue");
            }
        }
        LinkedBlockingQueue<Map<String, Object>> queue = new LinkedBlockingQueue<>();
        synchronized (queueLock) {
            messageQueues.put(rid, queue);
        }
        String payload;
        try {
            payload = Json.stringify(envelope.toDict());
        } catch (Exception e) {
            drainAndRemoveQueue(rid);
            throw new SwarmException("failed to serialize envelope for stream request_id=" + rid, e);
        }
        synchronized (sendLock) {
            boolean ok = ws.send(payload);
            if (!ok) {
                drainAndRemoveQueue(rid);
                throw new SwarmException("ws.send() returned false for stream request_id=" + rid);
            }
        }
        // Build a Spliterator that pulls from the queue with trailing grace
        SpliteratorImpl spliterator = new SpliteratorImpl(queue, rid);
        return StreamSupport.stream(spliterator, false)
                .onClose(() -> drainAndRemoveQueue(rid));
    }

    /**
     * Spliterator that mirrors the Python {@code send_request_stream} async generator: pulls chunks until
     * {@code is_complete}, then polls with the trailing grace window before terminating.
     */
    private final class SpliteratorImpl implements java.util.Spliterator<AgentResponseChunk> {
        private final LinkedBlockingQueue<Map<String, Object>> queue;
        private final String rid;
        private int chunkCount = 0;
        private boolean sawComplete = false;
        private boolean done = false;

        SpliteratorImpl(LinkedBlockingQueue<Map<String, Object>> queue, String rid) {
            this.queue = queue;
            this.rid = rid;
        }

        @Override
        public boolean tryAdvance(Consumer<? super AgentResponseChunk> action) {
            if (done) {
                return false;
            }
            Map<String, Object> data;
            try {
                if (sawComplete) {
                    // Trailing-message grace
                    data = queue.poll((long) (STREAM_TRAILING_MESSAGE_GRACE_SECONDS * 1000),
                            TimeUnit.MILLISECONDS);
                    if (data == null) {
                        done = true;
                        drainAndRemoveQueue(rid);
                        LOG.info("[E2A][in][stream-end] request_id={} chunks={}", rid, chunkCount);
                        return false;
                    }
                } else {
                    data = queue.take();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOG.info("[E2A][in][stream-cancelled] request_id={} chunks={}", rid, chunkCount);
                done = true;
                drainAndRemoveQueue(rid);
                throw new SwarmException("stream interrupted: request_id=" + rid, e);
            }
            AgentResponseChunk chunk = WireCodec.parseAgentServerWireChunk(data);
            chunkCount++;
            action.accept(chunk);
            if (chunk.isComplete()) {
                sawComplete = true;
            }
            return true;
        }

        @Override
        public Spliterator<AgentResponseChunk> trySplit() {
            return null;
        }

        @Override
        public long estimateSize() {
            return Long.MAX_VALUE;
        }

        @Override
        public int characteristics() {
            return NONNULL | IMMUTABLE;
        }
    }

    /**
     * Drain and remove the queue for a request id, marking it cancelled for the hold window.
     *
     * <p>Mirrors Python's {@code _drain_and_remove_queue}:
     * <ol>
     *   <li>Add the request_id to {@link #cancelledRequestIds}</li>
     *   <li>Remove the queue from {@link #messageQueues}</li>
     *   <li>Drain leftover messages (non-blocking)</li>
     *   <li>Schedule deferred cleanup of the cancelled marker</li>
     * </ol>
     */
    private void drainAndRemoveQueue(String rid) {
        int drained;
        synchronized (queueLock) {
            cancelledRequestIds.add(rid);
            LinkedBlockingQueue<Map<String, Object>> q = messageQueues.remove(rid);
            if (q == null) {
                return;
            }
            drained = 0;
            while (q.poll() != null) {
                drained++;
            }
        }
        if (drained > 0) {
            LOG.debug("drained {} leftover frames for request_id={}", drained, rid);
        }
        // Schedule deferred cleanup of the cancelled marker
        async.submit((Callable<Void>) () -> {
            try {
                Thread.sleep((long) (CANCELLED_REQUEST_ID_HOLD_SECONDS * 1000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            synchronized (queueLock) {
                cancelledRequestIds.remove(rid);
            }
            LOG.debug("cleared cancelled marker for request_id={}", rid);
            return null;
        });
    }

    /** Normalize a request_id to {@code String} (empty string if null). */
    private static String wireRequestIdKey(Object requestId) {
        return requestId == null ? "" : String.valueOf(requestId);
    }

    /** Serialize any object to a log-friendly JSON string (mirrors Python's {@code _to_json}). */
    static String toLogJson(Object data) {
        try {
            return SensitiveDataFilter.sanitize(Json.MAPPER.writeValueAsString(data));
        } catch (Exception e) {
            return SensitiveDataFilter.sanitize(String.valueOf(data));
        }
    }

    /** Convert a {@code ws/wss} URI to a browser-style Origin ({@code https} for {@code wss}, else {@code http}). */
    static String buildWsOrigin(String uri) {
        if (uri == null) {
            return null;
        }
        String lower = uri.toLowerCase();
        String scheme;
        if (lower.startsWith("wss://")) {
            scheme = "https";
            lower = "https" + lower.substring(3);
        } else if (lower.startsWith("ws://")) {
            scheme = "http";
            lower = "http" + lower.substring(2);
        } else {
            return null;
        }
        int hostEnd = -1;
        for (int i = scheme.length() + 3; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (c == '/' || c == ':' || c == '?') {
                hostEnd = i;
                break;
            }
        }
        String host = hostEnd < 0 ? lower.substring(scheme.length() + 3) : lower.substring(scheme.length() + 3,
                hostEnd);
        if (host.isEmpty()) {
            return null;
        }
        return scheme + "://" + host;
    }

    @Override
    public void close() {
        disconnect().join();
        async.shutdownNow();
    }
}
