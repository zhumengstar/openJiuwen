/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.StatusCode;
import org.eclipse.jetty.websocket.server.WebSocketCreator;
import org.eclipse.jetty.websocket.server.ServerWebSocketContainer;
import org.eclipse.jetty.websocket.server.WebSocketUpgradeHandler;
import org.eclipse.jetty.websocket.server.ServerUpgradeRequest;
import org.eclipse.jetty.websocket.server.ServerUpgradeResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.gateway.channel_manager.BaseChannel;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;
import com.openjiuwen.swarm.gateway.lifecycle.ChannelLifecycleListener;
import com.openjiuwen.swarm.gateway.lifecycle.ChannelSessionContext;
import com.openjiuwen.swarm.gateway.lifecycle.ChannelSessionEvent;

/**
 * Multi-route WebSocket Gateway server.
 *
 * <p>Mirrors Python's {@code GatewayServer(BaseWebChannel)} in
 * {@code app_gateway.py}. Supports multiple paths (e.g. {@code /acp},
 * {@code /cli}), each with its own channel id and local handlers. Local handlers
 * process requests first; unhandled or unmatched methods are forwarded to MessageHandler.
 *
 * <p>Python's {@code websockets.serve} → Jetty 12 {@link ServerWebSocketContainer};
 * Python's per-connection coroutine → Jetty {@link Session.Listener}.
 *
 * @since 0.2.0
 */
