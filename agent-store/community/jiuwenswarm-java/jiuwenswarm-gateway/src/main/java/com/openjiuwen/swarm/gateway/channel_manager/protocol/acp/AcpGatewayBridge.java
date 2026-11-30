/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.protocol.acp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.e2a.acp.AcpProtocol;
import com.openjiuwen.swarm.common.e2a.acp.AcpSessionUpdateState;
import com.openjiuwen.swarm.common.e2a.acp.AcpSessionUpdates;
import com.openjiuwen.swarm.common.e2a.Adapters;
import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.Mode;
import com.openjiuwen.swarm.common.schema.ReqMethod;

/**
 * Reusable ACP JSON-RPC bridge for Gateway WebSocket routes.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.protocol.acp.acp_connect.AcpGatewayBridge}. The bridge
 * sits between the IDE client (WebSocket) and the gateway's message router, translating ACP JSON-RPC
 * ({@code initialize}, {@code session/new}, {@code session/prompt}, {@code session/cancel}, {@code session/list})
 * into internal {@link Message}s and converting outbound {@link Message} events back into ACP
 * {@code session/update} notifications and {@code session/prompt} results.
 *
 * <p>Key mechanisms:
 * <ul>
 *   <li>{@link #handleJsonrpcRequest} — dispatches inbound ACP JSON-RPC requests</li>
 *   <li>{@link #sendMessage} — converts outbound Message events to ACP notifications/results</li>
 *   <li>{@link #inboundIntercept} — intercepts ACP JSON-RPC responses from the IDE (tool-call replies)</li>
 *   <li>{@link #outboundIntercept} — relays {@code acp.output_request} events as raw JSON-RPC</li>
 *   <li>Idle-finalize timer — auto-completes a prompt after idle timeout if the agent doesn't send a terminal event</li>
 *   <li>Pending client-RPC tracking — defers {@code end_turn} while tool-call replies are in flight</li>
 * </ul>
 *
 * @since 0.2.0
 */
public class AcpGatewayBridge {

    private static final Logger LOG = LoggerFactory.getLogger(AcpGatewayBridge.class);

    private static final double PROMPT_IDLE_FINALIZE_SECONDS = 3.0;
    private static final double ACP_PENDING_RPC_TIMEOUT_SECONDS = 60.0;

    // ── request context (per session/prompt) ─────────────

    /**
     * Per-prompt mutable state for the gateway bridge (mirrors Python's {@code AcpGatewayRequestContext}).
     *
     * <p>Implements {@link AcpSessionUpdateState} so it can be passed to
     * {@link AcpSessionUpdates#buildAcpSessionUpdate}.
     *
     * @since 0.2.0
     */
    public static final class GatewayRequestContext implements AcpSessionUpdateState {
        private Object jsonrpcId;
        private String sessionId;
        private String userMessageId;
        private String assistantMessageId;
        private String assistantText;
        private String thoughtMessageId;
        private String thoughtText;
        private final Map<String, Map<String, Object>> toolCallCache = new ConcurrentHashMap<>();
        private String pendingStopReason;
        private boolean sawChatFinal;
        private boolean sawProcessingIdle;
        private volatile ScheduledFuture<?> idleFinalizeTask;
        private volatile Object clientWs;

        public GatewayRequestContext(Object jsonrpcId, String sessionId) {
            this.jsonrpcId = jsonrpcId;
            this.sessionId = sessionId;
        }

