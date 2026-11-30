/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.web;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.SwarmException;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.Mode;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.common.security.WsOrigin;
import com.openjiuwen.swarm.common.project.ProjectDiffService;
import com.openjiuwen.swarm.common.project.ProjectStore;
import com.openjiuwen.swarm.common.session.SessionStore;
import com.openjiuwen.swarm.gateway.channel_manager.BaseChannel;
import com.openjiuwen.swarm.gateway.channel_manager.ChannelMetadata;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.handler.ResourceHandler;
import org.eclipse.jetty.server.handler.gzip.GzipHandler;
import org.eclipse.jetty.util.resource.ResourceFactory;
import org.eclipse.jetty.websocket.api.StatusCode;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.server.ServerUpgradeRequest;
import org.eclipse.jetty.websocket.server.ServerUpgradeResponse;
import org.eclipse.jetty.websocket.server.ServerWebSocketContainer;
import org.eclipse.jetty.websocket.server.WebSocketCreator;
import org.eclipse.jetty.websocket.server.WebSocketUpgradeHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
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

/**
 * Web frontend WebSocket channel.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.web.web_connect.WebChannel}. Python uses the
 * {@code websockets} library's {@code serve()}; Java uses Jetty 12's {@link Server} + {@link WebSocketUpgradeHandler}.
 *
 * <p>Core responsibilities (mirroring Python):
 * <ol>
 *   <li>Manage the WebSocket server lifecycle</li>
 *   <li>Parse the frame protocol ({@code req} / {@code res} / {@code event})</li>
 *   <li>Publish inbound messages to {@link RobotMessageRouter}</li>
 *   <li>Delegate method routing to handlers registered via {@link #registerMethod}</li>
 * </ol>
 *
 * @since 0.2.0
 */
public class WebChannel extends BaseChannel {
    /** Stable owner used by the loopback WebUI until an authenticated principal is bound. */
    public static final String LOCAL_USER_ID = "local-web";

    private static final Logger LOG = LoggerFactory.getLogger(WebChannel.class);

    {
        name = "web";
    }

    /** Event names whose payload should be passed through as-is (structured events). */
    private static final Set<String> STRUCTURED_EVENT_TYPES = Set.of(
            "connection.ack", "todo.updated", "chat.tool_call", "chat.tool_result", "chat.tool_update",
            "chat.processing_status", "chat.interrupt_result", "chat.evolution_status",
            "chat.error", "heartbeat.relay",
            "context.usage", "context.compressed", "chat.ask_user_question", "chat.subtask_update",
            "history.message",
            "chat.session_result", "chat.usage_metadata",
            "chat.usage_summary", "chat.file", "trace.updated");
    private static final Set<String> SESSION_OWNING_METHODS = Set.of(
            "chat.send", "chat.interrupt", "history.get",
            "designer.workspace.create", "designer.workspace.get", "designer.workspace.session.create",
            "designer.workspace.session.compose", "designer.graph.get", "designer.graph.list",
            "designer.graph.save", "designer.graph.patch", "designer.media.capabilities",
            "designer.run.start", "designer.run.get", "designer.run.pause", "designer.run.cancel");
    /**
     * Inbound text-frame limit. Must hold a {@code media.persist} request for a
     * maximum image: 10MB decoded (see {@code MediaAttachments}) inflates to
     * ~13.9MB as base64 plus the JSON envelope, so 16MB gives headroom.
     */
    static final int WEB_TEXT_MESSAGE_LIMIT = 16 * 1024 * 1024;

    private final WebChannelConfig webConfig;
    private Server jettyServer;
    private final Set<Session> clients = ConcurrentHashMap.newKeySet();
    private final Map<String, Session> requestClients = new ConcurrentHashMap<>();
    private final Map<String, Session> sessionClients = new ConcurrentHashMap<>();
    private volatile WebInboundDispatcher inboundDispatcher;
    private volatile GitWebSocketService gitWebSocketService;
    private ProjectStore httpProjects;
    private SessionStore httpSessions;
    private java.util.function.Supplier<com.openjiuwen.swarm.common.trajectory.TrajectorySettings>
            trajectorySettings;
    private final Map<String, MethodHandler> methodHandlers = new ConcurrentHashMap<>();
    private final List<BiFunction<Session, CompletableFuture<Void>, CompletableFuture<Void>>> connectHooks =
            new CopyOnWriteArrayList<>();

