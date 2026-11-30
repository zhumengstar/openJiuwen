/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.tui;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;
import com.openjiuwen.swarm.gateway.routing.BaseWsChannel;
import com.openjiuwen.swarm.gateway.routing.RoutingKeys;
import com.openjiuwen.swarm.gateway.routing.SessionSharing.RoutingTarget;

/**
 * TUI (terminal UI) WebSocket channel.
 *
 * <p>Mirrors Python's {@code tui_channel.py}. The TUI channel does NOT listen on its own port —
 * {@code GatewayServer} is the /tui ws host. This channel only handles outbound delivery via the
 * 5-dimensional routing-key index maintained by {@link BaseWsChannel}.
 *
 * <p>Outbound contract: serialize {@link Message} to TUI wire frames
 * ({@code {"type":"event",...}} / {@code {"type":"res",...}}), then deliver by physical addressing
 * ({@code ws_id} via {@code wsById}) or logical routing-key lookup ({@code clientsByKey}).
 *
 * @since 0.2.5
 */
public class TuiChannel extends BaseWsChannel {

    private static final Logger LOG = LoggerFactory.getLogger(TuiChannel.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final String NAME = "tui";
    public static final String CHANNEL_ID = "tui";

    private volatile Object onMessageCallback;

    public TuiChannel() {
        this(null, null);
    }

    public TuiChannel(TuiChannelConfig config, RobotMessageRouter router) {
        super(config != null ? config : new TuiChannelConfig(),
                router != null ? router : new RobotMessageRouter());
        this.channelId = CHANNEL_ID;
        this.name = NAME;
    }

    /**
     * Set a callback to receive inbound messages (used by GatewayServer).
     *
     * @param callback the message callback
     */
    public void onMessage(Object callback) {
        this.onMessageCallback = callback;
    }

    @Override
    protected String extractWsUserId(Object ws) {
        return getWsAttribute(ws, "_gateway_user_id");
    }

    // ── Channel lifecycle ──────────────────────────────────

    @Override
    public CompletableFuture<Void> start() {
        running = true;
        LOG.info("[TuiChannel] ready (ws host is GatewayServer, outbound via 5-dim index)");
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> stop() {
        running = false;
        clientsByKey.clear();
        wsById.clear();
        idByWs.clear();
        shutdownAllWriters();
        LOG.info("[TuiChannel] stopped");
        return CompletableFuture.completedFuture(null);
    }

    // ── Outbound ───────────────────────────────────────────

    @Override
    public CompletableFuture<Void> send(Message msg, Object routingTargetObj) {
        RoutingTarget routingTarget = routingTargetObj instanceof RoutingTarget rt ? rt : null;

        // ── cron push to tui: scheduler sets empty session_id for tui.
        // If CHAT_FINAL + payload.cron, broadcast to all tui clients (like WebChannel).
        if (msg.getEventType() == EventType.CHAT_FINAL
                && msg.getPayload() != null
                && msg.getPayload().get("cron") instanceof Map<?, ?>) {
            Object frame = serializeFrame(msg, null, null);
            Set<Object> clients = new HashSet<>();
            for (List<Object> wsList : clientsByKey.values()) {
                for (Object w : wsList) {
                    if (!isClosed(w)) {
                        clients.add(w);
                    }
                }
            }
            for (Object w : clients) {
                enqueueSend(w, frame);
            }
            String runId = "";
            Object cronObj = msg.getPayload().get("cron");
            if (cronObj instanceof Map<?, ?> cronMap) {
                Object runIdVal = cronMap.get("run_id");
                runId = runIdVal != null ? String.valueOf(runIdVal) : "";
            }
            LOG.debug("[TuiChannel] cron push broadcast to {} client(s) id={} run_id={}",
                    clients.size(), msg.getId(), runId);
            return CompletableFuture.completedFuture(null);
        }

        Set<Object> wsSet = new HashSet<>();

        if (routingTarget != null) {
            // ── Priority: physical addressing by delivery.ws_id ──
            RoutingKeys.DeliveryTarget delivery = routingTarget.delivery;
            if (delivery != null) {
                String wsId = getWsIdFromDelivery(delivery);
                if (wsId != null && !wsId.isEmpty()) {
                    Object ws = wsById.get(wsId);
                    if (ws != null && !isClosed(ws)) {
                        wsSet.add(ws);
                    }
                }
            }

            // ── Fallback: 5-dim logical lookup via routing_keys ──
            if (wsSet.isEmpty() && routingTarget.routingKeys != null) {
                for (RoutingKeys.RoutingKey rk : routingTarget.routingKeys) {
                    List<Object> wsList = clientsByKey.get(rk);
                    if (wsList == null) continue;
                    for (Object w : wsList) {
                        if (!isClosed(w)) {
                            wsSet.add(w);
                        }
                    }
                }
            }

            if (!wsSet.isEmpty()) {
                Object frameData = serializeFrame(msg, routingTarget,
                        routingTarget.memberNames != null ? routingTarget.memberNames : null);
                for (Object w : wsSet) {
                    enqueueSend(w, frameData);
                }
                return CompletableFuture.completedFuture(null);
            }

            String deliveryWsId = delivery != null ? getWsIdFromDelivery(delivery) : "";
            int routingKeyCount = routingTarget.routingKeys != null ? routingTarget.routingKeys.size() : 0;
            LOG.debug("[TuiChannel] team routing miss: ws_id={} routing_keys={} — falling back to session_id={}",
                    deliveryWsId, routingKeyCount, msg.getSessionId());
        }

        // ── Non-team mode / team routing miss: fallback by session_id ──
        String sessionId = msg.getSessionId();
        if (sessionId == null || sessionId.isEmpty()) {
            LOG.warn("[TuiChannel] msg has no session_id and no routing_target, cannot route -- dropping id={}",
                    msg.getId());
            return CompletableFuture.completedFuture(null);
        }
        for (Map.Entry<RoutingKeys.RoutingKey, List<Object>> entry : clientsByKey.entrySet()) {
            if (sessionId.equals(entry.getKey().sessionId())) {
                for (Object w : entry.getValue()) {
                    if (!isClosed(w)) {
                        wsSet.add(w);
                    }
                }
            }
        }
        if (wsSet.isEmpty()) {
            LOG.debug("[TuiChannel] session_id={} has no connected ws, dropping msg id={}",
                    sessionId, msg.getId());
            return CompletableFuture.completedFuture(null);
        }

        Object frameData = serializeFrame(msg, routingTarget, null);
        for (Object w : wsSet) {
            enqueueSend(w, frameData);
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> send(Message msg) {
        return send(msg, null);
    }

    // ── BaseWsChannel abstract method ──────────────────────

    @Override
    protected Object serializeFrame(Message msg, RoutingTarget routingTarget, List<String> memberNames) {
        // res frame: {"type":"res","id":..,"ok":..,"payload":..,"error"?,"code"?}
        if ("res".equals(msg.getType())) {
            Map<String, Object> payload = msg.getPayload();
            Map<String, Object> resPayload;
            if (payload != null) {
                resPayload = new LinkedHashMap<>(payload);
            } else {
                resPayload = new LinkedHashMap<>();
            }
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("type", "res");
            frame.put("id", msg.getId() != null ? msg.getId() : "");
            frame.put("ok", msg.isOk());
            frame.put("payload", resPayload);
            if (!msg.isOk()) {
                Object errorText = resPayload.get("error");
                if (errorText instanceof String s && !s.isEmpty()) {
                    frame.put("error", s);
                }
                Object codeText = resPayload.get("code");
                if (codeText instanceof String s && !s.isEmpty()) {
                    frame.put("code", s);
                }
            }
            return toJson(frame);
        }

        // event frame: {"type":"event","event":event_name,"payload":..}
        String eventName = "chat.final";
        if (msg.getEventType() != null) {
            eventName = msg.getEventType().value();
        }
        Map<String, Object> payload = msg.getPayload();
        Map<String, Object> outPayload;
        if (payload != null) {
            outPayload = new LinkedHashMap<>(payload);
            outPayload.putIfAbsent("session_id", msg.getSessionId());
        } else {
            outPayload = new LinkedHashMap<>();
            outPayload.put("session_id", msg.getSessionId());
            outPayload.put("content", "");
        }
        // pass-through agent_ref (like WebChannel, for frontend member/window distinction)
        Object agentRef = msg.getAgentRef();
        if (agentRef != null) {
            if (agentRef instanceof Map<?, ?> ar) {
                outPayload.put("agent_ref", ar);
            } else {
                Map<String, Object> refMap = new LinkedHashMap<>();
                refMap.put("mode", getWsAttribute(agentRef, "mode"));
                refMap.put("id", getWsAttribute(agentRef, "id"));
                outPayload.put("agent_ref", refMap);
            }
        }
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "event");
        frame.put("event", eventName);
        frame.put("payload", outPayload);
        return toJson(frame);
    }

    // ── helpers ───────────────────────────────────────────

    private static String toJson(Map<String, Object> frame) {
        try {
            return JSON.writeValueAsString(frame);
        } catch (Exception e) {
            LOG.error("[TuiChannel] failed to serialize frame", e);
            return "{}";
        }
    }

    /**
     * Extract a string attribute from a ws-like object via reflection.
     * In Python this is {@code getattr(ws, "_gateway_user_id", "")}.
     */
    @SuppressWarnings("unchecked")
    private static String getWsAttribute(Object ws, String fieldName) {
        if (ws == null) return "";
        try {
            // Try reflection on field
            java.lang.reflect.Field f = ws.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            Object val = f.get(ws);
            return val != null ? String.valueOf(val) : "";
        } catch (NoSuchFieldException e) {
            // fall through to map-style
        } catch (Exception e) {
            LOG.debug("[TuiChannel] failed to get ws attribute {}: {}", fieldName, e.getMessage());
        }
        // Try Map-style access (for ws objects that store attrs in a map)
        if (ws instanceof Map<?, ?> m) {
            Object val = m.get(fieldName);
            return val != null ? String.valueOf(val) : "";
        }
        return "";
    }

    // ── config ────────────────────────────────────────────

    /**
     * TuiChannel config (placeholder — ws host is GatewayServer).
     */
    public static class TuiChannelConfig {
        public boolean enabled = true;
    }
}
