/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.protocol.a2a;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.gateway.channel_manager.BaseChannel;
import com.openjiuwen.swarm.gateway.channel_manager.ChannelMetadata;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;

/**
 * A2A (Agent-to-Agent) protocol ingress channel.
 *
 * <p>HTTP server startup is not connected. The channel provides the A2A message mappings:
 * {@link #messageToText}, {@link #messageToA2aParts}, {@link #isTerminalMessage}, {@link #isCompletionSentinelText},
 * {@link #mapA2aPartsToParams}.
 *
 * <p>The dispatch mechanism ({@link #dispatchA2aRequest} → pending queue → {@link #send}):
 * an A2A request creates a pending entry, the message callback routes the inbound {@link Message}, and
 * {@link #send} delivers the response back to the waiting executor via a {@link LinkedBlockingQueue}.
 *
 * @since 0.2.0
 */
public class A2AChannel extends BaseChannel {

    private static final Logger LOG = LoggerFactory.getLogger(A2AChannel.class);

    {
        name = "a2a";
    }

    /** Pending A2A request: a queue that collects response messages for the executor. */
    static final class PendingA2ARequest {
        final LinkedBlockingQueue<Message> queue = new LinkedBlockingQueue<>();
    }

    /** A2A response part (text, url, data, raw + metadata). Simple POJO since the A2A SDK isn't ported. */
    public static final class A2APart {
        private String text;
        private String url;
        private String data;
        private String raw;
        private String filename;
        private String mediaType;

        public A2APart() {
        }

        public A2APart(String text) {
            this.text = text;
        }

        public String getText() { return text; }
        public void setText(String text) { this.text = text; }
        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getData() { return data; }
        public void setData(String data) { this.data = data; }
        public String getRaw() { return raw; }
        public void setRaw(String raw) { this.raw = raw; }
        public String getFilename() { return filename; }
        public void setFilename(String filename) { this.filename = filename; }
        public String getMediaType() { return mediaType; }
        public void setMediaType(String mediaType) { this.mediaType = mediaType; }
    }

    private final A2AChannelConfig config;
    private volatile Consumer<Message> onMessageCb;
    private final Map<String, PendingA2ARequest> pending = new ConcurrentHashMap<>();
    private volatile Object server; // uvicorn server (stub)
    private volatile Thread serverThread;

    /**
     * @param config A2A channel config
     * @param router message router
     * @since 0.2.0
     */
    public A2AChannel(A2AChannelConfig config, RobotMessageRouter router) {
        super(config, router);
        this.config = config;
    }