        public Object getJsonrpcId() { return jsonrpcId; }
        public void setJsonrpcId(Object jsonrpcId) { this.jsonrpcId = jsonrpcId; }
        public String getSessionId() { return sessionId; }
        public void setSessionId(String sessionId) { this.sessionId = sessionId; }
        @Override public String getUserMessageId() { return userMessageId; }
        public void setUserMessageId(String userMessageId) { this.userMessageId = userMessageId; }
        @Override public String getAssistantMessageId() { return assistantMessageId; }
        public void setAssistantMessageId(String assistantMessageId) { this.assistantMessageId = assistantMessageId; }
        @Override public String getAssistantText() { return assistantText; }
        public void setAssistantText(String assistantText) { this.assistantText = assistantText; }
        @Override public String getThoughtMessageId() { return thoughtMessageId; }
        public void setThoughtMessageId(String thoughtMessageId) { this.thoughtMessageId = thoughtMessageId; }
        @Override public String getThoughtText() { return thoughtText; }
        public void setThoughtText(String thoughtText) { this.thoughtText = thoughtText; }
        @Override public Map<String, Map<String, Object>> getToolCallCache() { return toolCallCache; }
        @Override public void setToolCallCache(Map<String, Map<String, Object>> cache) { /* no-op: cache is final */ }
        public String getPendingStopReason() { return pendingStopReason; }
        public void setPendingStopReason(String pendingStopReason) { this.pendingStopReason = pendingStopReason; }
        public boolean isSawChatFinal() { return sawChatFinal; }
        public void setSawChatFinal(boolean sawChatFinal) { this.sawChatFinal = sawChatFinal; }
        public boolean isSawProcessingIdle() { return sawProcessingIdle; }
        public void setSawProcessingIdle(boolean sawProcessingIdle) { this.sawProcessingIdle = sawProcessingIdle; }
        public ScheduledFuture<?> getIdleFinalizeTask() { return idleFinalizeTask; }
        public void setIdleFinalizeTask(ScheduledFuture<?> task) { this.idleFinalizeTask = task; }
    }

    // ── fields ───────────────────────────────────────────

    /** Sends a raw JSON string to a websocket. Mirrors Python's {@code ws.send(json_str)}. */
    private final BiFunction<Object, String, CompletableFuture<Void>> wsSender;
    private final Consumer<Message> onMessageCb;
    private final BiConsumer<String, Object> bindSessionClient;
    private final String channelId;
    private final Double idleFinalizeSeconds;
    private final Function<Void, Double> idleFinalizeSecondsGetter;
    private final ScheduledExecutorService scheduler;

    private final Map<String, GatewayRequestContext> requestCtxByRequestId = new ConcurrentHashMap<>();
    private final Map<String, String> activePromptRequestBySession = new ConcurrentHashMap<>();
    private final Set<String> knownSessions = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> pendingClientRpcCountBySession = new ConcurrentHashMap<>();
    // value: [session_id, ws, created_at_millis]
    private final Map<String, Object[]> pendingClientRpcSessionById = new ConcurrentHashMap<>();

    // ── constructor ──────────────────────────────────────

    /**
     * @param onMessageCb           callback invoked for each inbound prompt message (nullable)
     * @param bindSessionClient      callback to bind a session to a ws (nullable)
     * @param channelId              channel id (defaults to "acp")
     * @param idleFinalizeSeconds    idle-finalize timeout in seconds (nullable → uses default 3.0)
     * @param scheduler              scheduled executor for the idle-finalize timer
     * @param wsSender               function to send a raw JSON string to a ws
     * @since 0.2.0
     */
    public AcpGatewayBridge(Consumer<Message> onMessageCb,
            BiConsumer<String, Object> bindSessionClient,
            String channelId,
            Double idleFinalizeSeconds,
            ScheduledExecutorService scheduler,
            BiFunction<Object, String, CompletableFuture<Void>> wsSender) {
        this.onMessageCb = onMessageCb;
        this.bindSessionClient = bindSessionClient;
        this.channelId = channelId != null && !channelId.strip().isEmpty() ? channelId.strip() : "acp";
        this.idleFinalizeSeconds = idleFinalizeSeconds;
        this.idleFinalizeSecondsGetter = null;
        this.scheduler = scheduler;
        this.wsSender = wsSender;
    }

    /**
     * Variant accepting a getter for the idle-finalize timeout (mirrors Python's callable option).
     *
     * @since 0.2.0
     */
    public AcpGatewayBridge(Consumer<Message> onMessageCb,
            BiConsumer<String, Object> bindSessionClient,
            String channelId,
            Function<Void, Double> idleFinalizeSecondsGetter,
            ScheduledExecutorService scheduler,
            BiFunction<Object, String, CompletableFuture<Void>> wsSender) {
        this.onMessageCb = onMessageCb;
        this.bindSessionClient = bindSessionClient;
        this.channelId = channelId != null && !channelId.strip().isEmpty() ? channelId.strip() : "acp";
        this.idleFinalizeSeconds = null;
        this.idleFinalizeSecondsGetter = idleFinalizeSecondsGetter;
        this.scheduler = scheduler;
        this.wsSender = wsSender;
    }

