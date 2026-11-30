/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.protocol.acp;

import java.io.BufferedReader;
import java.io.PrintStream;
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
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.e2a.E2AProvenance;
import com.openjiuwen.swarm.common.e2a.E2AResponse;
import com.openjiuwen.swarm.common.e2a.E2AConstants;
import com.openjiuwen.swarm.common.e2a.Adapters;
import com.openjiuwen.swarm.common.e2a.acp.AcpProtocol;
import com.openjiuwen.swarm.common.e2a.acp.AcpSessionUpdateState;
import com.openjiuwen.swarm.common.e2a.acp.AcpSessionUpdates;
import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.Mode;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.gateway.channel_manager.BaseChannel;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;

/**
 * ACP stdio channel — reads JSON-RPC/E2A from stdin, writes E2AResponse/JSON-RPC to stdout.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.protocol.acp.acp_connect.AcpChannel}.
 *
 * <p>Inbound: one JSON per stdin line, supporting {@link E2AEnvelope} or ACP JSON-RPC requests.
 * Outbound: one {@link E2AResponse} JSON per stdout line (e2a mode) or raw JSON-RPC frames (jsonrpc mode).
 * Maps ACP {@code session/prompt} → internal {@code chat.send}.
 *
 * <p>The stdio run loop and Gateway WebSocket connection are not connected. Message mapping
 * and JSON-RPC dispatch can be used independently.
 *
 * @since 0.2.0
 */
public class AcpChannel extends BaseChannel {

    private static final Logger LOG = LoggerFactory.getLogger(AcpChannel.class);

    private static final double STDIN_EOF_GRACE_SECONDS = 5.0;
    private static final double PROMPT_IDLE_FINALIZE_SECONDS = 3.0;
    private static final double ACP_PENDING_RPC_TIMEOUT_SECONDS = 60.0;

    {
        name = "acp";
    }

    /** Per-prompt mutable state for the stdio channel (mirrors Python's _AcpRequestContext). */
    public static final class AcpRequestContext implements AcpSessionUpdateState {
        private Object jsonrpcId;
        private String method;
        private String responseMode = "e2a";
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
        private int sequence;
        private volatile ScheduledFuture<?> idleFinalizeTask;

        public AcpRequestContext(Object jsonrpcId, String method) {
            this.jsonrpcId = jsonrpcId;
            this.method = method;
        }

        public Object getJsonrpcId() { return jsonrpcId; }
        public void setJsonrpcId(Object jsonrpcId) { this.jsonrpcId = jsonrpcId; }
        public String getMethod() { return method; }
        public void setMethod(String method) { this.method = method; }
        public String getResponseMode() { return responseMode; }
        public void setResponseMode(String responseMode) { this.responseMode = responseMode; }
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
        public int getSequence() { return sequence; }
        public int incrementSequence() { return ++sequence; }
        public ScheduledFuture<?> getIdleFinalizeTask() { return idleFinalizeTask; }
        public void setIdleFinalizeTask(ScheduledFuture<?> task) { this.idleFinalizeTask = task; }
    }

    private final AcpChannelConfig config;
    private final String gatewayUrl;
    private final PrintStream stdout;
    private final ScheduledExecutorService scheduler;
    private volatile Consumer<Message> onMessageCb;
    private final Map<String, AcpRequestContext> requestCtx = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> sessionCtx = new ConcurrentHashMap<>();
    private final Map<String, String> activePromptRequestBySession = new ConcurrentHashMap<>();
    private final Set<String> knownSessions = ConcurrentHashMap.newKeySet();
    // value: [session_id, created_at_millis]
    private final Map<String, Object[]> pendingClientRpcSessionById = new ConcurrentHashMap<>();
    private volatile Object gatewayWs;
    private volatile Thread gatewayReaderThread;

    /**
     * @param config     ACP channel config
     * @param router     message router (nullable — channel may forward to gateway ws)
     * @param gatewayUrl gateway WebSocket URL (nullable)
     * @param stdout     output stream for JSON-RPC / E2A responses
     * @param scheduler  scheduled executor for idle-finalize timers
     * @since 0.2.0
     */
    public AcpChannel(AcpChannelConfig config, RobotMessageRouter router,
            String gatewayUrl, PrintStream stdout, ScheduledExecutorService scheduler) {
        super(config, router);
        this.config = config;
        this.gatewayUrl = gatewayUrl;
        this.stdout = stdout != null ? stdout : System.out;
        this.scheduler = scheduler;
    }

    /** @return the channel id. */
    public String getChannelId() {
        String cid = config.getChannelId();
        if (cid != null && !cid.strip().isEmpty()) return cid.strip();
        return name;
    }

