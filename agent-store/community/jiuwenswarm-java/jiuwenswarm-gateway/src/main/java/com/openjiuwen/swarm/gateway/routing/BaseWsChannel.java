/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.routing;

import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.gateway.channel_manager.BaseWebChannel;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;
import com.openjiuwen.swarm.gateway.routing.RoutingKeys.DeliveryTarget;
import com.openjiuwen.swarm.gateway.routing.RoutingKeys.RoutingKey;
import com.openjiuwen.swarm.gateway.routing.SessionSharing.RoutingTarget;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared base class for WebSocket-based channels.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.gateway.routing.base_ws_channel.BaseWsChannel(BaseWebChannel)}.
 *
 * <p>Provides:
 * <ul>
 *   <li>{@code _clients_by_key} — 5-dim {@link RoutingKey} → list of ws sessions (logical routing)</li>
 *   <li>{@code _ws_by_id} / {@code _id_by_ws} — physical addressing layer (ws_id ↔ ws)</li>
 *   <li>per-ws outbound queue + resident writer thread — decouples dispatch loop from ws.send slow IO</li>
 *   <li>{@code register_ws} / {@code unregister_ws} / {@code send} default implementations</li>
 * </ul>
 *
 * <p>Subclasses ({@code WebChannel}, {@code TuiChannel}) must override {@link #serializeFrame} to
 * convert a {@link Message} into an outbound frame (Map or String/bytes).
 *
 * @since 0.2.5
 */
public abstract class BaseWsChannel extends BaseWebChannel {

    private static final Logger LOG = LoggerFactory.getLogger(BaseWsChannel.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Subclass should override; used in log messages and broadcast fallback check. */
    protected String channelId = "";

    // ── Routing tables ──────────────────────────────────────────

    /** 5-dim RoutingKey → list of ws sessions (logical routing). */
    protected final Map<RoutingKey, List<Object>> clientsByKey = new ConcurrentHashMap<>();

    /** ws_id → ws (physical addressing). */
    protected final Map<String, Object> wsById = new ConcurrentHashMap<>();

    /** System.identityHashCode(ws) → ws_id (reverse lookup). */
    protected final Map<Integer, String> idByWs = new ConcurrentHashMap<>();

    /** ws_id → ws_id string (for ws objects that already carry their own id attribute). */
    protected final Map<Object, String> wsIdByWsObject = new ConcurrentHashMap<>();

    protected final ReentrantLock lock = new ReentrantLock();

    // ── Per-ws outbound queue + writer thread ────────────────────

    /** ws_id → outbound queue (frames to send). */
    protected final Map<String, LinkedBlockingQueue<Object>> sendQueues = new ConcurrentHashMap<>();

    /** ws_id → writer thread. */
    protected final Map<String, Thread> writers = new ConcurrentHashMap<>();

    protected final ReentrantLock outboundLock = new ReentrantLock();

    // ── Channel connection event reporting ──────────────────────

    /** Connection event reporter callback (injected by ChannelManager). */
    protected volatile Object channelEventReporter;

    /**
     * @param config channel config (opaque)
     * @param router message router
     * @since 0.2.5
     */
    protected BaseWsChannel(Object config, RobotMessageRouter router) {
        super(config, router);
    }

    // ── Channel connection events ────────────────────────────────

    /**
     * Inject a connection event reporter callback (called by ChannelManager).
     *
     * <p>Signature: {@code (eventType: String, channelType: String, userId: String) -> void}
     *
     * @param reporter the reporter
     * @since 0.2.5
     */
    public void setChannelEventReporter(Object reporter) {
        this.channelEventReporter = reporter;
    }

    /**
     * Report a connection-established event.
     *
     * @param ws the websocket session
     * @since 0.2.5
     */
    public void reportConnect(Object ws) {
        if (channelEventReporter == null) {
            return;
        }
        String userId = extractWsUserId(ws);
        invokeReporter("connected", channelId, userId);
    }

    /**
     * Report a connection-disconnected event.
     *
     * @param ws the websocket session
     * @since 0.2.5
     */
    public void reportDisconnect(Object ws) {
        if (channelEventReporter == null) {
            return;
        }
        String userId = extractWsUserId(ws);
        invokeReporter("disconnected", channelId, userId);
    }

    @SuppressWarnings("unchecked")
    private void invokeReporter(String eventType, String channelType, String userId) {
        try {
            // Duck-typing: reporter may be a TriConsumer<String, String, String> or a
            // java.util.function.BiConsumer<Map, Map> or a reflective callable.
            Method m = channelEventReporter.getClass().getMethod("accept",
                    Object.class, Object.class, Object.class);
            m.invoke(channelEventReporter, eventType, channelType, userId);
        } catch (NoSuchMethodException e) {
            try {
                Method m = channelEventReporter.getClass().getMethod("apply",
                        Object.class, Object.class, Object.class);
                m.invoke(channelEventReporter, eventType, channelType, userId);
            } catch (Exception ignored) {
                // Best-effort: try any 3-arg method
                for (Method mth : channelEventReporter.getClass().getMethods()) {
                    if (mth.getParameterCount() == 3
                            && mth.getParameterTypes()[0] == String.class
                            && mth.getParameterTypes()[1] == String.class
                            && mth.getParameterTypes()[2] == String.class) {
                        try {
                            mth.invoke(channelEventReporter, eventType, channelType, userId);
                            return;
                        } catch (Exception ignored2) {
                            // continue
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Best-effort reporting; failures must not break connection handling.
        }
    }

    /**
     * Extract user_id from a ws object. Subclasses override.
     *
     * @param ws the websocket session
     * @return user_id (empty string by default)
     * @since 0.2.5
     */
    protected String extractWsUserId(Object ws) {
        return "";
    }

    // ── ws pool management ──────────────────────────────────────

    /**
     * Register a ws → RoutingKey mapping at handshake time, and generate a ws_id.
     *
     * <p>Default {@code evictPrevious=false}: a ws can be in multiple session_id buckets
     * (multi-session coexistence, Web multi-tab semantics). Delivery precision is guaranteed
     * by {@code send}'s {@code delivery.ws_id} physical addressing, not by eviction.
     *
     * <p>{@code evictPrevious=true}: before registering, remove the ws from all old RoutingKey
     * entries (explicit window-level switch, e.g. {@code \\new_session} command, ACP single-user
     * channel). ws_id mapping is unaffected — physical addressing still hits after reconnect.
     *
     * @param ws         the websocket session
     * @param routingKey 5-dim routing key
     * @param evictPrevious whether to evict the ws from old routing key entries
     * @since 0.2.5
     */
    public void registerWs(Object ws, RoutingKey routingKey, boolean evictPrevious) {
        lock.lock();
        try {
            int wsKey = System.identityHashCode(ws);
            String wsId = idByWs.get(wsKey);
            boolean isNew = (wsId == null);
            if (isNew) {
                wsId = UUID.randomUUID().toString().replace("-", "");
                final String finalWsId = wsId;
                wsById.put(finalWsId, ws);
                idByWs.put(wsKey, finalWsId);
                wsIdByWsObject.put(ws, finalWsId);
                // New ws: create outbound queue + start writer thread
                LinkedBlockingQueue<Object> q = new LinkedBlockingQueue<>();
                sendQueues.put(finalWsId, q);
                Thread writer = Thread.ofVirtual()
                        .name("ws-writer-" + finalWsId)
                        .start(() -> writerLoop(ws, finalWsId));
                writers.put(finalWsId, writer);
            }
            if (evictPrevious) {
                for (var entry : new ArrayList<>(clientsByKey.entrySet())) {
                    RoutingKey rk = entry.getKey();
                    List<Object> wsList = entry.getValue();
                    if (wsList.remove(ws) && wsList.isEmpty()) {
                        clientsByKey.remove(rk);
                    }
                }
            }
            clientsByKey.computeIfAbsent(routingKey, k -> Collections.synchronizedList(new ArrayList<>()))
                    .add(ws);
        } finally {
            lock.unlock();
        }
        LOG.info("[{}] ws registered: user_id={} session_id={} agent_ref={} ws_id={} evict={}",
                channelId,
                routingKey.userId(),
                routingKey.sessionId(),
                routingKey.agentRef(),
                wsId(ws),
                evictPrevious);
    }

    /**
     * Convenience: register without eviction (default).
     *
     * @param ws         the websocket session
     * @param routingKey 5-dim routing key
     * @since 0.2.5
     */
    public void registerWs(Object ws, RoutingKey routingKey) {
        registerWs(ws, routingKey, false);
    }

    /**
     * Unregister a ws on disconnect: scan _clients_by_key, remove dead ws, clean ws_id mapping.
     *
     * <p>Cleanup order (critical): flush remaining frames → then cancel writer + clear queue.
     * If writer is cancelled first, queued tail frames never get sent. When ws is already
     * disconnected, flush fails fast and exits without blocking.
     *
     * @param ws the websocket session
     * @return list of affected RoutingKeys (for subclass on_disconnect use)
     * @since 0.2.5
     */
    public List<RoutingKey> unregisterWs(Object ws) {
        List<RoutingKey> affected = new ArrayList<>();
        String wsId;
        lock.lock();
        try {
            for (var entry : new ArrayList<>(clientsByKey.entrySet())) {
                RoutingKey rk = entry.getKey();
                List<Object> wsList = entry.getValue();
                if (wsList.remove(ws)) {
                    affected.add(rk);
                    if (wsList.isEmpty()) {
                        clientsByKey.remove(rk);
                    }
                }
            }
            int wsKey = System.identityHashCode(ws);
            wsId = idByWs.remove(wsKey);
            if (wsId != null) {
                wsById.remove(wsId);
            }
            wsIdByWsObject.remove(ws);
        } finally {
            lock.unlock();
        }
        // Flush + cleanup writer outside the lock (flush takes time, avoid long lock hold)
        if (wsId != null) {
            drainAndCleanupWriter(ws, wsId);
        }
        if (!affected.isEmpty()) {
            LOG.info("[{}] ws unregistered: removed from {} routing keys ws_id={}",
                    channelId, affected.size(), wsId);
        }
        return affected;
    }

    // ── Outbound ────────────────────────────────────────────────

    /**
     * Subclass hook to control whether broadcast fallback is enabled.
     *
     * @return {@code false} by default
     * @since 0.2.5
     */
    protected boolean broadcastFallbackEnabled() {
        return false;
    }

    /**
     * Default ws send: look up ws list by routing_keys, write serialized frame.
     *
     * <p>V2: {@code send(msg, routingTarget)} — 2 args, RoutingTarget is self-contained with delivery.
     *
     * @param msg           outbound message
     * @param routingTarget routing target (nullable)
     * @return a future that completes when the frame is enqueued
     * @since 0.2.5
     */
    public java.util.concurrent.CompletableFuture<Void> sendWs(
            Message msg, RoutingTarget routingTarget) {
        if (routingTarget == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }

        List<RoutingKey> routingKeys = routingTarget.routingKeys;
        List<String> memberNames = new ArrayList<>(routingTarget.memberNames);

        Set<Object> wsSet = new LinkedHashSet<>();

        // ── Priority: physical addressing by delivery.ws_id (V2 §3.1) ──
        DeliveryTarget delivery = routingTarget.delivery;
        if (delivery != null) {
            String wsId = getWsIdFromDelivery(delivery);
            if (wsId != null && !wsId.isEmpty()) {
                Object ws = wsById.get(wsId);
                if (ws != null && !isClosed(ws)) {
                    wsSet.add(ws);
                }
            }
        }

        // ── Fallback: logical lookup by routing_keys 5-dim ──
        if (wsSet.isEmpty()) {
            for (RoutingKey rk : routingKeys) {
                List<Object> wsList = clientsByKey.get(rk);
                if (wsList != null) {
                    for (Object w : wsList) {
                        if (!isClosed(w)) {
                            wsSet.add(w);
                        }
                    }
                }
            }
        }

        if (wsSet.isEmpty() && broadcastFallbackEnabled()) {
            for (List<Object> wsList : clientsByKey.values()) {
                for (Object w : wsList) {
                    if (!isClosed(w)) {
                        wsSet.add(w);
                    }
                }
            }
        }

        if (wsSet.isEmpty()) {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }

        Object frame = serializeFrame(msg, routingTarget, memberNames);
        for (Object w : wsSet) {
            enqueueSend(w, frame);
        }
        return java.util.concurrent.CompletableFuture.completedFuture(null);
    }

    /**
     * V2 send entry: delegates to {@link #sendWs(Message, RoutingTarget)}.
     *
     * <p>Overrides {@link BaseWebChannel#send(Message, Object)} — the routingTarget is a
     * {@link RoutingTarget} instance.
     *
     * @param msg           outbound message
     * @param routingTarget routing target (a {@link RoutingTarget} or null)
     * @return a future that completes when the frame is enqueued
     * @since 0.2.5
     */
    @Override
    public java.util.concurrent.CompletableFuture<Void> send(Message msg, Object routingTarget) {
        if (routingTarget instanceof RoutingTarget rt) {
            return sendWs(msg, rt);
        }
        // Fall back to single-message send (no routing target)
        return send(msg);
    }

    // ── Per-ws writer: outbound backpressure isolation ───────────

    /**
     * Non-blocking enqueue of one frame to the ws's outbound queue.
     *
     * <p>{@code data} can be a Map (serialized once by the writer), String/bytes (sent as-is),
     * or {@code null} (sentinel). Silently dropped if ws is closed or queue is missing.
     *
     * @param ws   the websocket session
     * @param data the frame data
     * @since 0.2.5
     */
    protected void enqueueSend(Object ws, Object data) {
        if (isClosed(ws)) {
            return;
        }
        String wsId = wsId(ws);
        if (wsId == null) {
            return;
        }
        LinkedBlockingQueue<Object> q = sendQueues.get(wsId);
        if (q == null) {
            return;
        }
        if (!q.offer(data)) {
            LOG.warn("[{}] outbound queue full, dropping frame ws_id={}", channelId, wsId);
        }
    }

    /**
     * Resident writer thread: serially sends frames via ws.send, guaranteeing per-connection
     * frame order.
     *
     * <ul>
     *   <li>Blocking {@code take()} when no frames remain (queue empty); on disconnect,
     *       {@code unregisterWs} → {@code drainAndCleanupWriter} wakes it and flushes.</li>
     *   <li>{@code null} is the sentinel: dequeue → exit loop (used for cleanup).</li>
     *   <li>ws.send exception (connection dead): log and exit, don't consume remaining frames.</li>
     * </ul>
     *
     * @param ws   the websocket session
     * @param wsId the ws_id
     * @since 0.2.5
     */
    protected void writerLoop(Object ws, String wsId) {
        LinkedBlockingQueue<Object> q = sendQueues.get(wsId);
        if (q == null) {
            return;
        }
        while (true) {
            Object data;
            try {
                data = q.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (data == null) {
                // Cleanup sentinel
                return;
            }
            List<Object> frames = coalesce(data, q);
            if (isClosed(ws)) {
                LOG.debug("[{}] writer skip on closed ws ws_id={}", channelId, wsId);
                return;
            }
            for (Object frame : frames) {
                if (frame == null) {
                    return;
                }
                // dict/Map frame: serialize once at the exit point; str/bytes sent as-is.
                Object wire;
                if (frame instanceof Map<?, ?> map) {
                    try {
                        wire = MAPPER.writeValueAsString(map);
                    } catch (Exception e) {
                        LOG.warn("[{}] frame serialize failed, dropping ws_id={} err={}",
                                channelId, wsId, e.getMessage());
                        continue;
                    }
                } else {
                    wire = frame;
                }
                try {
                    sendToWs(ws, wire, 10.0);
                } catch (SendTimeoutException e) {
                    // Drop only this frame. Killing the writer leaves an unbounded queue
                    // with nobody draining it.
                    LOG.warn("[{}] ws.send timed out 10s, dropping frame ws_id={}",
                            channelId, wsId);
                    continue;
                } catch (Exception e) {
                    if (isClosed(ws)) {
                        LOG.debug("[{}] writer exit on closed ws ws_id={} err={}",
                                channelId, wsId, e.getMessage());
                    } else {
                        LOG.warn("[{}] writer ws.send error, exiting ws_id={} err={}",
                                channelId, wsId, e.getMessage());
                    }
                    return;
                }
            }
        }
    }

    /**
     * chunk coalescing extension point. Default: keep single-frame send.
     *
     * <p>Subclasses can continue dequeuing from the queue head and merge, but must return an
     * ordered frame list containing the {@code firstFrame} semantics, and must not reorder
     * across control frames.
     *
     * @param firstFrame the first frame dequeued
     * @param queue      the outbound queue (for peeking more frames)
     * @return list of frames to send
     * @since 0.2.5
     */
    protected List<Object> coalesce(Object firstFrame, LinkedBlockingQueue<Object> queue) {
        return List.of(firstFrame);
    }

    /**
     * Send a wire frame to the ws with a timeout. Subclasses may override to use
     * their specific ws send API.
     *
     * @param ws     the websocket session
     * @param wire   the wire data (String or bytes)
     * @param timeoutSeconds send timeout
     * @throws SendTimeoutException if the send times out
     * @throws Exception if the send fails
     * @since 0.2.5
     */
    @SuppressWarnings("unchecked")
    protected void sendToWs(Object ws, Object wire, double timeoutSeconds) throws Exception {
        // Reflective: try ws.send(wire) returning a CompletableFuture or void
        try {
            Method m = ws.getClass().getMethod("send", Object.class);
            Object result = m.invoke(ws, wire);
            if (result instanceof java.util.concurrent.Future<?> f) {
                try {
                    f.get((long) (timeoutSeconds * 1000), TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException e) {
                    throw new SendTimeoutException();
                }
            }
            return;
        } catch (NoSuchMethodException e) {
            // Try send(String)
        }
        try {
            Method m = ws.getClass().getMethod("send", String.class);
            Object result = m.invoke(ws, wire);
            if (result instanceof java.util.concurrent.Future<?> f) {
                try {
                    f.get((long) (timeoutSeconds * 1000), TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException e) {
                    throw new SendTimeoutException();
                }
            }
        } catch (NoSuchMethodException e2) {
            LOG.warn("[{}] ws has no send method, cannot deliver frame", channelId);
        }
    }

    /**
     * Internal sentinel for ws send timeout.
     */
    protected static final class SendTimeoutException extends Exception {
    }

    /**
     * Cleanup: flush remaining frames → cancel writer → remove queue.
     *
     * <p>Order is critical: first offer {@code null} sentinel so the writer finishes sending
     * remaining frames before exiting; if ws is already dead, the writer's ws.send fails fast
     * and flush ends immediately. Then cancel as fallback + pop queue to prevent leak.
     *
     * @param ws   the websocket session
     * @param wsId the ws_id
     * @since 0.2.5
     */
    protected void drainAndCleanupWriter(Object ws, String wsId) {
        LinkedBlockingQueue<Object> q = sendQueues.get(wsId);
        Thread writer = writers.get(wsId);
        if (q != null && writer != null && writer.isAlive()) {
            q.offer(null); // sentinel: flush remaining frames then exit
            try {
                writer.join(5000); // give writer a 5s flush window
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (writer.isAlive()) {
                LOG.warn("[{}] writer flush timed out 5s, cancelling ws_id={}", channelId, wsId);
                writer.interrupt();
                try {
                    writer.join(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        if (writer != null && writer.isAlive()) {
            writer.interrupt();
        }
        writers.remove(wsId);
        sendQueues.remove(wsId);
    }

    /**
     * Batch cleanup of all writer threads + queues on channel stop, preventing leaks.
     *
     * <p>Normal disconnect goes through {@code unregisterWs} one-by-one; this is the fallback
     * for residual writers that didn't go through the normal disconnect path during {@code stop()}.
     *
     * @since 0.2.5
     */
    protected void shutdownAllWriters() {
        List<String> wsIds = new ArrayList<>(writers.keySet());
        if (wsIds.isEmpty()) {
            return;
        }
        for (String wsId : wsIds) {
            Thread writer = writers.get(wsId);
            if (writer != null && writer.isAlive()) {
                writer.interrupt();
            }
        }
        for (String wsId : wsIds) {
            Thread writer = writers.remove(wsId);
            if (writer != null && writer.isAlive()) {
                try {
                    writer.join(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            sendQueues.remove(wsId);
        }
        LOG.info("[{}] shutdown {} writers on channel stop", channelId, wsIds.size());
    }

    // ── Subclass override ───────────────────────────────────────

    /**
     * Convert a Message to an outbound frame. Subclasses must implement.
     *
     * <p>Returning a Map means the writer serializes it once before ws.send (avoids
     * pre-dumps + coalesce round-trip). Returning String/bytes sends as-is.
     *
     * @param msg           outbound message
     * @param routingTarget routing target (nullable)
     * @param memberNames   member names for @mention
     * @return the frame (Map, String, or bytes)
     * @since 0.2.5
     */
    protected abstract Object serializeFrame(
            Message msg, RoutingTarget routingTarget, List<String> memberNames);

    // ── Internal utilities ──────────────────────────────────────

    /**
     * Get the ws_id for a given ws object.
     *
     * @param ws the websocket session
     * @return ws_id or null
     * @since 0.2.5
     */
    protected String wsId(Object ws) {
        if (ws == null) {
            return null;
        }
        String wsId = wsIdByWsObject.get(ws);
        if (wsId != null) {
            return wsId;
        }
        return idByWs.get(System.identityHashCode(ws));
    }

    /**
     * Extract ws_id from a DeliveryTarget (duck-typing → instanceof).
     *
     * @param delivery the delivery target
     * @return ws_id or empty string
     * @since 0.2.5
     */
    protected String getWsIdFromDelivery(DeliveryTarget delivery) {
        if (delivery instanceof RoutingKeys.WebDeliveryTarget ws) {
            return ws.wsId();
        }
        if (delivery instanceof RoutingKeys.TuiDeliveryTarget tui) {
            return tui.wsId();
        }
        return "";
    }

    /**
     * Reflectively check if a ws object is closed.
     *
     * <p>Mirrors Python's {@code getattr(ws, "closed", False)}.
     *
     * @param ws the websocket session
     * @return true if the ws is closed
     * @since 0.2.5
     */
    protected boolean isClosed(Object ws) {
        if (ws == null) {
            return true;
        }
        // Try getClosed() / isClosed() / closed field
        try {
            Method m = ws.getClass().getMethod("isClosed");
            m.setAccessible(true);
            Object result = m.invoke(ws);
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            // try getClosed
        }
        try {
            Method m = ws.getClass().getMethod("getClosed");
            m.setAccessible(true);
            Object result = m.invoke(ws);
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            // try field access
        }
        try {
            java.lang.reflect.Field f = ws.getClass().getField("closed");
            Object result = f.get(ws);
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            return false;
        }
    }
}