    /** @return a snapshot list of all pending gateway request contexts. */
    public List<GatewayRequestContext> getRequestContexts() {
        return new ArrayList<>(requestCtxByRequestId.values());
    }

    // ── inbound interception (tool-call responses from IDE) ──────

    /**
     * Intercept ACP JSON-RPC responses from the IDE client.
     *
     * @param ws   the websocket session
     * @param data the parsed JSON-RPC frame
     * @return {@code true} if the frame was handled
     * @since 0.2.0
     */
    public CompletableFuture<Boolean> inboundIntercept(Object ws, Map<String, Object> data) {
        if (!isJsonrpcResponse(data)) {
            return CompletableFuture.completedFuture(false);
        }
        String jsonrpcId = strOrEmpty(data.get("id")).strip();
        Object[] pending = pendingClientRpcSessionById.remove(jsonrpcId);
        String sessionIdTemp = "";
        if (pending != null && pending.length >= 2) {
            sessionIdTemp = strOrEmpty(pending[0]).strip();
        }
        final String sessionId = sessionIdTemp;
        if (jsonrpcId.isEmpty() || sessionId.isEmpty()) {
            LOG.info("[ACP] ignoring unknown/late client rpc response: jsonrpc_id={} session_id={}", jsonrpcId, sessionId);
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("type", "res");
            frame.put("id", jsonrpcId);
            frame.put("ok", true);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("accepted", false);
            payload.put("ignored", true);
            payload.put("reason", "unknown_or_late_response");
            frame.put("payload", payload);
            return sendRaw(ws, frame).thenApply(v -> true);
        }
        Message msg = Adapters.buildAcpToolResponseMessage(jsonrpcId, data, sessionId, channelId);
        return dispatchMessage(msg).thenCompose(v -> resolvePendingClientRpc(sessionId))
                .thenApply(v -> true);
    }

    // ── outbound interception (acp.output_request) ───────