    /**
     * Register a message callback (mirrors Python {@code on_message}).
     *
     * @param callback invoked for each inbound message
     * @since 0.2.0
     */
    public void onMessage(Consumer<Message> callback) {
        this.onMessageCb = callback;
    }

    /**
     * Initialize the ACP channel. The blocking stdin loop is not connected yet.
     *
     * @since 0.2.0
     */
    @Override
    public CompletableFuture<Void> start() {
        if (running) return CompletableFuture.completedFuture(null);
        running = true;
        if (onMessageCb == null && gatewayUrl != null) {
            // TODO: Establish the Gateway WebSocket connection.
            LOG.warn("[ACP] gateway connection not yet implemented");
        }
        LOG.info("[ACP] stdio channel started (stub)");
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Stop the channel and clean up all pending contexts.
     *
     * @since 0.2.0
     */
    @Override
    public CompletableFuture<Void> stop() {
        running = false;
        for (String requestId : new ArrayList<>(requestCtx.keySet())) {
            clearRequestContext(requestId);
        }
        pendingClientRpcSessionById.clear();
        // TODO: Close the Gateway WebSocket connection.
        LOG.info("[ACP] stopped");
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Deliver a response message to stdout (mirrors Python {@code send}).
     *
     * @param msg outbound message
     * @since 0.2.0
     */
    @Override
    public CompletableFuture<Void> send(Message msg) {
        String msgId = msg.getId() != null ? String.valueOf(msg.getId()) : "";
        AcpRequestContext ctx = requestCtx.get(msgId);
        if (ctx == null) {
            LOG.debug("[ACP] skip outbound without request context: id={}", msg.getId());
            return CompletableFuture.completedFuture(null);
        }
        if ("jsonrpc".equals(ctx.getResponseMode())) {
            boolean isFinal = sendJsonrpcMessage(msg, ctx);
            if (isFinal) clearRequestContext(msgId);
            return CompletableFuture.completedFuture(null);
        }
        E2AResponse response = messageToE2aResponse(msg, ctx);
        if (response == null) {
            return CompletableFuture.completedFuture(null);
        }
        writeResponse(response);
        if (response.isFinalResponse()) {
            clearRequestContext(msgId);
        }
        return CompletableFuture.completedFuture(null);
    }

    // ── raw line dispatch ────────────────────────────────

    /**
     * Handle a parsed stdin JSON line.
     *
     * @param data parsed JSON object
     * @since 0.2.0
     */
    @SuppressWarnings("unchecked")
    public void handleRawLine(Map<String, Object> data) {
        try {
            if (isJsonrpcRequest(data)) {
                handleJsonrpcRequest(data);
            } else if (isJsonrpcResponse(data)) {
                handleJsonrpcResponse(data);
            } else {
                E2AEnvelope env = parseEnvelope(data);
                Message msg = envelopeToMessage(env);
                AcpRequestContext ctx = new AcpRequestContext(env.getJsonrpcId(), env.getMethod());
                ctx.setResponseMode("e2a");
                ctx.setSessionId(msg.getSessionId());
                String requestId = msg.getId();
                requestCtx.put(requestId, ctx);
                dispatchMessage(msg);
            }
        } catch (Exception e) {
            LOG.error("[ACP] stdio inbound failed: {}", e.getMessage(), e);
            E2AResponse errorResponse = new E2AResponse();
            errorResponse.setResponseId("acp-err-" + hex8());
            errorResponse.setFinalResponse(true);
            errorResponse.setStatus(E2AConstants.E2A_RESPONSE_STATUS_FAILED);
            errorResponse.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_ACP_JSONRPC_ERROR);
            errorResponse.setProvenance(provenance("stdio_error"));
            errorResponse.setChannel(getChannelId());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("code", -32603);
            body.put("message", e.getMessage());
            errorResponse.setBody(body);
            writeResponse(errorResponse);
        }
    }

    // ── JSON-RPC request dispatch (stdio) ───────────────

    private void handleJsonrpcRequest(Map<String, Object> data) {
        Object rpcId = data.get("id");
        String method = strOrEmpty(data.get("method")).strip();
        Map<String, Object> params = data.get("params") instanceof Map<?, ?> pm
                ? asMap(pm) : new LinkedHashMap<>();
        try {
            switch (method) {
                case "initialize":
                    writeJsonrpcResult(rpcId, AcpProtocol.buildAcpInitializeResult());
                    notifyAgentInitialize(params);
                    break;
                case "session/new":
                    handleJsonrpcSessionNew(rpcId, params);
                    break;
                case "session/prompt":
                    handleJsonrpcSessionPrompt(rpcId, params);
                    break;
                case "session/cancel":
                    handleJsonrpcSessionCancel(rpcId, params);
                    break;
                case "session/list":
                    writeJsonrpcResult(rpcId,
                            AcpProtocol.buildAcpSessionListResult(new ArrayList<>(knownSessions)));
                    break;
                case "session/load":
                    writeJsonrpcError(rpcId, -32601, "Method not supported by agent capabilities: session/load");
                    break;
                default:
                    writeJsonrpcError(rpcId, -32601, "Method not found: " + method);
            }
        } catch (IllegalArgumentException e) {
            writeJsonrpcError(rpcId, -32602, e.getMessage());
        } catch (Exception e) {
            LOG.error("[ACP] JSON-RPC handler failed: method={}", method, e);
            writeJsonrpcError(rpcId, -32603, e.getMessage());
        }
    }

    private void handleJsonrpcSessionNew(Object rpcId, Map<String, Object> params) {
        String sessionId = strOrEmpty(params.get("sessionId")).strip();
        if (sessionId.isEmpty()) sessionId = "acp_" + hex12();
        knownSessions.add(sessionId);
        sessionCtx.put(sessionId, new LinkedHashMap<>(params));
        writeJsonrpcResult(rpcId, AcpProtocol.buildAcpSessionNewResult(sessionId));
    }

    @SuppressWarnings("unchecked")
    private void handleJsonrpcSessionPrompt(Object rpcId, Map<String, Object> params) {
        String sessionId = strOrEmpty(params.get("sessionId")).strip();
        if (sessionId.isEmpty()) throw new IllegalArgumentException("sessionId is required");
        knownSessions.add(sessionId);
        String text = extractPromptText(params);
        if (text.isEmpty()) throw new IllegalArgumentException("prompt is required");
        // Ensure params["prompt"] is a list of text parts
        if (!(params.get("prompt") instanceof List<?>)) {
            List<Map<String, Object>> promptList = new ArrayList<>();
            Map<String, Object> textPart = new LinkedHashMap<>();
            textPart.put("type", "text");
            textPart.put("text", text);
            promptList.add(textPart);
            params.put("prompt", promptList);
        }
        // Merge stored session context
        Map<String, Object> stored = sessionCtx.get(sessionId);
        if (stored != null) {
            for (Map.Entry<String, Object> e : stored.entrySet()) {
                params.putIfAbsent(e.getKey(), e.getValue());
            }
        }
        E2AEnvelope env = Adapters.envelopeFromAcpJsonrpc("session/prompt", params, rpcId, sessionId, getChannelId(),
                null, null, null);
        env.setRequestId("acp_" + hex12());
        env.setStream(true);
        Message msg = envelopeToMessage(env);
        AcpRequestContext ctx = new AcpRequestContext(rpcId, "session/prompt");
        ctx.setResponseMode("jsonrpc");
        ctx.setSessionId(sessionId);
        ctx.setUserMessageId(strOrEmpty(params.get("messageId")).strip());
        String requestId = msg.getId();
        requestCtx.put(requestId, ctx);
        activePromptRequestBySession.put(sessionId, requestId);
        dispatchMessage(msg);
    }

    private void handleJsonrpcSessionCancel(Object rpcId, Map<String, Object> params) {
        String sessionId = strOrEmpty(params.get("sessionId")).strip();
        if (sessionId.isEmpty()) throw new IllegalArgumentException("sessionId is required");
        Message msg = new Message();
        msg.setId("acp_cancel_" + hex12());
        msg.setType("req");
        msg.setChannelId(getChannelId());
        msg.setSessionId(sessionId);
        msg.setParams(new LinkedHashMap<>());
        msg.setTimestamp(System.currentTimeMillis() / 1000.0);
        msg.setOk(true);
        msg.setReqMethod(ReqMethod.CHAT_CANCEL);
        msg.setStream(false);
        Map<String, Object> metadata = new LinkedHashMap<>();
        Map<String, Object> acpMeta = new LinkedHashMap<>();
        acpMeta.put("jsonrpc_id", rpcId);
        acpMeta.put("method", "session/cancel");
        metadata.put("acp", acpMeta);
        msg.setMetadata(metadata);
        dispatchMessage(msg);
        finalizeSessionPrompts(sessionId, "cancelled");
        writeJsonrpcResult(rpcId, null);
    }

    private void notifyAgentInitialize(Map<String, Object> params) {
        try {
            Message msg = new Message();
            msg.setId("acp_init_" + hex12());
            msg.setType("req");
            msg.setChannelId(getChannelId());
            msg.setSessionId(config.getDefaultSessionId());
            msg.setParams(new LinkedHashMap<>(params));
            msg.setTimestamp(System.currentTimeMillis() / 1000.0);
            msg.setOk(true);
            msg.setReqMethod(ReqMethod.INITIALIZE);
            msg.setStream(false);
            Map<String, Object> metadata = new LinkedHashMap<>();
            Map<String, Object> acpMeta = new LinkedHashMap<>();
            acpMeta.put("method", "initialize");
            metadata.put("acp", acpMeta);
            msg.setMetadata(metadata);
            dispatchMessage(msg);
        } catch (Exception e) {
            LOG.debug("[ACP] notify_agent_initialize error: {}", e.getMessage());
        }
    }

    // ── JSON-RPC response dispatch (tool-call replies) ───

    private void handleJsonrpcResponse(Map<String, Object> data) {
        String jsonrpcId = strOrEmpty(data.get("id")).strip();
        Object[] pending = pendingClientRpcSessionById.remove(jsonrpcId);
        if (pending == null || pending.length < 1) {
            LOG.info("[ACP] ignoring unknown/late client rpc response: jsonrpc_id={}", jsonrpcId);
            return;
        }
        String sessionId = strOrEmpty(pending[0]).strip();
        Message msg = Adapters.buildAcpToolResponseMessage(jsonrpcId, data, sessionId, getChannelId());
        dispatchMessage(msg);
        maybeFinalizeDeferredPrompts(sessionId);
    }

    // ── envelope conversion ──────────────────────────────

    private E2AEnvelope parseEnvelope(Map<String, Object> data) {
        E2AEnvelope env = E2AEnvelope.fromDict(data);
        if (env.getRequestId() == null || env.getRequestId().isEmpty()) {
            env.setRequestId("acp_" + hex12());
        }
        if (env.getChannel() == null || env.getChannel().isEmpty()) {
            env.setChannel(getChannelId());
        }
        return env;
    }

    private Message envelopeToMessage(E2AEnvelope env) {
        String sessionId = env.getSessionId();
        if (sessionId == null || sessionId.isEmpty()) {
            Object sidParam = env.getParams() != null ? env.getParams().get("session_id") : null;
            if (sidParam instanceof String s && !s.isEmpty()) {
                sessionId = s;
            } else {
                sessionId = config.getDefaultSessionId();
            }
        }
        ReqMethod reqMethod = parseReqMethod(env.getMethod());
        Map<String, Object> params = env.getParams() != null ? new LinkedHashMap<>(env.getParams()) : new LinkedHashMap<>();
        if ("session/prompt".equals(env.getMethod())) {
            String text = extractPromptText(params);
            if (text.isEmpty()) throw new IllegalArgumentException("Unsupported method: " + env.getMethod());
            params.put("query", text);
            reqMethod = ReqMethod.CHAT_SEND;
        } else if (reqMethod == null) {
            throw new IllegalArgumentException("Unsupported method: " + env.getMethod());
        }
        if (reqMethod == ReqMethod.CHAT_SEND && !params.containsKey("query")) {
            params.put("query", "");
        }
        Message msg = new Message();
        msg.setId(env.getRequestId());
        msg.setType("req");
        msg.setChannelId(getChannelId());
        msg.setSessionId(sessionId);
        msg.setParams(params);
        msg.setTimestamp(System.currentTimeMillis() / 1000.0);
        msg.setOk(true);
        msg.setReqMethod(reqMethod);
        boolean isStream = env.isStream() || reqMethod == ReqMethod.CHAT_SEND;
        msg.setStream(isStream);
        Map<String, Object> metadata = new LinkedHashMap<>();
        Map<String, Object> acpMeta = new LinkedHashMap<>();
        acpMeta.put("jsonrpc_id", env.getJsonrpcId());
        acpMeta.put("method", env.getMethod());
        metadata.put("acp", acpMeta);
        if (config.getMetadata() != null) {
            metadata.putAll(config.getMetadata());
        }
        msg.setMetadata(metadata);
        return msg;
    }

    // ── e2a response conversion ────────────────────────

    private E2AResponse messageToE2aResponse(Message msg, AcpRequestContext ctx) {
        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm
                ? asMap(pm) : new LinkedHashMap<>();
        int seq = ctx.incrementSequence();
        EventType eventType = msg.getEventType();

        // CHAT_DELTA → streaming chunk
        if ("event".equals(msg.getType()) && eventType == EventType.CHAT_DELTA) {
            E2AResponse resp = new E2AResponse();
            resp.setResponseId(msg.getId() + ":" + seq);
            resp.setRequestId(msg.getId());
            resp.setFinalResponse(false);
            resp.setStatus(E2AConstants.E2A_RESPONSE_STATUS_IN_PROGRESS);
            resp.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_E2A_CHUNK);
            resp.setStream(true);
            resp.setProvenance(provenance("e2a_chunk"));
            resp.setChannel(getChannelId());
            resp.setSessionId(ctx.getSessionId());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("event_type", "chat.delta");
            body.put("delta_kind", "reasoning".equals(strOrEmpty(payload.get("source_chunk_type"))) ? "reasoning" : "text");
            body.put("delta", payload.get("delta"));
            body.put("payload", payload);
            resp.setBody(body);
            return resp;
        }

        // CHAT_ERROR → final failed
        if ("event".equals(msg.getType()) && eventType == EventType.CHAT_ERROR) {
            E2AResponse resp = new E2AResponse();
            resp.setResponseId(msg.getId() + ":" + seq);
            resp.setRequestId(msg.getId());
            resp.setFinalResponse(true);
            resp.setStatus(E2AConstants.E2A_RESPONSE_STATUS_FAILED);
            resp.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_ACP_JSONRPC_ERROR);
            resp.setProvenance(provenance("error"));
            resp.setChannel(getChannelId());
            resp.setSessionId(ctx.getSessionId());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("code", -32603);
            String errorMsg = strOrEmpty(payload.get("error"));
            if (errorMsg.isEmpty()) errorMsg = strOrEmpty(payload.get("content"));
            if (errorMsg.isEmpty()) errorMsg = "Agent error";
            body.put("message", errorMsg);
            resp.setBody(body);
            return resp;
        }