public class GatewayServer extends BaseChannel {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayServer.class);

    {
        name = "gateway";
    }

    private final GatewayServerConfig config;
    private Server jettyServer;
    private Consumer<Message> onMessageCallback;

    private final Set<Session> clients = ConcurrentHashMap.newKeySet();
    private final Map<List<String>, Session> requestToClient = new ConcurrentHashMap<>();
    private final Map<List<String>, Session> sessionToClient = new ConcurrentHashMap<>();
    private final Map<List<String>, Session> pendingSessionClients = new ConcurrentHashMap<>();

    private final List<BiFunction<Session, CompletableFuture<Void>, CompletableFuture<Void>>> connectHooks = new CopyOnWriteArrayList<>();
    private final List<BiFunction<Session, Object, CompletableFuture<Void>>> disconnectHooks = new CopyOnWriteArrayList<>();
    private final List<ChannelLifecycleListener> lifecycleListeners = new CopyOnWriteArrayList<>();

    private static final java.util.regex.Pattern SAFE_USER_ID_RE =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_.@-]{1,128}$");

    public GatewayServer(GatewayServerConfig config, RobotMessageRouter router) {
        super(config, router);
        this.config = config;
        config.postInit();
    }

    public void onMessage(Consumer<Message> callback) {
        this.onMessageCallback = callback;
    }

    public void addLifecycleListener(ChannelLifecycleListener listener) {
        if (listener != null) lifecycleListeners.add(listener);
    }

    public void removeLifecycleListener(ChannelLifecycleListener listener) {
        lifecycleListeners.remove(listener);
    }

    @Override
    public CompletableFuture<Void> start() {
        if (running) {
            return CompletableFuture.completedFuture(null);
        }
        if (!config.isEnabled()) {
            LOG.info("[GatewayServer] disabled by config");
            return CompletableFuture.completedFuture(null);
        }

        jettyServer = new Server();
        HttpConfiguration httpConfig = new HttpConfiguration();
        ServerConnector connector = new ServerConnector(jettyServer, new HttpConnectionFactory(httpConfig));
        connector.setHost(config.getHost());
        connector.setPort(config.getPort());
        jettyServer.addConnector(connector);

        WebSocketUpgradeHandler wsHandler = WebSocketUpgradeHandler.from(jettyServer, container -> {
            container.setIdleTimeout(java.time.Duration.ofSeconds(600));
        });
        ServerWebSocketContainer container = wsHandler.getServerWebSocketContainer();

        for (String path : config.getRoutes().keySet()) {
            container.addMapping(path, new GatewayWsCreator());
        }
        jettyServer.setHandler(wsHandler);

        return CompletableFuture.runAsync(() -> {
            try {
                jettyServer.start();
                running = true;
                String paths = String.join(", ", config.getRoutes().keySet());
                LOG.info("[App] Gateway server started: ws://{}:{} [{}]",
                        config.getHost(), config.getPort(), paths);
            } catch (Exception e) {
                throw new RuntimeException("Failed to start GatewayServer: " + e.getMessage(), e);
            }
        });
    }

    @Override
    public CompletableFuture<Void> stop() {
        running = false;
        return CompletableFuture.runAsync(() -> {
            for (Session s : Set.copyOf(clients)) {
                try {
                    s.close(StatusCode.SHUTDOWN, "server shutdown", Callback.NOOP);
                } catch (Exception e) {
                    LOG.debug("GatewayServer close error during stop: {}", e.getMessage());
                }
            }
            clients.clear();
            requestToClient.clear();
            sessionToClient.clear();
            pendingSessionClients.clear();
            if (jettyServer != null) {
                try {
                    jettyServer.stop();
                } catch (Exception e) {
                    LOG.warn("GatewayServer Jetty stop failed: {}", e.getMessage());
                }
                jettyServer = null;
            }
            LOG.info("[App] Gateway server stopped");
        });
    }

    @Override
    public CompletableFuture<Void> send(Message msg) {
        String channelId = msg.getChannelId();
        String sessionId = msg.getSessionId();
        String msgId = msg.getId();

        Session ws = lookupClient(sessionToClient, channelId, sessionId, null);
        if (ws == null || !ws.isOpen()) {
            ws = lookupClient(requestToClient, channelId, msgId, null);
        }
        if (ws == null || !ws.isOpen()) {
            if (ws == null) {
                LOG.warn("[GatewayServer] message dropped: no WebSocket client found for channel_id={} session_id={} id={}",
                        channelId, sessionId, msgId);
            } else {
                LOG.warn("[GatewayServer] ws already closed, drop: channel_id={} id={}", channelId, msgId);
            }
            return CompletableFuture.completedFuture(null);
        }

        Map<String, Object> frame = buildFrame(msg);
        return sendFrameToWs(ws, frame);
    }

    // ── frame building ──────────────────────────────────

    private static Map<String, Object> buildFrame(Message msg) {
        if ("res".equals(msg.getType())) {
            Map<String, Object> payload = msg.getPayload();
            if (payload == null) {
                payload = new LinkedHashMap<>();
            }
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("type", "res");
            frame.put("id", msg.getId());
            frame.put("ok", msg.isOk());
            frame.put("payload", new LinkedHashMap<>(payload));
            if (!msg.isOk()) {
                Object err = payload.get("error");
                frame.put("error", err != null ? String.valueOf(err) : "request failed");
                Object code = payload.get("code");
                if (code instanceof String s && !s.strip().isEmpty()) {
                    frame.put("code", s.strip());
                }
            }
            return frame;
        }
        String eventName = "chat.final";
        if (msg.getEventType() != null) {
            eventName = msg.getEventType().value();
        }
        Map<String, Object> payload;
        if (msg.getPayload() instanceof Map) {
            payload = new LinkedHashMap<>(msg.getPayload());
            payload.putIfAbsent("session_id", msg.getSessionId());
        } else {
            payload = new LinkedHashMap<>();
            payload.put("session_id", msg.getSessionId());
        }
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "event");
        frame.put("event", eventName);
        frame.put("payload", payload);
        return frame;
    }

    private static CompletableFuture<Void> sendFrameToWs(Session ws, Map<String, Object> frame) {
        if (ws == null || !ws.isOpen()) {
            return CompletableFuture.completedFuture(null);
        }
        try {
            String json = Json.MAPPER.writeValueAsString(frame);
            ws.sendText(json, Callback.NOOP);
            return CompletableFuture.completedFuture(null);
        } catch (Exception e) {
            LOG.debug("[GatewayServer] send failed (client disconnected?): {}", e.getMessage());
            return CompletableFuture.completedFuture(null);
        }
    }

    // ── route resolution ────────────────────────────────

    private RouteConfig resolveRoute(String requestPath) {
        Map<String, RouteConfig> routes = config.getRoutes();
        String p = requestPath == null ? "" : requestPath.strip();
        if (p.isEmpty()) {
            return null;
        }
        if (routes.containsKey(p)) {
            return routes.get(p);
        }
        if (!p.equals("/") && p.endsWith("/") && routes.containsKey(p.substring(0, p.length() - 1))) {
            return routes.get(p.substring(0, p.length() - 1));
        }
        if (!p.endsWith("/") && routes.containsKey(p + "/")) {
            return routes.get(p + "/");
        }
        return null;
    }

    // ── client lookup (2↔3 tuple bidirectional fallback) ──

    private static List<String> clientRouteKey(String channelId, String scopedId, String agentRef) {
        String channel = channelId == null ? "" : channelId.strip();
        String scope = scopedId == null ? "" : scopedId.strip();
        if (channel.isEmpty() || scope.isEmpty()) {
            return null;
        }
        List<String> key = new ArrayList<>();
        key.add(channel);
        key.add(scope);
        if (agentRef != null && !agentRef.strip().isEmpty()) {
            key.add(agentRef.strip());
        }
        return key;
    }

    private static Session lookupClient(Map<List<String>, Session> table,
                                        String channelId, String scope, String agentRef) {
        List<String> key = clientRouteKey(channelId, scope, agentRef);
        if (key == null) {
            return null;
        }
        Session ws = table.get(key);
        if (ws != null) {
            return ws;
        }
        if (key.size() >= 3) {
            ws = table.get(List.of(key.get(0), key.get(1)));
            if (ws != null) {
                return ws;
            }
        }
        if (key.size() == 2) {
            for (Map.Entry<List<String>, Session> e : table.entrySet()) {
                List<String> k = e.getKey();
                if (k.size() == 3 && k.get(0).equals(key.get(0)) && k.get(1).equals(key.get(1))) {
                    return e.getValue();
                }
            }
        }
        return null;
    }

    // ── local handler registration ──────────────────────

    public void registerLocalHandler(String path, String method, RouteConfig.LocalHandler handler) {
        Map<String, RouteConfig> routes = config.getRoutes();
        RouteConfig route = routes.get(path);
        if (route == null) {
            route = new RouteConfig(path, path.replaceAll("^/+|/+$", ""));
            routes.put(path, route);
        }
        route.getLocalHandlers().put(method, handler);
    }

    /**
     * Send a response frame to a specific client.
     */
    public CompletableFuture<Void> sendResponse(Session ws, String reqId, boolean ok,
                                                  Map<String, Object> payload, String error, String code) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "res");
        frame.put("id", reqId);
        frame.put("ok", ok);
        frame.put("payload", payload != null ? payload : new LinkedHashMap<>());
        if (!ok) {
            frame.put("error", error != null ? error : "request failed");
            if (code != null) {
                frame.put("code", code);
            }
        }
        return sendFrameToWs(ws, frame);
    }

    // ── WebSocket creator + listener ────────────────────

    private class GatewayWsCreator implements WebSocketCreator {
        @Override
        public Object createWebSocket(ServerUpgradeRequest req, ServerUpgradeResponse resp,
                org.eclipse.jetty.util.Callback callback) {
            String path = req.getHttpURI() == null ? "" : req.getHttpURI().getPath();
            RouteConfig route = resolveRoute(path);
            if (route == null) {
                org.eclipse.jetty.server.Response.writeError(req, resp, callback, 1008,
                        "unsupported path: " + path);
                return null;
            }
            return new GatewayClientListener(req, route);
        }
    }

    /** Public because Jetty 12 resolves listener callbacks through MethodHandles. */
    public final class GatewayClientListener implements Session.Listener {
        private final RouteConfig route;
        private final String unverifiedUserId;
        private final Map<String, String> requestHeaders;
        private Session session;
        private ChannelSessionContext sessionContext;

        GatewayClientListener(ServerUpgradeRequest req, RouteConfig route) {
            this.route = route;
            this.unverifiedUserId = extractWsUserId(req);
            this.requestHeaders = copyHeaders(req);
        }

        private Map<String, String> copyHeaders(ServerUpgradeRequest req) {
            Map<String, String> result = new LinkedHashMap<>();
            req.getHeaders().forEach(field -> result.put(field.getName(), field.getValue()));
            return result;
        }

        private String extractWsUserId(ServerUpgradeRequest req) {
            String raw = req.getHeaders().get("X-User-Id");
            if (raw == null) {
                raw = req.getHeaders().get("x-user-id");
            }
            if (raw != null) {
                String text = raw.strip();
                if (!text.isEmpty() && SAFE_USER_ID_RE.matcher(text).matches()) {
                    return text;
                }
            }
            String rawPath = req.getHttpURI() == null ? "" : req.getHttpURI().toString();
            if (!rawPath.isEmpty()) {
                try {
                    URI uri = URI.create(rawPath);
                    String query = uri.getQuery();
                    if (query != null) {
                        for (String pair : query.split("&")) {
                            String[] kv = pair.split("=", 2);
                            if ("user_id".equals(kv[0]) && kv.length > 1) {
                                String candidate = kv[1].strip();
                                if (!candidate.isEmpty() && SAFE_USER_ID_RE.matcher(candidate).matches()) {
                                    return candidate;
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            return null;
        }

        @Override
        public void onWebSocketOpen(Session session) {
            this.session = session;
            clients.add(session);
            InetSocketAddress remote = null;
            if (session.getRemoteSocketAddress() instanceof InetSocketAddress isa) {
                remote = isa;
            }
            String remoteAddress = remote == null ? "" : remote.toString();
            sessionContext = new ChannelSessionContext(route.getChannelId(), route.getPath(), remoteAddress,
                    requestHeaders, unverifiedUserId,
                    (code, reason) -> session.close(code, reason, Callback.NOOP));
            LOG.info("[Gateway] WS handshake X-User-Id: user_id={} channel={} path={}",
                    unverifiedUserId, route.getChannelId(), route.getPath());

            try {
                notifyLifecycle(ChannelSessionEvent.CONNECTED, sessionContext).join();
            } catch (RuntimeException error) {
                LOG.warn("[Gateway] connection rejected: channel={} reason={}",
                        route.getChannelId(), rootMessage(error));
                session.close(StatusCode.POLICY_VIOLATION, "authentication failed", Callback.NOOP);
                clients.remove(session);
                return;
            }
            if (!session.isOpen()) {
                clients.remove(session);
                return;
            }

            for (BiFunction<Session, CompletableFuture<Void>, CompletableFuture<Void>> hook : connectHooks) {
                try {
                    hook.apply(session, new CompletableFuture<>()).join();
                } catch (Exception e) {
                    LOG.warn("[Gateway] on_connect hook error: {}", e.getMessage());
                }
            }

            // Send connection.ack
            Map<String, Object> ack = new LinkedHashMap<>();
            ack.put("type", "event");
            ack.put("event", "connection.ack");
            Map<String, Object> ackPayload = new LinkedHashMap<>();
            ackPayload.put("protocol_version", "1.0");
            ackPayload.put("transport", route.getChannelId());
            ack.put("payload", ackPayload);
            try {
                session.sendText(Json.MAPPER.writeValueAsString(ack), Callback.NOOP);
            } catch (Exception e) {
                clients.remove(session);
                return;
            }
            session.demand();
        }

        @Override
        public void onWebSocketText(String message) {
            try {
                handleRawMessage(session, message, route,
                        sessionContext == null ? "" : sessionContext.userId());
            } catch (Exception e) {
                LOG.error("[Gateway] handle message error: {}", e.getMessage());
            } finally {
                if (session.isOpen()) {
                    session.demand();
                }
            }
        }

        @Override
        public void onWebSocketClose(int statusCode, String reason) {
            clients.remove(session);
            cleanupStaleEntries(session);
            if (route.getDisconnectHandler() != null) {
                route.getDisconnectHandler().apply(session, List.of(), List.of())
                        .exceptionally(e -> {
                            LOG.warn("[Gateway] disconnect handler failed: {}", e.getMessage());
                            return null;
                        });
            } else if (route.getCleanupHandler() != null) {
                try {
                    route.getCleanupHandler().run();
                } catch (Exception e) {
                    LOG.warn("[Gateway] cleanup handler failed: {}", e.getMessage());
                }
            }
            for (BiFunction<Session, Object, CompletableFuture<Void>> hook : disconnectHooks) {
                try {
                    hook.apply(session, null);
                } catch (Exception e) {
                    LOG.warn("[Gateway] on_disconnect hook error: {}", e.getMessage());
                }
            }
            if (sessionContext != null) {
                notifyLifecycle(ChannelSessionEvent.DISCONNECTED, sessionContext)
                        .exceptionally(error -> {
                            LOG.warn("[Gateway] lifecycle disconnect handler failed: {}", rootMessage(error));
                            return null;
                        });
            }
        }

        @Override
        public void onWebSocketError(Throwable cause) {
            LOG.warn("[Gateway] WebSocket error: {}", cause.getMessage());
            clients.remove(session);
            cleanupStaleEntries(session);
        }

        private void cleanupStaleEntries(Session ws) {
            requestToClient.entrySet().removeIf(e -> e.getValue() == ws);
            sessionToClient.entrySet().removeIf(e -> e.getValue() == ws);
            pendingSessionClients.entrySet().removeIf(e -> e.getValue() == ws);
        }
    }

    // ── raw message handling ─────────────────────────────

    private void handleRawMessage(Session ws, String raw, RouteConfig route, String authenticatedUserId) {
        Map<String, Object> data;
        try {
            data = Json.MAPPER.readValue(raw, Json.MAP_TYPE);
        } catch (Exception e) {
            sendFrameToWs(ws, Map.of("type", "res", "id", "", "ok", false, "error", "invalid json"));
            return;
        }

        // Route-level inbound interceptor
        if (route.getInboundInterceptor() != null) {
            try {
                boolean handled = route.getInboundInterceptor().apply(ws, data).join();
                if (handled) {
                    return;
                }
            } catch (Exception e) {
                LOG.warn("[Gateway] inbound interceptor failed: {}", e.getMessage());
            }
        }

        if (!(data instanceof Map) || !"req".equals(data.get("type"))) {
            sendFrameToWs(ws, Map.of("type", "res", "id", "", "ok", false, "error", "invalid request"));
            return;
        }

        String reqId = strOrEmpty(data.get("id")).strip();
        String method = strOrEmpty(data.get("method")).strip();
        Map<String, Object> params = data.get("params") instanceof Map
                ? (Map<String, Object>) data.get("params") : new LinkedHashMap<>();
        if (reqId.isEmpty() || method.isEmpty()) {
            sendFrameToWs(ws, Map.of("type", "res", "id", reqId, "ok", false, "error", "invalid request"));
            return;
        }

        String explicitSessionId = strOrEmpty(params.get("session_id")).strip();
        String sessionId = !explicitSessionId.isEmpty() ? explicitSessionId : reqId;

        // 1. Local handler first
        RouteConfig.LocalHandler localHandler = route.getLocalHandlers().get(method);
        if (localHandler != null) {
            localHandler.apply(ws, reqId, params, sessionId)
                    .exceptionally(ex -> {
                        sendResponse(ws, reqId, false, null, ex.getMessage(), "INTERNAL_ERROR");
                        return null;
                    });
            return;
        }

        // 2. Forward methods
        if (route.getForwardMethods().contains(method) ||
            (route.getForwardNoLocalHandlerMethods().contains(method))) {
            // Find ReqMethod
            ReqMethod reqMethod = null;
            for (ReqMethod rm : ReqMethod.values()) {
                if (rm.value().equals(method)) {
                    reqMethod = rm;
                    break;
                }
            }
            if (reqMethod == null) {
                sendResponse(ws, reqId, false, null, "unknown method: " + method, "UNKNOWN_METHOD");
                return;
            }

            // Bind session
            List<String> sessionKey = clientRouteKey(route.getChannelId(), sessionId, null);
            if (sessionKey != null && !explicitSessionId.isEmpty()) {
                Session existing = sessionToClient.get(sessionKey);
                if (existing != null && existing != ws && existing.isOpen()) {
                    sendResponse(ws, reqId, false, null,
                            "Session " + sessionId + " is already active in another window. Close that window first.",
                            "SESSION_IN_USE");
                    return;
                }
            }
            List<String> requestKey = clientRouteKey(route.getChannelId(), reqId, null);
            if (requestKey != null) {
                requestToClient.put(requestKey, ws);
            }
            if (sessionKey != null && !explicitSessionId.isEmpty()) {
                sessionToClient.put(sessionKey, ws);
            }

            // Build and forward message
            Message msg = new Message();
            msg.setId(reqId);
            msg.setType("req");
            msg.setChannelId(route.getChannelId());
            msg.setSessionId(sessionId);
            msg.setUserId(authenticatedUserId);
            msg.setParams(params);
            msg.setReqMethod(reqMethod);
            msg.setOk(true);
            msg.setStream(false);

            if (onMessageCallback != null) {
                try {
                    onMessageCallback.accept(msg);
                } catch (Exception e) {
                    LOG.error("[Gateway] on_message callback failed: {}", e.getMessage());
                    sendResponse(ws, reqId, false, null, "internal error", "INTERNAL_ERROR");
                }
            }
            return;
        }

        // No handler and not forwardable
        sendResponse(ws, reqId, false, null, "unknown method: " + method, "UNKNOWN_METHOD");
    }

    // ── util ─────────────────────────────────────────────

    private static String strOrEmpty(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private CompletableFuture<Void> notifyLifecycle(ChannelSessionEvent event, ChannelSessionContext context) {
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (ChannelLifecycleListener listener : lifecycleListeners) {
            chain = chain.thenCompose(ignored -> {
                CompletableFuture<Void> result = listener.onEvent(event, context);
                return result == null ? CompletableFuture.completedFuture(null) : result;
            });
        }
        return chain;
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) current = current.getCause();
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }
}