    /**
     * Intercept outbound {@code acp.output_request} events and relay them as raw JSON-RPC.
     *
     * @param msg outbound message
     * @param ws  the websocket session
     * @return {@code true} if the event was handled
     * @since 0.2.0
     */
    public CompletableFuture<Boolean> outboundIntercept(Message msg, Object ws) {
        if (!"event".equals(msg.getType()) || !(msg.getPayload() instanceof Map<?, ?>)) {
            return CompletableFuture.completedFuture(false);
        }
        Map<String, Object> payload = asMap(msg.getPayload());
        if (!"acp.output_request".equals(strOrEmpty(payload.get("event_type")).strip())) {
            return CompletableFuture.completedFuture(false);
        }
        Object rawJsonrpcObj = payload.get("jsonrpc");
        if (!(rawJsonrpcObj instanceof Map<?, ?>)) {
            LOG.warn("[ACP] outbound_intercept: invalid jsonrpc payload (not dict), dropping frame");
            return CompletableFuture.completedFuture(true);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> rawJsonrpc = new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) rawJsonrpcObj);
        String jsonrpcId = strOrEmpty(rawJsonrpc.get("id")).strip();
        String sessionId = strOrEmpty(msg.getSessionId()).strip();
        if (jsonrpcId.isEmpty() || sessionId.isEmpty()) {
            LOG.warn("[ACP] outbound_intercept: missing jsonrpc_id={} or session_id={}", jsonrpcId, sessionId);
        } else {
            pendingClientRpcSessionById.put(jsonrpcId, new Object[]{sessionId, ws, System.currentTimeMillis()});
            registerPendingClientRpc(sessionId);
        }
        sweepStalePending();
        return sendRaw(ws, rawJsonrpc).thenApply(v -> true);
    }

    // ── cleanup ─────────────────────────────────────────

    /**
     * Clean up pending client RPC entries associated with a disconnected ws.
     *
     * @param ws the websocket session being closed
     * @since 0.2.0
     */
    public void cleanup(Object ws) {
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, Object[]> e : pendingClientRpcSessionById.entrySet()) {
            Object[] entry = e.getValue();
            if (entry != null && entry.length >= 2 && entry[1] == ws) {
                stale.add(e.getKey());
            }
        }
        for (String jsonrpcId : stale) {
            Object[] entry = pendingClientRpcSessionById.remove(jsonrpcId);
            if (entry != null && entry.length >= 1) {
                decreasePendingClientRpcCount(strOrEmpty(entry[0]).strip());
            }
        }
    }

    // ── JSON-RPC request handler ─────────────────────────

    /**
     * Main dispatcher for inbound JSON-RPC requests from the IDE client.
     *
     * @param ws   the websocket session
     * @param data the parsed JSON-RPC frame
     * @return {@code true} if the frame was handled as a JSON-RPC request
     * @since 0.2.0
     */
    public CompletableFuture<Boolean> handleJsonrpcRequest(Object ws, Map<String, Object> data) {
        if (!isJsonrpcRequest(data)) {
            return CompletableFuture.completedFuture(false);
        }
        Object rpcId = data.get("id");
        String method = strOrEmpty(data.get("method")).strip();
        Map<String, Object> params = data.get("params") instanceof Map<?, ?> pm
                ? asMap(pm) : new LinkedHashMap<>();
        try {
            switch (method) {
                case "initialize":
                    return sendRawJsonrpcResult(ws, rpcId, AcpProtocol.buildAcpInitializeResult())
                            .thenApply(v -> true);
                case "session/new": {
                    String sessionId = strOrEmpty(params.get("sessionId")).strip();
                    if (sessionId.isEmpty()) sessionId = "acp_" + hex12();
                    bindSession(ws, sessionId);
                    return sendRawJsonrpcResult(ws, rpcId, AcpProtocol.buildAcpSessionNewResult(sessionId))
                            .thenApply(v -> true);
                }
                case "session/prompt": {
                    String sessionId = strOrEmpty(params.get("sessionId")).strip();
                    if (sessionId.isEmpty()) throw new IllegalArgumentException("sessionId is required");
                    String text = extractPromptText(params);
                    if (text.isEmpty()) throw new IllegalArgumentException("prompt is required");
                    String requestId = "acp_" + hex12();
                    bindSession(ws, sessionId);
                    GatewayRequestContext ctx = new GatewayRequestContext(rpcId, sessionId);
                    ctx.setUserMessageId(strOrEmpty(params.get("messageId")).strip());
                    ctx.clientWs = ws;
                    requestCtxByRequestId.put(requestId, ctx);
                    activePromptRequestBySession.put(sessionId, requestId);
                    Map<String, Object> msgParams = new LinkedHashMap<>(params);
                    msgParams.put("content", text);
                    msgParams.put("query", text);
                    msgParams.put("session_id", sessionId);
                    Message msg = new Message();
                    msg.setId(requestId);
                    msg.setType("req");
                    msg.setChannelId(channelId);
                    msg.setSessionId(sessionId);
                    msg.setParams(msgParams);
                    msg.setTimestamp(System.currentTimeMillis() / 1000.0);
                    msg.setOk(true);
                    msg.setReqMethod(ReqMethod.CHAT_SEND);
                    msg.setMode(Mode.AGENT_PLAN);
                    Map<String, Object> metadata = new LinkedHashMap<>();
                    Map<String, Object> acpMeta = new LinkedHashMap<>();
                    acpMeta.put("jsonrpc_id", rpcId);
                    acpMeta.put("method", method);
                    metadata.put("acp", acpMeta);
                    msg.setMetadata(metadata);
                    return dispatchMessage(msg).thenApply(v -> true);
                }
                case "session/cancel": {
                    String sessionId = strOrEmpty(params.get("sessionId")).strip();
                    if (!sessionId.isEmpty()) {
                        String requestId = activePromptRequestBySession.remove(sessionId);
                        if (requestId != null) {
                            GatewayRequestContext ctx = requestCtxByRequestId.remove(requestId);
                            if (ctx != null) {
                                cancelIdleFinalizeTask(ctx);
                                sendRawJsonrpcResult(ctx.clientWs, ctx.getJsonrpcId(),
                                        AcpProtocol.buildAcpPromptResult("cancelled", ctx.getUserMessageId()));
                            }
                        }
                    }
                    return sendRawJsonrpcResult(ws, rpcId, null).thenApply(v -> true);
                }
                case "session/list":
                    return sendRawJsonrpcResult(ws, rpcId,
                            AcpProtocol.buildAcpSessionListResult(new ArrayList<>(knownSessions)))
                            .thenApply(v -> true);
                case "session/load":
                    return sendRawJsonrpcError(ws, rpcId, -32601,
                            "Method not supported by agent capabilities: session/load").thenApply(v -> true);
                default:
                    return sendRawJsonrpcError(ws, rpcId, -32601, "Method not found: " + method)
                            .thenApply(v -> true);
            }
        } catch (IllegalArgumentException e) {
            return sendRawJsonrpcError(ws, rpcId, -32602, e.getMessage()).thenApply(v -> true);
        } catch (Exception e) {
            LOG.error("Gateway ACP JSON-RPC handler failed: method={}", method, e);
            return sendRawJsonrpcError(ws, rpcId, -32603, e.getMessage()).thenApply(v -> true);
        }
    }

    // ── outbound message → ACP notification ─────────────

    /**
     * Convert an outbound {@link Message} event into ACP {@code session/update} notifications or a final
     * {@code session/prompt} result.
     *
     * @param msg outbound message
     * @param ws  the websocket session
     * @return {@code true} if the message was handled
     * @since 0.2.0
     */
    public CompletableFuture<Boolean> sendMessage(Message msg, Object ws) {
        String msgId = msg.getId() != null ? String.valueOf(msg.getId()) : "";
        GatewayRequestContext ctx = requestCtxByRequestId.get(msgId);
        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm
                ? asMap(pm) : new LinkedHashMap<>();
        String sessionId = strOrEmpty(msg.getSessionId());

        if (ctx == null) {
            return CompletableFuture.completedFuture(false);
        }
        EventType eventType = msg.getEventType();

        // CHAT_DELTA + other streaming events → session/update notification
        if ("event".equals(msg.getType()) && (eventType == EventType.CHAT_DELTA
                || eventType == EventType.CHAT_REASONING
                || eventType == EventType.CHAT_TOOL_CALL
                || eventType == EventType.CHAT_TOOL_UPDATE
                || eventType == EventType.CHAT_TOOL_RESULT
                || eventType == EventType.TODO_UPDATED
                || eventType == EventType.CHAT_SUBTASK_UPDATE)) {
            Map<String, Object> update = AcpSessionUpdates.buildAcpSessionUpdate(msg, payload, ctx);
            if (update == null) return CompletableFuture.completedFuture(true);
            markStreamActivity(ctx);
            sendRawJsonrpcNotification(ws, "session/update", buildUpdateParams(sessionId, ctx, update));
            Map<String, Object> usageUpdate = AcpSessionUpdates.buildAcpUsageUpdate(payload);
            if (usageUpdate != null) {
                sendRawJsonrpcNotification(ws, "session/update", buildUpdateParams(sessionId, ctx, usageUpdate));
            }
            return CompletableFuture.completedFuture(true);
        }

        // CHAT_FINAL → final text update + possible end_turn
        if ("event".equals(msg.getType()) && eventType == EventType.CHAT_FINAL) {
            ctx.setSawChatFinal(true);
            Map<String, Object> finalUpdate = AcpSessionUpdates.buildAcpFinalTextUpdate(payload, ctx);
            if (finalUpdate != null) {
                sendRawJsonrpcNotification(ws, "session/update", buildUpdateParams(sessionId, ctx, finalUpdate));
            }
            Map<String, Object> usageUpdate = AcpSessionUpdates.buildAcpUsageUpdate(payload);
            if (usageUpdate != null) {
                sendRawJsonrpcNotification(ws, "session/update", buildUpdateParams(sessionId, ctx, usageUpdate));
            }
            if (ctx.isSawProcessingIdle()) {
                if (sessionHasPendingClientRpcs(sessionId.isEmpty() ? ctx.getSessionId() : sessionId)) {
                    ctx.setPendingStopReason("end_turn");
                    return CompletableFuture.completedFuture(true);
                }
                cancelIdleFinalizeTask(ctx);
                sendRawJsonrpcResult(ws, ctx.getJsonrpcId(),
                        AcpProtocol.buildAcpPromptResult("end_turn", ctx.getUserMessageId()));
                clearRequestContext(msgId, ctx.getSessionId());
                return CompletableFuture.completedFuture(true);
            }
            cancelIdleFinalizeTask(ctx);
            return CompletableFuture.completedFuture(true);
        }

        // CHAT_ERROR → jsonrpc error + clear
        if ("event".equals(msg.getType()) && eventType == EventType.CHAT_ERROR) {
            cancelIdleFinalizeTask(ctx);
            String errorMsg = strOrEmpty(payload.get("error"));
            if (errorMsg.isEmpty()) errorMsg = strOrEmpty(payload.get("content"));
            if (errorMsg.isEmpty()) errorMsg = "Agent error";
            sendRawJsonrpcError(ws, ctx.getJsonrpcId(), -32603, errorMsg);
            clearRequestContext(msgId, ctx.getSessionId());
            return CompletableFuture.completedFuture(true);
        }

        // CHAT_PROCESSING_STATUS → update + idle logic
        if ("event".equals(msg.getType()) && eventType == EventType.CHAT_PROCESSING_STATUS) {
            Map<String, Object> update = AcpSessionUpdates.buildAcpSessionUpdate(msg, payload, ctx);
            if (update != null) {
                sendRawJsonrpcNotification(ws, "session/update", buildUpdateParams(sessionId, ctx, update));
            }
            if (Boolean.FALSE.equals(payload.get("is_processing"))) {
                ctx.setSawProcessingIdle(true);
                String effectiveSid = sessionId.isEmpty() ? ctx.getSessionId() : sessionId;
                if (sessionHasPendingClientRpcs(effectiveSid)) {
                    ctx.setPendingStopReason("end_turn");
                    return CompletableFuture.completedFuture(true);
                }
                if (shouldWaitForFinalTextBeforeEndTurn(ctx)) {
                    scheduleIdleFinalize(msgId, ctx, ws);
                    return CompletableFuture.completedFuture(true);
                }
                cancelIdleFinalizeTask(ctx);
                sendRawJsonrpcResult(ws, ctx.getJsonrpcId(),
                        AcpProtocol.buildAcpPromptResult("end_turn", ctx.getUserMessageId()));
                clearRequestContext(msgId, ctx.getSessionId());
                return CompletableFuture.completedFuture(true);
            }
            if (Boolean.TRUE.equals(payload.get("is_processing"))) {
                ctx.setSawProcessingIdle(false);
                cancelIdleFinalizeTask(ctx);
            }
            return CompletableFuture.completedFuture(true);
        }

        return CompletableFuture.completedFuture(false);
    }

    // ── static helpers ───────────────────────────────────

    /**
     * Check if a parsed dict is a JSON-RPC 2.0 request.
     *
     * @param data parsed frame
     * @return {@code true} if it is a JSON-RPC request
     * @since 0.2.0
     */
    public static boolean isJsonrpcRequest(Object data) {
        return data instanceof Map<?, ?> m
                && "2.0".equals(m.get("jsonrpc"))
                && m.get("method") instanceof String;
    }

    /** Check if a parsed dict is a JSON-RPC 2.0 response (has id, no method, has result or error). */
    private static boolean isJsonrpcResponse(Map<String, Object> data) {
        return "2.0".equals(strOrEmpty(data.get("jsonrpc")).strip())
                && !strOrEmpty(data.get("id")).isEmpty()
                && !(data.get("method") instanceof String)
                && (data.containsKey("result") || data.containsKey("error"));
    }

    /**
     * Extract prompt text from ACP {@code session/prompt} params.
     *
     * @param params JSON-RPC params
     * @return prompt text (may be empty)
     * @since 0.2.0
     */
    public static String extractPromptText(Map<String, Object> params) {
        Object prompt = params.get("prompt");
        if (prompt instanceof List<?> list) {
            List<String> texts = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> m && "text".equals(m.get("type"))) {
                    Object text = m.get("text");
                    if (text instanceof String s && !s.isEmpty()) {
                        texts.add(s);
                    }
                }
            }
            if (!texts.isEmpty()) {
                return String.join("\n", texts);
            }
        }
        for (String key : new String[]{"text", "content", "query"}) {
            Object val = params.get(key);
            if (val instanceof String s && !s.strip().isEmpty()) {
                return s.strip();
            }
        }
        return "";
    }

    // ── internal dispatch ───────────────────────────────

    private CompletableFuture<Void> dispatchMessage(Message msg) {
        if (onMessageCb == null) {
            return CompletableFuture.completedFuture(null);
        }
        onMessageCb.accept(msg);
        return CompletableFuture.completedFuture(null);
    }

    private void bindSession(Object ws, String sessionId) {
        knownSessions.add(sessionId);
        if (bindSessionClient != null) {
            bindSessionClient.accept(sessionId, ws);
        }
    }

    // ── pending client RPC tracking ──────────────────────

    private void registerPendingClientRpc(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return;
        pendingClientRpcCountBySession.merge(sessionId, 1, Integer::sum);
        for (GatewayRequestContext ctx : requestCtxByRequestId.values()) {
            if (sessionId.equals(ctx.getSessionId())) {
                cancelIdleFinalizeTask(ctx);
            }
        }
    }

    private CompletableFuture<Void> resolvePendingClientRpc(String sessionId) {
        decreasePendingClientRpcCount(sessionId);
        return maybeFinalizeDeferredPrompts(sessionId);
    }

    private void decreasePendingClientRpcCount(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return;
        Integer count = pendingClientRpcCountBySession.get(sessionId);
        if (count == null) return;
        if (count <= 1) {
            pendingClientRpcCountBySession.remove(sessionId);
        } else {
            pendingClientRpcCountBySession.put(sessionId, count - 1);
        }
    }

    private boolean sessionHasPendingClientRpcs(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        Integer count = pendingClientRpcCountBySession.get(sessionId);
        return count != null && count > 0;
    }

    private CompletableFuture<Void> maybeFinalizeDeferredPrompts(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        if (sessionHasPendingClientRpcs(sessionId)) {
            return CompletableFuture.completedFuture(null);
        }
        List<GatewayRequestContext> deferred = new ArrayList<>();
        for (GatewayRequestContext ctx : requestCtxByRequestId.values()) {
            if (sessionId.equals(ctx.getSessionId()) && ctx.getPendingStopReason() != null) {
                deferred.add(ctx);
            }
        }
        for (GatewayRequestContext ctx : deferred) {
            ctx.setPendingStopReason(null);
            String requestId = findRequestIdForCtx(ctx);
            if (shouldWaitForFinalTextBeforeEndTurn(ctx)) {
                scheduleIdleFinalize(requestId, ctx, ctx.clientWs);
            } else {
                sendRawJsonrpcResult(ctx.clientWs, ctx.getJsonrpcId(),
                        AcpProtocol.buildAcpPromptResult("end_turn", ctx.getUserMessageId()));
                clearRequestContext(requestId, ctx.getSessionId());
            }
        }
        return CompletableFuture.completedFuture(null);
    }

    private String findRequestIdForCtx(GatewayRequestContext target) {
        for (Map.Entry<String, GatewayRequestContext> e : requestCtxByRequestId.entrySet()) {
            if (e.getValue() == target) {
                return e.getKey();
            }
        }
        return "";
    }

    private void clearRequestContext(String requestId, String sessionId) {
        GatewayRequestContext ctx = requestCtxByRequestId.remove(requestId);
        if (ctx != null) {
            cancelIdleFinalizeTask(ctx);
        }
        if (sessionId != null && requestId.equals(activePromptRequestBySession.get(sessionId))) {
            activePromptRequestBySession.remove(sessionId);
        }
    }

    // ── idle-finalize timer ──────────────────────────────

    private void scheduleIdleFinalize(String requestId, GatewayRequestContext ctx, Object ws) {
        cancelIdleFinalizeTask(ctx);
        if (scheduler == null) return;
        double timeoutSeconds = getIdleFinalizeSeconds();
        ScheduledFuture<?> task = scheduler.schedule(
                () -> idleFinalizeAfterTimeout(requestId, ws),
                (long) (timeoutSeconds * 1000), TimeUnit.MILLISECONDS);
        ctx.setIdleFinalizeTask(task);
    }

    private void idleFinalizeAfterTimeout(String requestId, Object ws) {
        GatewayRequestContext ctx = requestCtxByRequestId.get(requestId);
        if (ctx == null) return;
        if (ctx.getIdleFinalizeTask() == null) return; // superseded
        if (sessionHasPendingClientRpcs(ctx.getSessionId())) {
            ctx.setPendingStopReason("end_turn");
            return;
        }
        sendRawJsonrpcResult(ws, ctx.getJsonrpcId(),
                AcpProtocol.buildAcpPromptResult("end_turn", ctx.getUserMessageId()));
        clearRequestContext(requestId, ctx.getSessionId());
    }

    private double getIdleFinalizeSeconds() {
        try {
            if (idleFinalizeSecondsGetter != null) {
                Double val = idleFinalizeSecondsGetter.apply(null);
                if (val != null) return val;
            } else if (idleFinalizeSeconds != null) {
                return idleFinalizeSeconds;
            }
        } catch (Exception e) {
            LOG.warn("idle_finalize_seconds getter failed: {}", e.getMessage());
        }
        return PROMPT_IDLE_FINALIZE_SECONDS;
    }

    private void sweepStalePending() {
        long now = System.currentTimeMillis();
        Set<String> affectedSessions = new java.util.HashSet<>();
        for (Map.Entry<String, Object[]> e : pendingClientRpcSessionById.entrySet()) {
            Object[] entry = e.getValue();
            if (entry != null && entry.length >= 3 && (now - (long) entry[2]) > ACP_PENDING_RPC_TIMEOUT_SECONDS * 1000) {
                String sid = strOrEmpty(entry[0]).strip();
                pendingClientRpcSessionById.remove(e.getKey());
                LOG.info("[ACP] pending RPC entry expired: jsonrpc_id={}", e.getKey());
                if (!sid.isEmpty()) affectedSessions.add(sid);
            }
        }
        for (String sid : affectedSessions) {
            maybeFinalizeDeferredPrompts(sid);
        }
    }

    // ── raw JSON-RPC send helpers ────────────────────────

    private CompletableFuture<Void> sendRaw(Object ws, Map<String, Object> frame) {
        if (wsSender == null || ws == null) {
            LOG.debug("[ACP] sendRaw skipped (no wsSender or ws): {}", frame.get("jsonrpc"));
            return CompletableFuture.completedFuture(null);
        }
        try {
            return wsSender.apply(ws, Json.MAPPER.writeValueAsString(frame));
        } catch (Exception e) {
            LOG.warn("[ACP] sendRaw failed: {}", e.getMessage());
            return CompletableFuture.completedFuture(null);
        }
    }

    private CompletableFuture<Void> sendRawJsonrpcResult(Object ws, Object rpcId, Object result) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("jsonrpc", "2.0");
        frame.put("id", rpcId);
        frame.put("result", result);
        return sendRaw(ws, frame);
    }

    private CompletableFuture<Void> sendRawJsonrpcError(Object ws, Object rpcId, int code, String message) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("jsonrpc", "2.0");
        frame.put("id", rpcId);
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        frame.put("error", error);
        return sendRaw(ws, frame);
    }

    private CompletableFuture<Void> sendRawJsonrpcNotification(Object ws, String method, Map<String, Object> params) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("jsonrpc", "2.0");
        frame.put("method", method);
        frame.put("params", params);
        return sendRaw(ws, frame);
    }

    // ── util ─────────────────────────────────────────────

    private static void cancelIdleFinalizeTask(GatewayRequestContext ctx) {
        ScheduledFuture<?> task = ctx.getIdleFinalizeTask();
        if (task != null) {
            task.cancel(false);
            ctx.setIdleFinalizeTask(null);
        }
    }

    private static void markStreamActivity(GatewayRequestContext ctx) {
        ctx.setSawProcessingIdle(false);
        cancelIdleFinalizeTask(ctx);
    }

    private static boolean shouldWaitForFinalTextBeforeEndTurn(GatewayRequestContext ctx) {
        if (ctx.isSawChatFinal()) return false;
        return (ctx.getAssistantText() != null && !ctx.getAssistantText().isEmpty())
                || (ctx.getAssistantMessageId() != null && !ctx.getAssistantMessageId().isEmpty());
    }

    private static Map<String, Object> buildUpdateParams(String sessionId, GatewayRequestContext ctx, Map<String, Object> update) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("sessionId", !sessionId.isEmpty() ? sessionId : ctx.getSessionId());
        params.put("update", update);
        return params;
    }

    private static String strOrEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> m) {
            return new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) m);
        }
        return new LinkedHashMap<>();
    }

    private static String hex12() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    /** @return the ws associated with this context (mirrors Python's client_ws field). */
    public static Object getClientWs(GatewayRequestContext ctx) {
        return ctx.clientWs;
    }

    /** Set the ws associated with this context. */
    public static void setClientWs(GatewayRequestContext ctx, Object ws) {
        ctx.clientWs = ws;
    }
}