        // CHAT_FINAL → final succeeded
        if ("event".equals(msg.getType()) && eventType == EventType.CHAT_FINAL) {
            E2AResponse resp = new E2AResponse();
            resp.setResponseId(msg.getId() + ":" + seq);
            resp.setRequestId(msg.getId());
            resp.setFinalResponse(true);
            resp.setStatus(E2AConstants.E2A_RESPONSE_STATUS_SUCCEEDED);
            resp.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_ACP_PROMPT_RESULT);
            resp.setProvenance(provenance("final"));
            resp.setChannel(getChannelId());
            resp.setSessionId(ctx.getSessionId());
            Map<String, Object> body = new LinkedHashMap<>(payload);
            body.put("session_id", ctx.getSessionId());
            resp.setBody(body);
            return resp;
        }

        // Generic event → session update
        if ("event".equals(msg.getType())) {
            Map<String, Object> update = AcpSessionUpdates.buildAcpSessionUpdate(msg, payload, ctx);
            if (update != null) {
                E2AResponse resp = new E2AResponse();
                resp.setResponseId(msg.getId() + ":" + seq);
                resp.setRequestId(msg.getId());
                resp.setFinalResponse(false);
                resp.setStatus(E2AConstants.E2A_RESPONSE_STATUS_IN_PROGRESS);
                resp.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_ACP_SESSION_UPDATE);
                resp.setStream(true);
                resp.setProvenance(provenance("session_update"));
                resp.setChannel(getChannelId());
                resp.setSessionId(ctx.getSessionId());
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("sessionId", ctx.getSessionId());
                body.put("update", update);
                resp.setBody(body);
                return resp;
            }
            // res ok with accepted=true → skip
            if ("res".equals(msg.getType()) && msg.isOk() && Boolean.TRUE.equals(payload.get("accepted"))) {
                return null;
            }
            // res ok → final succeeded
            if ("res".equals(msg.getType()) && msg.isOk()) {
                E2AResponse resp = new E2AResponse();
                resp.setResponseId(msg.getId() + ":" + seq);
                resp.setRequestId(msg.getId());
                resp.setFinalResponse(true);
                resp.setStatus(E2AConstants.E2A_RESPONSE_STATUS_SUCCEEDED);
                resp.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_ACP_PROMPT_RESULT);
                resp.setProvenance(provenance("res_ok"));
                resp.setChannel(getChannelId());
                resp.setSessionId(ctx.getSessionId());
                resp.setBody(new LinkedHashMap<>(payload));
                return resp;
            }
            // No update → skip auxiliary events
            return null;
        }

        // res ok → final
        if ("res".equals(msg.getType()) && msg.isOk()) {
            E2AResponse resp = new E2AResponse();
            resp.setResponseId(msg.getId() + ":" + seq);
            resp.setRequestId(msg.getId());
            resp.setFinalResponse(true);
            resp.setStatus(E2AConstants.E2A_RESPONSE_STATUS_SUCCEEDED);
            resp.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_ACP_PROMPT_RESULT);
            resp.setProvenance(provenance("res_ok"));
            resp.setChannel(getChannelId());
            resp.setSessionId(ctx.getSessionId());
            resp.setBody(new LinkedHashMap<>(payload));
            return resp;
        }

        // fallback → error
        E2AResponse resp = new E2AResponse();
        resp.setResponseId(msg.getId() + ":" + seq);
        resp.setRequestId(msg.getId());
        resp.setFinalResponse(true);
        resp.setStatus(E2AConstants.E2A_RESPONSE_STATUS_FAILED);
        resp.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_ACP_JSONRPC_ERROR);
        resp.setProvenance(provenance("fallback_error"));
        resp.setChannel(getChannelId());
        resp.setSessionId(ctx.getSessionId());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", -32603);
        body.put("message", "Unexpected message");
        resp.setBody(body);
        return resp;
    }

    // ── jsonrpc-mode outbound ───────────────────────────

    private boolean sendJsonrpcMessage(Message msg, AcpRequestContext ctx) {
        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm
                ? asMap(pm) : new LinkedHashMap<>();
        String sessionId = strOrEmpty(msg.getSessionId());
        String effectiveSid = !sessionId.isEmpty() ? sessionId : ctx.getSessionId();
        EventType eventType = msg.getEventType();

        // CHAT_DELTA
        if ("event".equals(msg.getType()) && eventType == EventType.CHAT_DELTA) {
            Map<String, Object> update = AcpSessionUpdates.buildAcpSessionUpdate(msg, payload, ctx);
            if (update == null) return false;
            markStreamActivity(ctx);
            writeAcpSessionUpdate(effectiveSid, update);
            Map<String, Object> usageUpdate = AcpSessionUpdates.buildAcpUsageUpdate(payload);
            if (usageUpdate != null) writeAcpSessionUpdate(effectiveSid, usageUpdate);
            return false;
        }

        // Other streaming events
        if ("event".equals(msg.getType()) && (eventType == EventType.CHAT_REASONING
                || eventType == EventType.CHAT_TOOL_CALL
                || eventType == EventType.CHAT_TOOL_UPDATE
                || eventType == EventType.CHAT_TOOL_RESULT
                || eventType == EventType.TODO_UPDATED
                || eventType == EventType.CHAT_SUBTASK_UPDATE)) {
            Map<String, Object> update = AcpSessionUpdates.buildAcpSessionUpdate(msg, payload, ctx);
            if (update == null) return false;
            markStreamActivity(ctx);
            writeAcpSessionUpdate(effectiveSid, update);
            return false;
        }

        // CHAT_FINAL
        if ("event".equals(msg.getType()) && eventType == EventType.CHAT_FINAL) {
            ctx.setSawChatFinal(true);
            Map<String, Object> finalUpdate = AcpSessionUpdates.buildAcpFinalTextUpdate(payload, ctx);
            if (finalUpdate != null) writeAcpSessionUpdate(effectiveSid, finalUpdate);
            Map<String, Object> usageUpdate = AcpSessionUpdates.buildAcpUsageUpdate(payload);
            if (usageUpdate != null) writeAcpSessionUpdate(effectiveSid, usageUpdate);
            if (ctx.isSawProcessingIdle()) {
                if (sessionHasPendingClientRpcs(effectiveSid)) {
                    ctx.setPendingStopReason("end_turn");
                    return false;
                }
                cancelIdleFinalizeTask(ctx);
                writeJsonrpcResult(ctx.getJsonrpcId(),
                        AcpProtocol.buildAcpPromptResult("end_turn", ctx.getUserMessageId()));
                return true;
            }
            cancelIdleFinalizeTask(ctx);
            return false;
        }

        // CHAT_ERROR
        if ("event".equals(msg.getType()) && eventType == EventType.CHAT_ERROR) {
            cancelIdleFinalizeTask(ctx);
            String errorMsg = strOrEmpty(payload.get("error"));
            if (errorMsg.isEmpty()) errorMsg = strOrEmpty(payload.get("content"));
            if (errorMsg.isEmpty()) errorMsg = "Agent error";
            writeJsonrpcError(ctx.getJsonrpcId(), -32603, errorMsg);
            return true;
        }

        // CHAT_INTERRUPT_RESULT
        if ("event".equals(msg.getType()) && eventType == EventType.CHAT_INTERRUPT_RESULT) {
            cancelIdleFinalizeTask(ctx);
            writeJsonrpcResult(ctx.getJsonrpcId(),
                    AcpProtocol.buildAcpPromptResult("cancelled", ctx.getUserMessageId()));
            return true;
        }

        // CHAT_PROCESSING_STATUS
        if ("event".equals(msg.getType()) && eventType == EventType.CHAT_PROCESSING_STATUS) {
            Map<String, Object> update = AcpSessionUpdates.buildAcpSessionUpdate(msg, payload, ctx);
            if (update != null) writeAcpSessionUpdate(effectiveSid, update);
            if (Boolean.FALSE.equals(payload.get("is_processing"))) {
                ctx.setSawProcessingIdle(true);
                if (sessionHasPendingClientRpcs(effectiveSid)) {
                    ctx.setPendingStopReason("end_turn");
                    return false;
                }
                if (shouldWaitForFinalTextBeforeEndTurn(ctx)) {
                    scheduleIdleFinalize(msg.getId(), ctx);
                    return false;
                }
                cancelIdleFinalizeTask(ctx);
                writeJsonrpcResult(ctx.getJsonrpcId(),
                        AcpProtocol.buildAcpPromptResult("end_turn", ctx.getUserMessageId()));
                return true;
            }
            if (Boolean.TRUE.equals(payload.get("is_processing"))) {
                ctx.setSawProcessingIdle(false);
                cancelIdleFinalizeTask(ctx);
            }
            return false;
        }

        // res ok (not accepted) → end_turn
        if ("res".equals(msg.getType()) && msg.isOk()) {
            cancelIdleFinalizeTask(ctx);
            writeJsonrpcResult(ctx.getJsonrpcId(),
                    AcpProtocol.buildAcpPromptResult("end_turn", ctx.getUserMessageId()));
            return true;
        }

        // fallback
        cancelIdleFinalizeTask(ctx);
        writeJsonrpcError(ctx.getJsonrpcId(), -32603, "Unexpected message");
        return true;
    }

    // ── stdout writers ───────────────────────────────────

    private void writeResponse(E2AResponse response) {
        try {
            String json = Json.MAPPER.writeValueAsString(response.toDict());
            stdout.println(json);
            stdout.flush();
        } catch (Exception e) {
            LOG.error("[ACP] write_response failed: {}", e.getMessage());
        }
    }

    private void writeJsonrpcResult(Object rpcId, Object result) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("jsonrpc", "2.0");
        frame.put("id", rpcId);
        frame.put("result", result);
        writeJsonrpcLine(frame);
    }

    private void writeJsonrpcError(Object rpcId, int code, String message) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("jsonrpc", "2.0");
        frame.put("id", rpcId);
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        frame.put("error", error);
        writeJsonrpcLine(frame);
    }

    private void writeAcpSessionUpdate(String sessionId, Map<String, Object> update) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("sessionId", sessionId);
        params.put("update", update);
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("jsonrpc", "2.0");
        frame.put("method", "session/update");
        frame.put("params", params);
        writeJsonrpcLine(frame);
    }

    private void writeJsonrpcLine(Map<String, Object> frame) {
        try {
            stdout.println(Json.MAPPER.writeValueAsString(frame));
            stdout.flush();
        } catch (Exception e) {
            LOG.error("[ACP] write_jsonrpc failed: {}", e.getMessage());
        }
    }

    // ── context management ───────────────────────────────

    private void dispatchMessage(Message msg) {
        if (onMessageCb != null) {
            onMessageCb.accept(msg);
        } else if (bus != null) {
            bus.routeUserMessage(msg);
        } else if (gatewayUrl != null) {
            // TODO: Send the request through the Gateway WebSocket.
            LOG.warn("[ACP] dispatch_message: no callback, no bus, gateway ws not implemented");
        } else {
            LOG.warn("[ACP] dispatch_message: no dispatch target available");
        }
    }

    private void clearRequestContext(String requestId) {
        AcpRequestContext ctx = requestCtx.remove(requestId);
        if (ctx != null) {
            cancelIdleFinalizeTask(ctx);
        }
        // Remove session→request mapping if it pointed here
        for (Map.Entry<String, String> e : activePromptRequestBySession.entrySet()) {
            if (requestId.equals(e.getValue())) {
                activePromptRequestBySession.remove(e.getKey());
                break;
            }
        }
    }

    private boolean sessionHasPendingClientRpcs(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        for (Object[] entry : pendingClientRpcSessionById.values()) {
            if (entry != null && entry.length >= 1 && sessionId.equals(strOrEmpty(entry[0]).strip())) {
                return true;
            }
        }
        return false;
    }

    private List<String> collectFinalizableRequestIds(String sessionId) {
        List<String> result = new ArrayList<>();
        for (Map.Entry<String, AcpRequestContext> e : requestCtx.entrySet()) {
            AcpRequestContext ctx = e.getValue();
            if ("jsonrpc".equals(ctx.getResponseMode()) && sessionId.equals(ctx.getSessionId())
                    && ctx.getPendingStopReason() != null) {
                result.add(e.getKey());
            }
        }
        return result;
    }

    private void maybeFinalizeDeferredPrompts(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return;
        if (sessionHasPendingClientRpcs(sessionId)) return;
        for (String requestId : collectFinalizableRequestIds(sessionId)) {
            AcpRequestContext ctx = requestCtx.get(requestId);
            if (ctx == null) continue;
            ctx.setPendingStopReason(null);
            if (shouldWaitForFinalTextBeforeEndTurn(ctx)) {
                scheduleIdleFinalize(requestId, ctx);
            } else {
                writeJsonrpcResult(ctx.getJsonrpcId(),
                        AcpProtocol.buildAcpPromptResult("end_turn", ctx.getUserMessageId()));
                clearRequestContext(requestId);
            }
        }
    }

    private void scheduleIdleFinalize(String requestId, AcpRequestContext ctx) {
        cancelIdleFinalizeTask(ctx);
        if (scheduler == null) return;
        ScheduledFuture<?> task = scheduler.schedule(
                () -> idleFinalizeAfterTimeout(requestId),
                (long) (PROMPT_IDLE_FINALIZE_SECONDS * 1000), TimeUnit.MILLISECONDS);
        ctx.setIdleFinalizeTask(task);
    }

    private void idleFinalizeAfterTimeout(String requestId) {
        AcpRequestContext ctx = requestCtx.get(requestId);
        if (ctx == null) return;
        if (!"jsonrpc".equals(ctx.getResponseMode())) return;
        if (sessionHasPendingClientRpcs(ctx.getSessionId())) {
            ctx.setPendingStopReason("end_turn");
            return;
        }
        writeJsonrpcResult(ctx.getJsonrpcId(),
                AcpProtocol.buildAcpPromptResult("end_turn", ctx.getUserMessageId()));
        clearRequestContext(requestId);
    }

    private void finalizeSessionPrompts(String sessionId, String stopReason) {
        for (String requestId : new ArrayList<>(requestCtx.keySet())) {
            AcpRequestContext ctx = requestCtx.get(requestId);
            if (ctx != null && "jsonrpc".equals(ctx.getResponseMode()) && sessionId.equals(ctx.getSessionId())) {
                writeJsonrpcResult(ctx.getJsonrpcId(),
                        AcpProtocol.buildAcpPromptResult(stopReason, ctx.getUserMessageId()));
                clearRequestContext(requestId);
            }
        }
    }

    private void sweepStalePending() {
        long now = System.currentTimeMillis();
        Set<String> affectedSessions = new java.util.HashSet<>();
        for (Map.Entry<String, Object[]> e : pendingClientRpcSessionById.entrySet()) {
            Object[] entry = e.getValue();
            if (entry != null && entry.length >= 2 && (now - (long) entry[1]) > ACP_PENDING_RPC_TIMEOUT_SECONDS * 1000) {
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

    // ── static helpers ───────────────────────────────────

    public static boolean isJsonrpcRequest(Map<String, Object> data) {
        return "2.0".equals(strOrEmpty(data.get("jsonrpc")))
                && data.get("method") instanceof String;
    }

    public static boolean isJsonrpcResponse(Map<String, Object> data) {
        return "2.0".equals(strOrEmpty(data.get("jsonrpc")))
                && !strOrEmpty(data.get("id")).isEmpty()
                && !(data.get("method") instanceof String)
                && (data.containsKey("result") || data.containsKey("error"));
    }

    public static String extractPromptText(Map<String, Object> params) {
        Object prompt = params.get("prompt");
        if (prompt instanceof List<?> list) {
            List<String> texts = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> m && "text".equals(m.get("type"))) {
                    Object text = m.get("text");
                    if (text instanceof String s && !s.isEmpty()) texts.add(s);
                }
            }
            if (!texts.isEmpty()) return String.join("\n", texts);
        }
        for (String key : new String[]{"content", "query", "text"}) {
            Object val = params.get(key);
            if (val instanceof String s && !s.strip().isEmpty()) return s.strip();
        }
        return "";
    }

    private static ReqMethod parseReqMethod(String method) {
        if (method == null) return null;
        for (ReqMethod rm : ReqMethod.values()) {
            if (rm.value().equals(method)) return rm;
        }
        return null;
    }

    private E2AProvenance provenance(String kind) {
        E2AProvenance p = new E2AProvenance();
        p.setSourceProtocol(E2AConstants.E2A_SOURCE_PROTOCOL_E2A);
        p.setConverter("com.openjiuwen.swarm.gateway.channel_manager.protocol.acp.AcpChannel");
        p.setConvertedAt(java.time.Instant.now().toString());
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", kind);
        p.setDetails(details);
        return p;
    }

    // ── util ─────────────────────────────────────────────

    private static void cancelIdleFinalizeTask(AcpRequestContext ctx) {
        ScheduledFuture<?> task = ctx.getIdleFinalizeTask();
        if (task != null) {
            task.cancel(false);
            ctx.setIdleFinalizeTask(null);
        }
    }

    private static void markStreamActivity(AcpRequestContext ctx) {
        ctx.setSawProcessingIdle(false);
        cancelIdleFinalizeTask(ctx);
    }

    private static boolean shouldWaitForFinalTextBeforeEndTurn(AcpRequestContext ctx) {
        if (ctx.isSawChatFinal()) return false;
        return (ctx.getAssistantText() != null && !ctx.getAssistantText().isEmpty())
                || (ctx.getAssistantMessageId() != null && !ctx.getAssistantMessageId().isEmpty());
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

    private static String hex8() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private static String hex12() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