    /** @return the channel id (mirrors Python {@code channel_id} property). */
    public String getChannelId() {
        String cid = config.getChannelId();
        if (cid != null && !cid.strip().isEmpty()) {
            return cid.strip();
        }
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
     * Initialize the A2A channel. HTTP serving is not connected yet.
     *
     * @since 0.2.0
     */
    @Override
    public CompletableFuture<Void> start() {
        if (running) {
            return CompletableFuture.completedFuture(null);
        }
        if (!config.isEnabled()) {
            LOG.info("[A2AChannel] disabled by config");
            return CompletableFuture.completedFuture(null);
        }
        // TODO: Start the A2A JSON-RPC HTTP server.
        LOG.warn("[A2AChannel] start() not yet implemented (depends on A2A SDK / HTTP server)");
        running = true;
        LOG.info("[A2AChannel] started (stub): http://{}:{}{}", config.getHost(), config.getPort(), config.getRpcPath());
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Stop the A2A server and wake all pending executors.
     *
     * @since 0.2.0
     */
    @Override
    public CompletableFuture<Void> stop() {
        running = false;
        // TODO: Stop the A2A HTTP server.
        for (PendingA2ARequest p : pending.values()) {
            Message shutdownMsg = new Message();
            shutdownMsg.setId("a2a_shutdown");
            shutdownMsg.setType("event");
            shutdownMsg.setChannelId(getChannelId());
            shutdownMsg.setSessionId(null);
            shutdownMsg.setParams(new LinkedHashMap<>());
            shutdownMsg.setTimestamp(System.currentTimeMillis() / 1000.0);
            shutdownMsg.setOk(false);
            shutdownMsg.setEventType(EventType.CHAT_ERROR);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("error", "a2a channel stopped");
            payload.put("is_complete", true);
            shutdownMsg.setPayload(payload);
            p.queue.offer(shutdownMsg);
        }
        pending.clear();
        LOG.info("[A2AChannel] stopped");
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Deliver a response message to the pending executor (mirrors Python {@code send}).
     *
     * @param msg response message (matched by {@code msg.id} to a pending request)
     * @since 0.2.0
     */
    @Override
    public CompletableFuture<Void> send(Message msg) {
        String id = msg.getId() != null ? String.valueOf(msg.getId()) : null;
        if (id == null) {
            return CompletableFuture.completedFuture(null);
        }
        PendingA2ARequest p = pending.get(id);
        if (p == null) {
            return CompletableFuture.completedFuture(null);
        }
        p.queue.offer(msg);
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Dispatch an A2A request through the message callback and return the pending handle.
     *
     * @param requestId request id (maps to A2A task_id)
     * @param sessionId session id (maps to A2A context_id)
     * @param query    user query text
     * @param files    optional file metadata list
     * @param metadata optional metadata map
     * @return the pending request handle
     * @since 0.2.0
     */
    public PendingA2ARequest dispatchA2aRequest(String requestId, String sessionId,
            String query, List<Map<String, Object>> files, Map<String, Object> metadata) {
        if (onMessageCb == null) {
            throw new IllegalStateException("A2AChannel on_message callback is not set");
        }
        PendingA2ARequest p = new PendingA2ARequest();
        pending.put(requestId, p);
        String sid = sessionId != null && !sessionId.isEmpty() ? sessionId : "a2a_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Message msg = new Message();
        msg.setId(requestId);
        msg.setType("req");
        msg.setChannelId(getChannelId());
        msg.setSessionId(sid);
        msg.setParams(buildRequestParams(query, files));
        msg.setTimestamp(System.currentTimeMillis() / 1000.0);
        msg.setOk(true);
        msg.setReqMethod(ReqMethod.CHAT_SEND);
        msg.setStream(true);
        if (metadata != null) {
            msg.setMetadata(new LinkedHashMap<>(metadata));
        }
        onMessageCb.accept(msg);
        return p;
    }

    /**
     * Remove a pending request entry after the executor finishes.
     *
     * @param requestId request id
     * @since 0.2.0
     */
    public void clearPendingRequest(String requestId) {
        pending.remove(requestId);
    }

    // Static message mapping

    /**
     * Extract readable text from a response message (mirrors Python {@code message_to_text}).
     *
     * @param msg response message
     * @return text content
     * @since 0.2.0
     */
    public static String messageToText(Message msg) {
        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm
                ? asMap(pm) : new LinkedHashMap<>();
        if ("event".equals(msg.getType()) && EventType.CHAT_ERROR.equals(msg.getEventType())) {
            Object error = payload.get("error");
            if (error == null) error = payload.get("content");
            return error != null ? String.valueOf(error) : "agent request failed";
        }
        if (payload.containsKey("content")) {
            return strOrEmpty(payload.get("content"));
        }
        if (!payload.isEmpty()) {
            return String.valueOf(payload);
        }
        return "";
    }

    /**
     * Map an internal message to A2A response parts (mirrors Python {@code message_to_a2a_parts}).
     *
     * @param msg            response message
     * @param fallbackToText if {@code true}, fall back to a single text part when no parts are produced
     * @return list of A2A parts
     * @since 0.2.0
     */
    public static List<A2APart> messageToA2aParts(Message msg, boolean fallbackToText) {
        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm
                ? asMap(pm) : new LinkedHashMap<>();
        List<A2APart> parts = new ArrayList<>();

        // Error responses: keep readable
        if ("event".equals(msg.getType()) && EventType.CHAT_ERROR.equals(msg.getEventType())) {
            Object error = payload.get("error");
            if (error == null) error = payload.get("content");
            String errorText = error != null ? String.valueOf(error) : "agent request failed";
            parts.add(new A2APart(errorText));
            return parts;
        }

        Object content = payload.get("content");
        if (content instanceof String s && !s.strip().isEmpty()) {
            String normalized = s.strip();
            if (!isCompletionSentinelText(normalized)) {
                parts.add(new A2APart(normalized));
            }
        } else if (content != null && !(content instanceof Map<?, ?>) && !(content instanceof List<?>)) {
            parts.add(new A2APart(String.valueOf(content)));
        }

        Object result = payload.get("result");
        if (result instanceof String s && !s.strip().isEmpty()) {
            String normalized = s.strip();
            if (!isCompletionSentinelText(normalized)) {
                parts.add(new A2APart(normalized));
            }
        }

        // Surface tool events in stream mode
        if (EventType.CHAT_TOOL_CALL.equals(msg.getEventType()) && payload.get("tool_call") instanceof Map<?, ?>) {
            Map<?, ?> toolCall = (Map<?, ?>) payload.get("tool_call");
            String toolName = strOrEmpty(toolCall.get("name"));
            if (toolName.isEmpty()) toolName = "tool";
            parts.add(new A2APart("[tool_call] " + toolName));
        }
        if (EventType.CHAT_TOOL_RESULT.equals(msg.getEventType())) {
            String toolName = strOrEmpty(payload.get("tool_name"));
            Object toolResult = payload.get("result");
            if (toolResult instanceof String s && !s.strip().isEmpty()) {
                String label = toolName.isEmpty() ? "[tool_result] " : "[tool_result:" + toolName + "] ";
                parts.add(new A2APart(label + s.strip()));
            }
        }

        // Files
        Object rawFiles = payload.get("files");
        List<?> files = rawFiles instanceof List<?> l ? l : List.of();
        for (int idx = 0; idx < files.size(); idx++) {
            Object item = files.get(idx);
            if (!(item instanceof Map<?, ?>)) continue;
            Map<?, ?> fileItem = (Map<?, ?>) item;
            String fileName = strOrEmpty(fileItem.get("filename"));
            if (fileName.isEmpty()) fileName = strOrEmpty(fileItem.get("name"));
            if (fileName.isEmpty()) fileName = "file_" + idx;
            String mediaType = strOrEmpty(fileItem.get("media_type"));
            if (mediaType.isEmpty()) mediaType = strOrEmpty(fileItem.get("type"));
            String url = strOrEmpty(fileItem.get("url"));
            if (url.isEmpty()) url = strOrEmpty(fileItem.get("uri"));
            String data = strOrEmpty(fileItem.get("data"));
            String raw = strOrEmpty(fileItem.get("raw"));

            if (!url.isEmpty()) {
                A2APart part = new A2APart();
                part.setUrl(url);
                part.setFilename(fileName);
                part.setMediaType(mediaType);
                parts.add(part);
            }
            if (!data.isEmpty()) {
                A2APart part = new A2APart();
                part.setData(data);
                part.setFilename(fileName);
                part.setMediaType(mediaType);
                parts.add(part);
            }
            if (!raw.isEmpty()) {
                A2APart part = new A2APart();
                part.setRaw(raw);
                part.setFilename(fileName);
                part.setMediaType(mediaType);
                parts.add(part);
            }
        }

        if (!parts.isEmpty()) {
            return parts;
        }
        if (fallbackToText) {
            parts.add(new A2APart(messageToText(msg)));
        }
        return parts;
    }

    /**
     * Check whether a text is the completion sentinel {@code {"is_complete": true}}.
     *
     * @param text text to check
     * @return {@code true} if the text is the sentinel
     * @since 0.2.0
     */
    public static boolean isCompletionSentinelText(String text) {
        String compact = text.replaceAll("\\s+", "").toLowerCase();
        return compact.equals("{'is_complete':true}") || compact.equals("{\"is_complete\":true}");
    }

    /**
     * Check whether a message is terminal (mirrors Python {@code is_terminal_message}).
     *
     * @param msg message
     * @return {@code true} if the message signals the end of a response stream
     * @since 0.2.0
     */
    public static boolean isTerminalMessage(Message msg) {
        if ("res".equals(msg.getType())) {
            return true;
        }
        if (!"event".equals(msg.getType())) {
            return false;
        }
        if (EventType.CHAT_ERROR.equals(msg.getEventType()) || EventType.CHAT_INTERRUPT_RESULT.equals(msg.getEventType())) {
            return true;
        }
        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm
                ? asMap(pm) : new LinkedHashMap<>();
        return Boolean.TRUE.equals(payload.get("is_complete"));
    }

    /**
     * Build the request params map (mirrors Python {@code _build_request_params}).
     *
     * @param query user query
     * @param files optional file list
     * @return params map
     * @since 0.2.0
     */
    public static Map<String, Object> buildRequestParams(String query, List<Map<String, Object>> files) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("query", query);
        if (files != null && !files.isEmpty()) {
            params.put("files", files);
        }
        return params;
    }

    /**
     * Map A2A message parts to JiuwenClaw-friendly query/files params (mirrors Python {@code map_a2a_parts_to_params}).
     *
     * <p>Since the A2A SDK isn't ported, parts are represented as {@link A2APart} objects.
     *
     * @param a2aParts list of A2A parts
     * @return a two-element array: {@code [query, files]}
     * @since 0.2.0
     */
    public static Object[] mapA2aPartsToParams(List<A2APart> a2aParts) {
        if (a2aParts == null || a2aParts.isEmpty()) {
            return new Object[]{"", List.of()};
        }
        List<String> textSegments = new ArrayList<>();
        List<Map<String, Object>> files = new ArrayList<>();
        for (int idx = 0; idx < a2aParts.size(); idx++) {
            A2APart part = a2aParts.get(idx);
            String text = part.getText() != null ? part.getText().strip() : "";
            if (!text.isEmpty()) {
                textSegments.add(text);
            }
            String url = part.getUrl() != null ? part.getUrl().strip() : "";
            String data = part.getData() != null ? part.getData().strip() : "";
            String raw = part.getRaw() != null ? part.getRaw().strip() : "";
            if (url.isEmpty() && data.isEmpty() && raw.isEmpty()) {
                continue;
            }
            String fileName = part.getFilename() != null ? part.getFilename().strip() : "";
            if (fileName.isEmpty()) fileName = "a2a_part_" + idx;
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", fileName);
            entry.put("filename", fileName);
            String mediaType = part.getMediaType() != null ? part.getMediaType().strip() : "";
            if (!mediaType.isEmpty()) {
                entry.put("media_type", mediaType);
                entry.put("type", mediaType);
            }
            if (!url.isEmpty()) {
                entry.put("url", url);
                entry.put("uri", url);
            }
            if (!data.isEmpty()) {
                entry.put("data", data);
                entry.put("encoding", "base64");
            }
            if (!raw.isEmpty()) {
                entry.put("raw", raw);
            }
            files.add(entry);
        }
        String query = String.join("\n", textSegments).strip();
        return new Object[]{query, files};
    }

    // ── util ─────────────────────────────────────────────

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
}