    /**
     * Functional interface for a registered req-method handler.
     *
     * <p>Mirrors Python's {@code MethodHandler = Callable[..., Awaitable[None]]} with the fixed signature
     * {@code (ws, req_id, params, session_id)}.
     */
    @FunctionalInterface
    public interface MethodHandler {
        CompletableFuture<Void> handle(Session ws, String reqId, Map<String, Object> params, String sessionId);
    }

    /**
     * @param config web channel config
     * @param router message router
     * @since 0.2.0
     */
    public WebChannel(WebChannelConfig config, RobotMessageRouter router) {
        super(config, router);
        this.webConfig = config;
    }

    /** @return the channel id (mirrors Python {@code channel_id} property). */
    public String getChannelId() {
        return name;
    }

    /** @return a snapshot of the currently connected clients. */
    public Set<Session> getClients() {
        return Set.copyOf(clients);
    }

    /**
     * Register a req-method handler (mirrors Python {@code register_method}).
     *
     * @param method  req method string (e.g. "chat.send")
     * @param handler handler invoked when an inbound {@code req} frame names this method
     * @since 0.2.0
     */
    public void registerMethod(String method, MethodHandler handler) {
        methodHandlers.put(method, handler);
    }

    /**
     * Register a connection hook (mirrors Python {@code on_connect}).
     *
     * @param hook receives the new session and a future to complete; the future is joined before message processing
     * @since 0.2.0
     */
    public void onConnect(BiFunction<Session, CompletableFuture<Void>, CompletableFuture<Void>> hook) {
        connectHooks.add(hook);
    }

    /** Register an explicit asynchronous upstream dispatcher. */
    public void onMessage(WebInboundDispatcher dispatcher) {
        this.inboundDispatcher = dispatcher;
    }

    /** Configure the isolated Git diff endpoint before this channel starts. */
    public void configureGitEndpoint(ProjectStore projectStore, SessionStore sessionStore,
            ProjectDiffService diffService) {
        if (running) {
            throw new IllegalStateException("Git endpoint must be configured before WebChannel.start()");
        }
        GitWebSocketService previous = gitWebSocketService;
        httpProjects = projectStore;
        httpSessions = sessionStore;
        gitWebSocketService = projectStore == null || sessionStore == null || diffService == null
                ? null : new GitWebSocketService(this, projectStore, sessionStore, diffService);
        if (previous != null) {
            previous.close();
        }
    }

    /**
     * Override the trajectory settings source used by the trajectory HTTP
     * routes; defaults to reading {@code trajectory_ui} from {@code config.yaml}.
     *
     * @param settingsSupplier settings supplier, set before start
     */
    public void configureTrajectorySettings(
            java.util.function.Supplier<com.openjiuwen.swarm.common.trajectory.TrajectorySettings>
                    settingsSupplier) {
        this.trajectorySettings = settingsSupplier;
    }

    /**
     * Legacy callback API. A successful callback owns the complete request, matching its historic behaviour.
     *
     * @deprecated use {@link #onMessage(WebInboundDispatcher)} so forwarded requests can still receive local ACKs
     */
    @Deprecated(since = "0.2.5")
    public void onMessage(Consumer<Message> callback) {
        this.inboundDispatcher = message -> {
            callback.accept(message);
            return CompletableFuture.completedFuture(WebInboundDisposition.HANDLED);
        };
    }

    // ── frame-sending API (public for registered handlers) ───────────────

    /**
     * Send a {@code res} frame to a specific client (mirrors Python {@code send_response}).
     *
     * @since 0.2.0
     */
    public CompletableFuture<Void> sendResponse(Session ws, String reqId, boolean ok,
            Map<String, Object> payload, String error, String code) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "res");
        frame.put("id", reqId);
        frame.put("ok", ok);
        frame.put("payload", payload == null ? Map.of() : payload);
        if (!ok) {
            frame.put("error", error == null ? "request failed" : error);
            if (code != null) {
                frame.put("code", code);
            }
        }
        return sendJson(ws, frame).whenComplete((ignored, failure) -> requestClients.remove(reqId, ws));
    }

    /**
     * Send an {@code event} frame to a specific client (mirrors Python {@code send_event}).
     *
     * @since 0.2.0
     */
    public CompletableFuture<Void> sendEvent(Session ws, String event, Map<String, Object> payload,
            Integer seq, String streamId) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "event");
        frame.put("event", event);
        frame.put("payload", payload);
        if (seq != null) {
            frame.put("seq", seq);
        }
        if (streamId != null) {
            frame.put("stream_id", streamId);
        }
        return sendJson(ws, frame);
    }

    /**
     * Broadcast an {@code event} frame to all connected clients (mirrors Python {@code broadcast_event}).
     *
     * @since 0.2.0
     */
    public CompletableFuture<Void> broadcastEvent(String event, Map<String, Object> payload,
            Integer seq, String streamId) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "event");
        frame.put("event", event);
        frame.put("payload", payload);
        if (seq != null) {
            frame.put("seq", seq);
        }
        if (streamId != null) {
            frame.put("stream_id", streamId);
        }
        return broadcast(frame);
    }

    // ── channel lifecycle ────────────────────────────────────────────────

    @Override
    public CompletableFuture<Void> start() {
        if (running) {
            LOG.warn("WebChannel already running");
            return CompletableFuture.completedFuture(null);
        }
        if (!webConfig.isEnabled()) {
            LOG.warn("WebChannel disabled (enabled=false)");
            return CompletableFuture.completedFuture(null);
        }

        jettyServer = new Server();
        HttpConfiguration httpConfig = new HttpConfiguration();
        ServerConnector connector = new ServerConnector(jettyServer, new HttpConnectionFactory(httpConfig));
        connector.setHost(webConfig.getHost());
        connector.setPort(webConfig.getPort());
        jettyServer.addConnector(connector);

        WebSocketUpgradeHandler wsHandler = WebSocketUpgradeHandler.from(jettyServer, container -> {
            container.setIdleTimeout(java.time.Duration.ofSeconds(600));
            // Jetty's 64KB default rejects media.persist uploads (a 10MB image is
            // ~13.9MB once base64-encoded), which closed the socket with 1009
            // before the request ever reached a handler.
            container.setMaxTextMessageSize(WEB_TEXT_MESSAGE_LIMIT);
        });
        ServerWebSocketContainer container = wsHandler.getServerWebSocketContainer();
        container.addMapping(webConfig.getPath(), new OriginCheckCreator(false));
        if (gitWebSocketService != null) {
            container.addMapping("/ws/git", new OriginCheckCreator(true));
        }

        // Optional static frontend serving: when a staticDir is configured,
        // non-WebSocket paths are served from that directory (packaged desktop
        // mode); without it, non-WS paths 404 as before (dev mode relies on
        // the Vite dev server instead).
        String staticDir = webConfig.getStaticDir();
        if (staticDir != null && !staticDir.isBlank()) {
            ResourceHandler staticHandler = new ResourceHandler();
            staticHandler.setBaseResource(
                    ResourceFactory.of(jettyServer).newResource(staticDir));
            staticHandler.setDirAllowed(false);
            staticHandler.setWelcomeFiles("index.html");
            staticHandler.setCacheControl("no-cache");
            Handler.Sequence sequence = new Handler.Sequence();
            sequence.addHandler(wsHandler);
            sequence.addHandler(new WebUiHttpHandler(httpProjects, httpSessions,
                    trajectorySettings));
            sequence.addHandler(staticHandler);
            jettyServer.setHandler(new GzipHandler(sequence));
        } else {
            jettyServer.setHandler(new Handler.Sequence(wsHandler,
                    new WebUiHttpHandler(httpProjects, httpSessions, trajectorySettings)));
        }

        return CompletableFuture.runAsync(() -> {
            try {
                jettyServer.start();
                running = true;
                LOG.info("WebChannel started: ws://{}:{}{}", webConfig.getHost(), webConfig.getPort(), webConfig.getPath());
            } catch (Exception e) {
                throw new SwarmException("Failed to start WebChannel Jetty server", e);
            }
        });
    }

    /** @return the bound local port of the Jetty connector, {@code -1} before start. */
    int boundPort() {
        if (jettyServer == null) {
            return -1;
        }
        return ((org.eclipse.jetty.server.ServerConnector) jettyServer.getConnectors()[0]).getLocalPort();
    }

    @Override
    public CompletableFuture<Void> stop() {
        running = false;
        return CompletableFuture.runAsync(() -> {
            for (Session s : Set.copyOf(clients)) {
                try {
                    s.close(StatusCode.SHUTDOWN, "server shutdown", org.eclipse.jetty.websocket.api.Callback.NOOP);
                } catch (Exception e) {
                    LOG.debug("WebChannel close error during stop: {}", e.getMessage());
                }
            }
            clients.clear();
            requestClients.clear();
            sessionClients.clear();
            if (gitWebSocketService != null) {
                gitWebSocketService.close();
            }
            if (jettyServer != null) {
                try {
                    jettyServer.stop();
                } catch (Exception e) {
                    LOG.warn("WebChannel Jetty stop failed: {}", e.getMessage());
                }
                jettyServer = null;
            }
            LOG.info("WebChannel stopped");
        });
    }

    /** Compat method: alias for {@link #start()}. */
    public CompletableFuture<Void> connect() {
        return start();
    }

    /** Compat method: alias for {@link #stop()}. */
    public CompletableFuture<Void> disconnect() {
        return stop();
    }

    // ── outbound send (BaseChannel.send override) ────────────────────────

    @Override
    public CompletableFuture<Void> send(Message msg) {
        if (clients.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        Session target = findTarget(msg);
        if (target == null || !target.isOpen()) {
            LOG.warn("WebChannel message dropped: no client for request_id={} session_id={}",
                    msg.getId(), msg.getSessionId());
            return CompletableFuture.completedFuture(null);
        }

        // res frame: pass through as res, don't wrap as chat.final
        if ("res".equals(msg.getType())) {
            Map<String, Object> resPayload;
            Map<String, Object> payload = msg.getPayload();
            if (payload != null) {
                resPayload = new LinkedHashMap<>(payload);
            } else {
                resPayload = new LinkedHashMap<>();
            }
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("type", "res");
            frame.put("id", msg.getId());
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
            bindCreatedSession(target, resPayload);
            requestClients.remove(msg.getId(), target);
            return sendJson(target, frame);
        }

        // determine event name
        String eventName = "chat.final";
        if (msg.getEventType() != null) {
            eventName = msg.getEventType().value();
        } else if (msg.getPayload() != null) {
            Object payloadEventType = msg.getPayload().get("event_type");
            if (payloadEventType instanceof String s && !s.isBlank()) {
                eventName = s.strip();
            }
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        Map<String, Object> msgPayload = msg.getPayload();

        if (msgPayload != null) {
            payload.putAll(msgPayload);
            payload.putIfAbsent("session_id", msg.getSessionId());
            if (!payload.containsKey("content") && !STRUCTURED_EVENT_TYPES.contains(eventName)) {
                payload.put("content", "");
            }
        } else {
            Object contentObj = msg.getParams() == null ? null : msg.getParams().get("content");
            String content = contentObj == null ? "" : String.valueOf(contentObj);
            payload.put("session_id", msg.getSessionId());
            payload.put("content", content);
        }

        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "event");
        frame.put("event", eventName);
        frame.put("payload", payload);
        if (msg.getStreamSeq() != null) {
            frame.put("seq", msg.getStreamSeq());
        } else if (payload.get("seq") instanceof Number sequence) {
            frame.put("seq", sequence.intValue());
        }
        if (msg.getStreamId() != null && !msg.getStreamId().isBlank()) {
            frame.put("stream_id", msg.getStreamId());
        } else if (payload.get("stream_id") instanceof String streamId && !streamId.isBlank()) {
            frame.put("stream_id", streamId);
        }

        CompletableFuture<Void> result = sendJson(target, frame);
        if ("chat.final".equals(eventName)
                || ("history.message".equals(eventName) && "done".equals(payload.get("status")))) {
            Session routeTarget = target;
            result = result.whenComplete((ignored, failure) -> requestClients.remove(msg.getId(), routeTarget));
        }

        // interrupt_result triggers an extra processing_status event
        if ("chat.interrupt_result".equals(eventName)) {
            Object intentObj = payload.get("intent");
            String intent = intentObj instanceof String s ? s : "cancel";
            boolean isProcessing = "pause".equals(intent) || "supplement".equals(intent) || "resume".equals(intent);
            Map<String, Object> psFrame = new LinkedHashMap<>();
            psFrame.put("type", "event");
            psFrame.put("event", "chat.processing_status");
            Map<String, Object> psPayload = new LinkedHashMap<>();
            psPayload.put("session_id", msg.getSessionId());
            psPayload.put("is_processing", isProcessing);
            psFrame.put("payload", psPayload);
            return result.thenCompose(v -> sendJson(target, psFrame));
        }
        return result;
    }

    private Session findTarget(Message message) {
        // Control RPCs can query a session owned by another browser connection.
        // Their response belongs to the requester, never to the session owner.
        Session target = message.getId() == null ? null : requestClients.get(message.getId());
        if ((target == null || !target.isOpen()) && !"res".equals(message.getType())
                && message.getSessionId() != null && !message.getSessionId().isBlank()) {
            target = sessionClients.get(message.getSessionId());
        }
        return target;
    }

    private void bindCreatedSession(Session target, Map<String, Object> payload) {
        Object raw = payload.get("session_id");
        String sessionId = raw instanceof String text ? text : "";
        if (sessionId.isBlank()) {
            raw = payload.get("sessionId");
            sessionId = raw instanceof String text ? text : "";
        }
        if (!sessionId.isBlank()) {
            bindSession(target, sessionId);
        }
    }

    /** Bind a live browser socket as the owner of a conversation. */
    public boolean bindSession(Session target, String sessionId) {
        if (target == null || sessionId == null || sessionId.isBlank()) {
            return false;
        }
        Session selected = sessionClients.compute(sessionId.strip(), (ignored, existing) ->
                existing == null || !existing.isOpen() || existing == target ? target : existing);
        return selected == target;
    }

    /** @return channel metadata (mirrors Python {@code get_metadata}). */
    public ChannelMetadata getMetadata() {
        ChannelMetadata md = new ChannelMetadata(getChannelId(), "websocket");
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("host", webConfig.getHost());
        extra.put("port", webConfig.getPort());
        extra.put("path", webConfig.getPath());
        md.setExtra(extra);
        return md;
    }

    // ── internal: WebSocket creator with Origin check ─────────────────────

    /**
     * Jetty {@link WebSocketCreator} that performs the Origin check at handshake time, mirroring Python's
     * {@code _process_request}. If the Origin is forbidden, the upgrade is rejected with a 403 response.
     */
    private class OriginCheckCreator implements WebSocketCreator {
        private final boolean gitEndpoint;

        private OriginCheckCreator(boolean gitEndpoint) {
            this.gitEndpoint = gitEndpoint;
        }

        @Override
        public Object createWebSocket(ServerUpgradeRequest req, ServerUpgradeResponse resp,
                org.eclipse.jetty.util.Callback callback) {
            String path = req.getHttpURI() == null ? "" : req.getHttpURI().getPath();
            String origin = req.getHeaders().get(HttpHeader.ORIGIN);
            if (origin == null) {
                origin = req.getHeaders().get("origin");
            }
            Map<String, String> env = System.getenv();
            boolean enableCheck = WsOrigin.isOriginCheckEnabled(env);
            LOG.info("WebChannel handshake check path={} origin={} enabled={} allowed={}",
                    path, origin, enableCheck, !enableCheck);
            if (!enableCheck) {
                return listener(req);
            }
            boolean allowed = WsOrigin.isAllowedBrowserOrigin(origin, env);
            if (allowed) {
                return listener(req);
            }
            LOG.warn("WebChannel handshake rejected path={} origin={} reason=origin_not_allowed", path, origin);
            org.eclipse.jetty.server.Response.writeError(req, resp, callback, 403,
                    "Forbidden: Origin not allowed");
            return null;
        }

        private Object listener(ServerUpgradeRequest request) {
            return gitEndpoint ? new GitClientListener() : new ClientListener(request);
        }
    }

    /** Per-connection listener for the isolated Git subscription protocol. */
    public final class GitClientListener implements Session.Listener {
        private Session session;

        @Override
        public void onWebSocketOpen(Session session) {
            this.session = session;
            gitWebSocketService.open(session);
            session.demand();
        }

        @Override
        public void onWebSocketText(String message) {
            try {
                gitWebSocketService.handle(session, message);
            } finally {
                if (session.isOpen()) {
                    session.demand();
                }
            }
        }

        @Override
        public void onWebSocketClose(int statusCode, String reason) {
            gitWebSocketService.close(session);
        }

        @Override
        public void onWebSocketError(Throwable cause) {
            LOG.debug("Git WebSocket connection error: {}", cause.getMessage());
            gitWebSocketService.close(session);
        }
    }

    // ── internal: per-connection listener ────────────────────────────────

    /**
     * Per-connection listener (mirrors Python {@code _connection_handler} + {@code _handle_raw_message}).
     */
    public final class ClientListener implements Session.Listener {
        private final Map<String, List<String>> query;
        private Session session;

        ClientListener(ServerUpgradeRequest req) {
            this.query = extractQueryMap(req);
        }

        private Map<String, List<String>> extractQueryMap(ServerUpgradeRequest req) {
            try {
                org.eclipse.jetty.util.Fields fields = org.eclipse.jetty.server.Request.getParameters(req);
                Map<String, List<String>> out = new LinkedHashMap<>();
                for (String name : fields.getNames()) {
                    out.put(name, fields.get(name).getValues());
                }
                return out;
            } catch (Exception e) {
                LOG.debug("WebChannel failed to parse query params: {}", e.getMessage());
                return Map.of();
            }
        }

        @Override
        public void onWebSocketOpen(Session session) {
            this.session = session;
            clients.add(session);
            InetSocketAddress remote = null;
            if (session.getRemoteSocketAddress() instanceof InetSocketAddress isa) {
                remote = isa;
            }
            LOG.info("WebChannel new connection: remote={} query={}", remote, query);
            for (BiFunction<Session, CompletableFuture<Void>, CompletableFuture<Void>> hook : connectHooks) {
                try {
                    hook.apply(session, new CompletableFuture<>()).join();
                } catch (Exception e) {
                    LOG.warn("WebChannel on_connect hook error: {}", e.getMessage());
                }
            }
            session.demand();
        }

        @Override
        public void onWebSocketText(String message) {
            try {
                handleRawMessage(session, message, query).join();
            } catch (Exception e) {
                LOG.warn("WebChannel handle message error: {}", e.getMessage());
            } finally {
                if (session.isOpen()) {
                    session.demand();
                }
            }
        }

        @Override
        public void onWebSocketClose(int statusCode, String reason) {
            clients.remove(session);
            removeClientRoutes(session);
            InetSocketAddress remote = null;
            if (session != null && session.getRemoteSocketAddress() instanceof InetSocketAddress isa) {
                remote = isa;
            }
            LOG.info("WebChannel connection closed: remote={} code={} reason={}", remote, statusCode, reason);
        }

        @Override
        public void onWebSocketError(Throwable cause) {
            LOG.warn("WebChannel connection error: {}", cause.getMessage());
            clients.remove(session);
            removeClientRoutes(session);
        }
    }

    void removeClientRoutes(Session session) {
        requestClients.entrySet().removeIf(entry -> entry.getValue() == session);
        sessionClients.entrySet().removeIf(entry -> entry.getValue() == session);
    }

    // ── internal: frame parsing + dispatch ────────────────────────────────

    /**
     * Parse a raw text frame and route it (mirrors Python {@code _handle_raw_message}).
     */
    @SuppressWarnings("unchecked")
    CompletableFuture<Void> handleRawMessage(Session ws, String raw, Map<String, List<String>> query) {
        clients.add(ws);
        Map<String, Object> data;
        try {
            data = Json.MAPPER.readValue(raw, Map.class);
        } catch (Exception e) {
            return sendResponse(ws, "", false, null, "invalid json", "BAD_REQUEST");
        }

        String reqType = str(data.get("type"));
        String reqId = str(data.get("id"));
        String method = str(data.get("method"));
        Object paramsObj = data.get("params");

        if (!"req".equals(reqType) || reqId == null || method == null) {
            String id = reqId != null ? reqId : "";
            return sendResponse(ws, id, false, null, "invalid request", "BAD_REQUEST");
        }
        Map<String, Object> params = (paramsObj instanceof Map<?, ?> pm)
                ? new LinkedHashMap<>((Map<String, Object>) pm)
                : new LinkedHashMap<>();

        Object sidObj = params.get("session_id");
        String explicitSessionId = sidObj instanceof String s ? s.strip() : "";
        String sessionId = explicitSessionId.isEmpty() ? reqId : explicitSessionId;
        requestClients.put(reqId, ws);
        if (!explicitSessionId.isEmpty()) {
            if (SESSION_OWNING_METHODS.contains(method) && !bindSession(ws, explicitSessionId)) {
                requestClients.remove(reqId, ws);
                return sendResponse(ws, reqId, false, null,
                        "Session " + explicitSessionId + " is already active in another window",
                        "SESSION_IN_USE");
            }
            params.put("session_id", explicitSessionId);
        }

        CompletableFuture<Void> filesFuture = processFiles(params);

        return filesFuture.thenCompose(v -> {
            Message userMessage = new Message(reqId, "req", getChannelId(), sessionId, params,
                    System.currentTimeMillis() / 1000.0, true);
            userMessage.setUserId(LOCAL_USER_ID);
            userMessage.setReqMethod(parseReqMethod(method));
            userMessage.setMode(parseMode(params.get("mode")));
            userMessage.setStream(Boolean.TRUE.equals(data.get("is_stream"))
                    || Boolean.TRUE.equals(params.get("is_stream")));
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("query", query);
            metadata.put("method", method);
            userMessage.setMetadata(metadata);

            CompletableFuture<WebInboundDisposition> dispatch;
            if (inboundDispatcher != null) {
                try {
                    dispatch = inboundDispatcher.dispatch(userMessage);
                } catch (RuntimeException error) {
                    dispatch = CompletableFuture.failedFuture(error);
                }
            } else if (methodHandlers.containsKey(method)) {
                dispatch = CompletableFuture.completedFuture(WebInboundDisposition.CONTINUE_LOCAL);
            } else {
                bus.routeUserMessage(userMessage);
                dispatch = CompletableFuture.completedFuture(WebInboundDisposition.HANDLED);
            }
            return dispatch.handle((disposition, error) -> {
                if (error != null) {
                    LOG.warn("WebChannel upstream dispatch failed: method={} error={}", method, error.getMessage());
                    return WebInboundDisposition.CONTINUE_LOCAL;
                }
                return disposition == null ? WebInboundDisposition.CONTINUE_LOCAL : disposition;
            }).thenCompose(disposition -> {
                if (disposition == WebInboundDisposition.HANDLED) {
                    return CompletableFuture.completedFuture(null);
                }
                MethodHandler handler = methodHandlers.get(method);
                if (handler == null) {
                    return sendResponse(ws, reqId, false, null, "unknown method: " + method, "METHOD_NOT_FOUND");
                }
                return handler.handle(ws, reqId, params, sessionId).exceptionally(ex -> {
                    if (!ws.isOpen()) {
                        LOG.warn("WebChannel method handler aborted on closed websocket ({}): {}",
                                method, ex.getMessage());
                        return null;
                    }
                    LOG.error("WebChannel method handler error ({}): {}", method, ex.getMessage());
                    sendResponse(ws, reqId, false, null,
                            "handler error: " + ex.getMessage(), "INTERNAL_ERROR");
                    return null;
                });
            });
        });
    }

    /**
     * Download files referenced in {@code params["files"]} to the agent workspace (mirrors Python
     * {@code _process_files} + {@code _download_file}). Each file is downloaded via OkHttp and saved to
     * {@code params[i]["path"]}.
     */
    private CompletableFuture<Void> processFiles(Map<String, Object> params) {
        Object filesObj = params.get("files");
        if (!(filesObj instanceof List<?> files) || files.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        Path workspaceDir = Paths.getAgentWorkspaceDir();
        return CompletableFuture.runAsync(() -> {
            try {
                Files.createDirectories(workspaceDir);
            } catch (IOException e) {
                LOG.warn("WebChannel workspace dir create failed: {}", e.getMessage());
            }
            okhttp3.OkHttpClient client = new okhttp3.OkHttpClient();
            for (Object item : List.copyOf(files)) {
                if (!(item instanceof Map<?, ?> rawMap)) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> fileInfo = (Map<String, Object>) rawMap;
                String fileUrl = str(fileInfo.getOrDefault("url", fileInfo.get("uri")));
                String fileName = str(fileInfo.getOrDefault("name", fileInfo.get("filename")));
                if (fileName.isEmpty()) {
                    fileName = "unknown_file";
                }
                if (fileUrl.isEmpty()) {
                    continue;
                }
                try {
                    okhttp3.Request request = new okhttp3.Request.Builder().url(fileUrl).build();
                    try (okhttp3.Response resp = client.newCall(request).execute()) {
                        if (resp.code() == 200 && resp.body() != null) {
                            byte[] content = resp.body().bytes();
                            Path filePath = workspaceDir.resolve(fileName);
                            Files.write(filePath, content);
                            fileInfo.put("path", filePath.toString());
                        } else {
                            LOG.warn("WebChannel file download failed: {} status={}", fileUrl, resp.code());
                        }
                    }
                } catch (Exception e) {
                    LOG.warn("WebChannel file download/exception: {} err={}", fileUrl, e.getMessage());
                }
            }
            params.put("files", files);
        });
    }

    // ── internal: broadcast + JSON helpers ────────────────────────────────

    private CompletableFuture<Void> broadcast(Map<String, Object> frame) {
        if (clients.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        String data;
        try {
            data = Json.MAPPER.writeValueAsString(frame);
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
        final String payload = data;
        List<CompletableFuture<Void>> sends = new ArrayList<>();
        for (Session s : Set.copyOf(clients)) {
            sends.add(sendJson(s, payload));
        }
        return CompletableFuture.allOf(sends.toArray(new CompletableFuture[0]));
    }

    private CompletableFuture<Void> sendJson(Session ws, String data) {
        CompletableFuture<Void> f = new CompletableFuture<>();
        try {
            ws.sendText(data, new org.eclipse.jetty.websocket.api.Callback() {
                @Override
                public void succeed() {
                    f.complete(null);
                }

                @Override
                public void fail(Throwable x) {
                    if (!ws.isOpen()) {
                        LOG.debug("WebChannel send skipped on closed websocket: {}", x.getMessage());
                        f.complete(null);
                    } else {
                        f.completeExceptionally(x);
                    }
                }
            });
        } catch (Exception e) {
            if (!ws.isOpen()) {
                f.complete(null);
            } else {
                f.completeExceptionally(e);
            }
        }
        return f.orTimeout(webConfig.getSendTimeoutMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        removeClientRoutes(ws);
                        ws.disconnect();
                    }
                });
    }

    private CompletableFuture<Void> sendJson(Session ws, Map<String, Object> frame) {
        String data;
        try {
            data = Json.MAPPER.writeValueAsString(frame);
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
        return sendJson(ws, data);
    }

    // ── static helpers ────────────────────────────────────────────────────

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static ReqMethod parseReqMethod(String method) {
        if (method == null) {
            return null;
        }
        return ReqMethod.fromRaw(method);
    }

    private static Mode parseMode(Object rawMode) {
        return Mode.fromRaw(rawMode, Mode.AGENT_PLAN);
    }

}
