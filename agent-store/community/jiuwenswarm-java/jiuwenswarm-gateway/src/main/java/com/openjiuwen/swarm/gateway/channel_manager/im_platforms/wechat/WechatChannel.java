/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.im_platforms.wechat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.SwarmException;
import com.openjiuwen.swarm.common.concurrent.Threads;
import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.gateway.channel_manager.BaseChannel;
import com.openjiuwen.swarm.gateway.channel_manager.ChannelMetadata;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;

/**
 * Personal WeChat channel — HTTP long-polling via the iLinkAI Bot API.
 *
 * <p>Uses {@link HttpClient} for iLinkAI API calls and manages delta accumulation,
 * send limits, overflow stashing, retries, and QR-code login.
 *
 * <p>Key mechanisms:
 * <ul>
 *   <li>{@link #send} — event-driven outbound dispatcher; buffers {@code chat.delta} chunks, sends on final/tool-call/error</li>
 *   <li>{@link StreamDeltaAccumulator} — per-session-key delta buffer with optional index-based ordering</li>
 *   <li>Send-limit protection — caps per-round messages to {@value #WECHAT_CONTENT_SEND_LIMIT}, stashes overflow</li>
 *   <li>Continue/drain — {@code "继续"} or any message with pending overflow replays stashed content</li>
 *   <li>Exponential backoff retry for {@code sendmessage} on {@code ret=-2}</li>
 * </ul>
 *
 * @since 0.2.0
 */
public class WechatChannel extends BaseChannel {

    private static final Logger LOG = LoggerFactory.getLogger(WechatChannel.class);

    // ── send-policy constants ───────────────────────────

    private static final int MAX_MESSAGES_SEND_TO_WECHAT = 10;
    private static final double WECHAT_SEND_INTERVAL_SEC = 0.5;
    private static final int WECHAT_TEXT_CHUNK_SIZE = 2000;
    private static final String WECHAT_LIMIT_NOTICE_TEXT =
            "本轮回复较长，已触发发送保护。发送任意一条消息（或回复「继续」）可接收后续内容。";
    private static final String WECHAT_UPSTREAM_BUSY_NOTICE_TEXT =
            "微信通道繁忙或触发频率限制，后续内容已暂存。请稍等片刻后发任意一条消息（或回复「继续」）接收。";
    private static final int WECHAT_CONTENT_SEND_LIMIT = Math.max(1, MAX_MESSAGES_SEND_TO_WECHAT - 1);
    private static final String WECHAT_CONTINUE_EMPTY_NOTICE_TEXT = "暂无待续内容，请重新提问。";
    private static final String CONTINUE_TOKEN = "继续";

    // ── sendmessage retry constants ─────────────────────

    private static final Set<Integer> WECHAT_SENDMESSAGE_RETRYABLE_RETS = Set.of(-2);
    private static final int WECHAT_SENDMESSAGE_MAX_ATTEMPTS = 8;
    private static final double WECHAT_SENDMESSAGE_RETRY_INITIAL_DELAY_SEC = 1.0;
    private static final double WECHAT_SENDMESSAGE_RETRY_BACKOFF_CAP_SEC = 20.0;

    {
        name = "wechat";
    }

    private final WechatConfig config;
    private volatile HttpClient http;
    private volatile Consumer<Message> messageCallback;
    private volatile CompletableFuture<Void> pollTask;
    private volatile String pollCursor = "";
    private final Map<String, String> contextTokens = new ConcurrentHashMap<>();
    private volatile double backoffSec;
    private final StreamDeltaAccumulator deltaAccumulator = new StreamDeltaAccumulator();
    private final Map<String, String> deltaLeading = new ConcurrentHashMap<>();
    private volatile int currentRound = 0;
    private volatile String currentRoundSessionKey = "";
    private final Set<String> limitNoticeSentSessionKeys = ConcurrentHashMap.newKeySet();
    private final Set<String> upstreamBusyNoticeSentSessionKeys = ConcurrentHashMap.newKeySet();
    private final Map<String, ConcurrentLinkedQueue<String>> pendingOverflowMessages = new ConcurrentHashMap<>();
    private final Set<String> streamingSessions = ConcurrentHashMap.newKeySet();
    private final Set<String> continueActiveSessions = ConcurrentHashMap.newKeySet();

    // ── constructor ─────────────────────────────────────

    /**
     * @param config WeChat channel config
     * @param bus    message router
     * @since 0.2.0
     */
    public WechatChannel(WechatConfig config, RobotMessageRouter bus) {
        super(config, bus);
        this.config = config;
        this.backoffSec = config.getBackoffBaseSec();
    }

    /**
     * @return the channel id
     * @since 0.2.0
     */
    public String getChannelId() {
        return name;
    }

    /**
     * Register a gateway-mode message callback.
     *
     * @param callback invoked for each inbound message
     * @since 0.2.0
     */
    public void onMessage(Consumer<Message> callback) {
        this.messageCallback = callback;
    }

    // ── lifecycle ───────────────────────────────────────

    /**
     * Start the channel: create HTTP client, load credentials, start poll loop.
     *
     * @since 0.2.0
     */
    @Override
    public CompletableFuture<Void> start() {
        if (running) {
            LOG.warn("[WechatChannel] already running");
            return CompletableFuture.completedFuture(null);
        }
        running = true;
        int timeout = config.getLongPollTimeoutSec() + 5;
        http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .build();
        LOG.info("[WechatChannel] starting: base_url={} auto_login={} token_present={}",
                config.getBaseUrl(), config.isAutoLogin(), !config.getBotToken().isEmpty());
        return loadOrLoginCredentials()
                .thenCompose(v -> {
                    pollTask = CompletableFuture.runAsync(this::pollLoop, ExecutorsHolder.exec);
                    LOG.info("[WechatChannel] started (iLink long-polling)");
                    LOG.info("[WechatChannel] send policy: hard_max={} content_part_limit={} interval_sec={}",
                            MAX_MESSAGES_SEND_TO_WECHAT, WECHAT_CONTENT_SEND_LIMIT, WECHAT_SEND_INTERVAL_SEC);
                    return CompletableFuture.<Void>completedFuture(null);
                });
    }

    /**
     * Stop the channel and close the HTTP client.
     *
     * @since 0.2.0
     */
    @Override
    public CompletableFuture<Void> stop() {
        running = false;
        if (pollTask != null) {
            pollTask.cancel(true);
            pollTask = null;
        }
        LOG.info("[WechatChannel] stopped");
        return CompletableFuture.completedFuture(null);
    }

    // ── HTTP client accessor ─────────────────────────────

    private HttpClient requireHttp() {
        if (http == null) {
            throw new SwarmException("WechatChannel HTTP client not initialized");
        }
        return http;
    }

    // ── outbound: main send entry ───────────────────────

    /**
     * Event-driven outbound dispatcher. Buffers {@code chat.delta} chunks, sends on final/tool-call/error/heartbeat.
     *
     * @param msg the outbound message
     * @since 0.2.0
     */
    @Override
    public CompletableFuture<Void> send(Message msg) {
        if (http == null || config.getBotToken().isEmpty()) {
            LOG.warn("[WechatChannel] not ready, skipping send");
            return CompletableFuture.completedFuture(null);
        }
        boolean streaming = config.isEnableStreaming();

        if (msg.getEventType() == EventType.CHAT_PROCESSING_STATUS) {
            return CompletableFuture.completedFuture(null);
        }

        // Heartbeat relay
        if (msg.getEventType() == EventType.HEARTBEAT_RELAY) {
            String userId = extractPlatformUserId(msg);
            if (userId.isEmpty()) {
                LOG.warn("[WechatChannel] heartbeat not sent: no valid user id");
                return CompletableFuture.completedFuture(null);
            }
            String content = extractContent(msg);
            if (!content.isEmpty()) {
                if (shouldSkipDueToSendLimit(msg)) {
                    stashOverflowContent(msg, content);
                    return CompletableFuture.completedFuture(null);
                }
                return sendTextChunksToUser(msg, content);
            }
            return CompletableFuture.completedFuture(null);
        }

        // Tool call
        if (msg.getEventType() == EventType.CHAT_TOOL_CALL) {
            if (!streaming) { return CompletableFuture.completedFuture(null); }
            String flushed = takeAccumulatedDelta(msg);
            Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm ? asMap(pm) : new LinkedHashMap<>();
            String toolCallStr = formatToolCallMessage(payload);
            String content = !flushed.isEmpty() ? flushed + "\n\n" + toolCallStr : "\n" + toolCallStr;
            if (shouldSkipDueToSendLimit(msg)) {
                stashOverflowContent(msg, content);
                return CompletableFuture.completedFuture(null);
            }
            return sendTextChunksToUser(msg, content);
        }

        // Tool result — dropped
        if (msg.getEventType() == EventType.CHAT_TOOL_RESULT) {
            return CompletableFuture.completedFuture(null);
        }

        // Error
        if (msg.getEventType() == EventType.CHAT_ERROR) {
            if (shouldSkipDueToSendLimit(msg)) {
                stashOverflowContent(msg, extractContent(msg));
                return CompletableFuture.completedFuture(null);
            }
            clearDeltaSession(msg);
            String errLine = extractContent(msg);
            if (!errLine.isEmpty()) {
                return sendTextChunksToUser(msg, errLine);
            }
            return CompletableFuture.completedFuture(null);
        }

        // Delta — buffer
        if (msg.getEventType() == EventType.CHAT_DELTA) {
            if (isReasoningChunk(msg)) { return CompletableFuture.completedFuture(null); }
            Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm ? asMap(pm) : new LinkedHashMap<>();
            String chunk = strOrEmpty(payload.get("content"));
            Object rawIndex = payload.get("index");
            Integer index = rawIndex instanceof Integer i ? i : null;
            String sk = deltaSessionKey(msg);
            if (sk.isEmpty()) { return CompletableFuture.completedFuture(null); }
            String mk = messageSessionKey(msg);
            if (!mk.isEmpty()) { streamingSessions.add(mk); }
            String flushed = deltaAccumulator.addChunk(sk, chunk, index);
            if (!flushed.isEmpty()) {
                deltaLeading.merge(sk, flushed, String::concat);
            }
            return CompletableFuture.completedFuture(null);
        }

        // Stream complete marker
        if (isStreamCompleteMarker(msg)) {
            String mk = messageSessionKey(msg);
            if (!mk.isEmpty()) {
                streamingSessions.remove(mk);
                continueActiveSessions.remove(mk);
            }
            clearDeltaSession(msg);
            return CompletableFuture.completedFuture(null);
        }

        boolean allowPlainRes = "res".equals(msg.getType())
                && msg.getEventType() == null
                && !isStreamAcceptAckOnly(msg);
        boolean isFinalLike = msg.getEventType() == EventType.CHAT_FINAL
                || msg.getEventType() == EventType.CHAT_INTERRUPT_RESULT;
        if (!isFinalLike && !allowPlainRes) {
            return CompletableFuture.completedFuture(null);
        }

        String userId = extractPlatformUserId(msg);
        if (userId.isEmpty()) {
            LOG.warn("[WechatChannel] cannot determine target user");
            return CompletableFuture.completedFuture(null);
        }
        if (isReasoningChunk(msg)) { return CompletableFuture.completedFuture(null); }

        String contentStr = stripThinkTags(extractContent(msg)).strip();
        if (contentStr.isEmpty() || isThinkingOnlyContent(contentStr)) {
            LOG.debug("[WechatChannel] content empty or thinking-only, skipping");
            return CompletableFuture.completedFuture(null);
        }
        if (shouldSkipDueToSendLimit(msg)) {
            stashOverflowContent(msg, contentStr);
            return CompletableFuture.completedFuture(null);
        }
        return sendTextChunksToUser(msg, contentStr).thenRun(() -> {
            clearDeltaSession(msg);
            String mk = messageSessionKey(msg);
            if (!mk.isEmpty()) {
                streamingSessions.remove(mk);
                continueActiveSessions.remove(mk);
            }
            currentRound = 0;
            currentRoundSessionKey = "";
        });
    }

    // ── outbound: send text chunks ──────────────────────

    /**
     * Strip think tags, chunk text, send each chunk up to the send limit, stashing overflow.
     *
     * @param msg  the message
     * @param text the text to send
     * @since 0.2.0
     */
    CompletableFuture<Void> sendTextChunksToUser(Message msg, String text) {
        String cleaned = stripThinkTags(strOrEmpty(text)).strip();
        if (cleaned.isEmpty() || isThinkingOnlyContent(cleaned)) {
            return CompletableFuture.completedFuture(null);
        }
        String userId = extractPlatformUserId(msg);
        if (userId.isEmpty()) {
            LOG.warn("[WechatChannel] cannot determine target user");
            return CompletableFuture.completedFuture(null);
        }
        String contextToken = extractContextToken(msg, userId);
        if (contextToken.isEmpty()) {
            LOG.warn("[WechatChannel] missing context_token, user must send a message first: user_id={}", userId);
            return CompletableFuture.completedFuture(null);
        }
        List<String> parts = chunkText(cleaned, WECHAT_TEXT_CHUNK_SIZE);
        for (int idx = 0; idx < parts.size(); idx++) {
            String part = parts.get(idx);
            if (currentRound >= WECHAT_CONTENT_SEND_LIMIT) {
                String remaining = String.join("", parts.subList(idx, parts.size()));
                stashOverflowContent(msg, remaining);
                refreshRoundForMsg(msg);
                return sendLimitNotice(msg);
            }
            try {
                sendMessage(userId, contextToken, part).join();
            } catch (WechatSendMessageError e) {
                if (WECHAT_SENDMESSAGE_RETRYABLE_RETS.contains(e.getRet())) {
                    String remaining = String.join("", parts.subList(idx, parts.size()));
                    stashOverflowContent(msg, remaining);
                    return sendUpstreamBusyNoticeForUser(userId, contextToken,
                            noticeSessionKey(messageSessionKey(msg)));
                }
                return CompletableFuture.failedFuture(e);
            }
            try {
                Thread.sleep((long) (WECHAT_SEND_INTERVAL_SEC * 1000));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            currentRound++;
        }
        return CompletableFuture.completedFuture(null);
    }

    // ── outbound: HTTP sendmessage ──────────────────────

    /**
     * HTTP POST {@code {base_url}/ilink/bot/sendmessage} with retry/backoff for {@code ret=-2}.
     *
     * @param userId       target user id
     * @param contextToken context token
     * @param text         text to send
     * @since 0.2.0
     */
    CompletableFuture<Void> sendMessage(String userId, String contextToken, String text) {
        String url = config.getBaseUrl() + "/ilink/bot/sendmessage";
        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Object> msgBody = new LinkedHashMap<>();
        msgBody.put("to_user_id", userId);
        msgBody.put("client_id", UUID.randomUUID().toString());
        msgBody.put("message_type", 2);
        msgBody.put("message_state", 2);
        msgBody.put("context_token", contextToken);
        List<Map<String, Object>> itemList = new ArrayList<>();
        Map<String, Object> textItem = new LinkedHashMap<>();
        textItem.put("type", 1);
        Map<String, Object> textObj = new LinkedHashMap<>();
        textObj.put("text", text);
        textItem.put("text_item", textObj);
        itemList.add(textItem);
        msgBody.put("item_list", itemList);
        body.put("msg", msgBody);
        body.put("base_info", Map.of("channel_version", "2.0.0"));

        double delay = WECHAT_SENDMESSAGE_RETRY_INITIAL_DELAY_SEC;
        for (int attempt = 0; attempt < WECHAT_SENDMESSAGE_MAX_ATTEMPTS; attempt++) {
            try {
                String jsonBody = Json.MAPPER.writeValueAsString(body);
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .header("Content-Type", "application/json")
                        .header("AuthorizationType", config.getBotToken())
                        .header("Authorization", "Bearer " + config.getBotToken())
                        .header("X-WECHAT-UIN", generateWechatUin())
                        .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                        .timeout(Duration.ofSeconds(30))
                        .build();
                HttpResponse<String> response = requireHttp().send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    throw new SwarmException("sendmessage failed: HTTP " + response.statusCode() + " " + response.body());
                }
                Map<String, Object> data = Json.MAPPER.readValue(response.body(), Json.MAP_TYPE);
                Object retRaw = data.get("ret");
                Integer ret = retRaw instanceof Number n ? n.intValue() : null;
                if (ret == null || ret == 0) {
                    return CompletableFuture.completedFuture(null);
                }
                Object errcode = data.get("errcode");
                String errmsg = strOrEmpty(data.get("errmsg"));
                if (errmsg.isEmpty()) { errmsg = "ret=" + ret; }
                LOG.warn("[WechatChannel] sendmessage failed: ret={} errcode={} errmsg={} attempt={}/{}",
                        ret, errcode, errmsg, attempt + 1, WECHAT_SENDMESSAGE_MAX_ATTEMPTS);
                boolean willRetry = WECHAT_SENDMESSAGE_RETRYABLE_RETS.contains(ret)
                        && attempt < WECHAT_SENDMESSAGE_MAX_ATTEMPTS - 1;
                if (willRetry) {
                    Thread.sleep((long) (delay * 1000));
                    delay = Math.min(delay * 2, WECHAT_SENDMESSAGE_RETRY_BACKOFF_CAP_SEC);
                    continue;
                }
                WechatSendMessageError e = new WechatSendMessageError(
                        "sendmessage error: errcode=" + errcode + " errmsg=" + errmsg + " ret=" + ret, ret, data);
                return CompletableFuture.failedFuture(e);
            } catch (WechatSendMessageError e) {
                return CompletableFuture.failedFuture(e);
            } catch (Exception e) {
                LOG.error("[WechatChannel] sendmessage exception: {}", e.getMessage());
                return CompletableFuture.failedFuture(new SwarmException("sendmessage failed", e));
            }
        }
        return CompletableFuture.failedFuture(new SwarmException("sendmessage exhausted retries"));
    }

    // ── inbound: poll loop ───────────────────────────────

    private void pollLoop() {
        while (running) {
            try {
                List<Map<String, Object>> msgs = getUpdates();
                backoffSec = config.getBackoffBaseSec();
                for (Map<String, Object> wxMsg : msgs) {
                    handleWechatMessage(wxMsg);
                }
            } catch (Exception e) {
                LOG.error("[WechatChannel] poll error: {}", e.getMessage());
                try {
                    Thread.sleep((long) (backoffSec * 1000));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                backoffSec = Math.min(backoffSec * 2, config.getBackoffMaxSec());
            }
        }
    }

    /**
     * HTTP POST {@code {base_url}/ilink/bot/getupdates}. Updates {@code _poll_cursor}.
     *
     * @return list of new message dicts
     * @since 0.2.0
     */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> getUpdates() {
        String url = config.getBaseUrl() + "/ilink/bot/getupdates";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("get_updates_buf", pollCursor);
        body.put("base_info", Map.of("channel_version", "2.0.0"));
        try {
            String jsonBody = Json.MAPPER.writeValueAsString(body);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("AuthorizationType", config.getBotToken())
                    .header("Authorization", "Bearer " + config.getBotToken())
                    .header("X-WECHAT-UIN", generateWechatUin())
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                    .timeout(Duration.ofSeconds(config.getLongPollTimeoutSec() + 5))
                    .build();
            HttpResponse<String> response = requireHttp().send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new SwarmException("getupdates failed: HTTP " + response.statusCode());
            }
            Map<String, Object> data = Json.MAPPER.readValue(response.body(), Json.MAP_TYPE);
            Object ret = data.get("ret");
            if (ret != null && ((Number) ret).intValue() != 0) {
                Object errcode = data.get("errcode");
                String errmsg = strOrEmpty(data.get("errmsg"));
                if (errmsg.isEmpty()) { errmsg = "ret=" + ret; }
                throw new SwarmException("getupdates error: errcode=" + errcode + " errmsg=" + errmsg);
            }
            Object cursor = data.get("get_updates_buf");
            if (cursor != null) {
                pollCursor = String.valueOf(cursor);
            }
            Object msgs = data.get("msgs");
            return msgs instanceof List<?> list ? (List<Map<String, Object>>) (List<?>) list : new ArrayList<>();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new SwarmException("getupdates failed", e);
        }
    }

    // ── inbound: handle message ─────────────────────────

    /**
     * Handle a single WeChat inbound message: filter, persist, drain overflow or route to agent.
     *
     * @param wxMsg the raw WeChat message dict
     * @since 0.2.0
     */
    public void handleWechatMessage(Map<String, Object> wxMsg) {
        int messageType = toInt(wxMsg.get("message_type"), 0);
        if (messageType != 1) { return; }
        String userId = strOrEmpty(wxMsg.get("from_user_id")).strip();
        if (userId.isEmpty()) { return; }
        if (!isAllowed(userId)) {
            LOG.warn("[WechatChannel] sender {} not allowed", userId);
            return;
        }
        String contextToken = strOrEmpty(wxMsg.get("context_token")).strip();
        if (!contextToken.isEmpty()) {
            contextTokens.put(userId, contextToken);
        }

        // Parse item_list
        Object itemListRaw = wxMsg.get("item_list");
        String[] parsed = parseItemList(itemListRaw instanceof List<?> list ? list : new ArrayList<>());
        String text = parsed[0];
        String refText = parsed[1];
        if (text.isEmpty() && refText.isEmpty()) { return; }
        String content = text.strip();
        if (!refText.strip().isEmpty()) {
            content = !content.isEmpty() ? content + "\n\n" + refText.strip() : refText.strip();
        }
        String contentNorm = content.strip();

        boolean shouldDrainOverflow = hasPendingOverflowForUser(userId);
        if (!contextToken.isEmpty() && (shouldDrainOverflow || isContinueCommand(contentNorm))) {
            currentRound = 0;
            currentRoundSessionKey = userId;
            limitNoticeSentSessionKeys.remove(userId);
            upstreamBusyNoticeSentSessionKeys.remove(userId);
            continueActiveSessions.add(userId);
            boolean sent;
            boolean hasRemaining;
            try {
                boolean[] result = sendPendingOverflowForSession(userId, userId, contextToken);
                sent = result[0];
                hasRemaining = result[1];
            } catch (Exception e) {
                LOG.warn("[WechatChannel] drain overflow failed: user_id={} {}", userId, e.getMessage());
                sent = false;
                hasRemaining = false;
            }
            if (sent) {
                if (hasRemaining) {
                    sendLimitNoticeForUser(userId, contextToken, userId);
                    continueActiveSessions.remove(userId);
                }
                return;
            }
            if (streamingSessions.contains(userId)) { return; }
            continueActiveSessions.remove(userId);
            sendEmptyContinueNotice(userId, contextToken);
            return;
        }

        // New input
        currentRound = 0;
        currentRoundSessionKey = userId;
        limitNoticeSentSessionKeys.remove(userId);
        upstreamBusyNoticeSentSessionKeys.remove(userId);
        continueActiveSessions.remove(userId);
        pendingOverflowMessages.remove(userId);

        String reqId = strOrEmpty(wxMsg.get("message_id"));
        if (reqId.isEmpty()) { reqId = "wechat_" + System.currentTimeMillis(); }
        Message msg = new Message();
        msg.setId(reqId);
        msg.setType("req");
        msg.setChannelId(name);
        msg.setSessionId(userId);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", content);
        params.put("query", content);
        msg.setParams(params);
        msg.setTimestamp(System.currentTimeMillis() / 1000.0);
        msg.setOk(true);
        msg.setReqMethod(ReqMethod.CHAT_SEND);
        msg.setStream(config.isEnableStreaming());
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("wechat_user_id", userId);
        metadata.put("reply_to_user_id", userId);
        metadata.put("wechat_context_token", contextToken);
        metadata.put("context_token", contextToken);
        metadata.put("raw_message", wxMsg);
        msg.setMetadata(metadata);

        if (messageCallback != null) {
            messageCallback.accept(msg);
        } else if (bus != null) {
            bus.routeUserMessage(msg);
        }
    }

    // ── overflow management ─────────────────────────────

    private boolean hasPendingOverflowForUser(String userId) {
        ConcurrentLinkedQueue<String> q = pendingOverflowMessages.get(userId);
        return q != null && !q.isEmpty();
    }

    private void stashOverflowContent(Message msg, String content) {
        String userId = extractPlatformUserId(msg);
        if (userId.isEmpty() || content == null || content.isEmpty()) { return; }
        ConcurrentLinkedQueue<String> q = pendingOverflowMessages
                .computeIfAbsent(userId, k -> new ConcurrentLinkedQueue<>());
        String sanitized = content.strip();
        if (!sanitized.isEmpty()) {
            String last = q.peek();
            if (last == null || !last.equals(sanitized)) {
                q.add(sanitized);
            }
        }
    }

    private boolean[] sendPendingOverflowForSession(String sessionKey, String userId, String contextToken) {
        ConcurrentLinkedQueue<String> q = pendingOverflowMessages.get(sessionKey);
        if (q == null || q.isEmpty()) { return new boolean[]{false, false}; }
        boolean sentAny = false;
        while (!q.isEmpty()) {
            if (currentRound >= WECHAT_CONTENT_SEND_LIMIT) {
                return new boolean[]{sentAny, true};
            }
            String text = q.poll();
            if (text == null || text.isEmpty()) { continue; }
            try {
                sendMessage(userId, contextToken, text).join();
                sentAny = true;
            } catch (WechatSendMessageError e) {
                if (WECHAT_SENDMESSAGE_RETRYABLE_RETS.contains(e.getRet())) {
                    q.add(text);
                    sendUpstreamBusyNoticeForUser(userId, contextToken, sessionKey);
                    return new boolean[]{sentAny, !q.isEmpty()};
                }
                throw e;
            }
            try {
                Thread.sleep((long) (WECHAT_SEND_INTERVAL_SEC * 1000));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            currentRound++;
        }
        return new boolean[]{sentAny, false};
    }

    private void sendEmptyContinueNotice(String userId, String contextToken) {
        try {
            sendMessage(userId, contextToken, WECHAT_CONTINUE_EMPTY_NOTICE_TEXT).join();
        } catch (Exception e) {
            LOG.warn("[WechatChannel] send_empty_continue_notice failed: {}", e.getMessage());
        }
    }

    private CompletableFuture<Void> sendLimitNotice(Message msg) {
        String userId = extractPlatformUserId(msg);
        String contextToken = extractContextToken(msg, userId);
        return sendLimitNoticeForUser(userId, contextToken, noticeSessionKey(messageSessionKey(msg)));
    }

    private CompletableFuture<Void> sendLimitNoticeForUser(String userId, String contextToken,
            String noticeSessionKey) {
        return sendTextNoticeWithDedupe(userId, contextToken,
                WECHAT_LIMIT_NOTICE_TEXT, noticeSessionKey, limitNoticeSentSessionKeys, "limit_notice");
    }

    private CompletableFuture<Void> sendUpstreamBusyNoticeForUser(String userId, String contextToken,
            String noticeSessionKey) {
        return sendTextNoticeWithDedupe(userId, contextToken,
                WECHAT_UPSTREAM_BUSY_NOTICE_TEXT, noticeSessionKey, upstreamBusyNoticeSentSessionKeys, "busy_notice");
    }

    private CompletableFuture<Void> sendTextNoticeWithDedupe(String userId, String contextToken,
            String text, String noticeSessionKey, Set<String> sentKeys, String warnLabel) {
        if (noticeSessionKey != null && !noticeSessionKey.isEmpty() && sentKeys.contains(noticeSessionKey)) {
            return CompletableFuture.completedFuture(null);
        }
        if (noticeSessionKey != null && !noticeSessionKey.isEmpty()) {
            sentKeys.add(noticeSessionKey);
        }
        return sendMessage(userId, contextToken, text).handle((v, e) -> {
            if (e != null) {
                LOG.warn("[WechatChannel] {} failed: {}", warnLabel, e.getMessage());
            }
            return null;
        });
    }

    // ── send-limit helpers ──────────────────────────────

    private boolean shouldSkipDueToSendLimit(Message msg) {
        if (currentRound < WECHAT_CONTENT_SEND_LIMIT) { return false; }
        String mk = messageSessionKey(msg);
        if (mk != null && !mk.isEmpty()) {
            limitNoticeSentSessionKeys.add(mk);
        }
        sendLimitNotice(msg);
        return true;
    }

    private String refreshRoundForMsg(Message msg) {
        String mk = messageSessionKey(msg);
        if (!mk.equals(currentRoundSessionKey)) {
            currentRound = 0;
            currentRoundSessionKey = mk;
            limitNoticeSentSessionKeys.remove(mk);
            upstreamBusyNoticeSentSessionKeys.remove(mk);
        }
        return mk;
    }

    // ── delta session helpers ───────────────────────────

    private String deltaSessionKey(Message msg) {
        return strOrEmpty(msg.getSessionId()).isEmpty()
                ? strOrEmpty(msg.getId()) : strOrEmpty(msg.getSessionId());
    }

    private String messageSessionKey(Message msg) {
        String uid = extractPlatformUserId(msg);
        return !uid.isEmpty() ? uid : deltaSessionKey(msg);
    }

    private String takeAccumulatedDelta(Message msg) {
        String sk = deltaSessionKey(msg);
        String leading = deltaLeading.remove(sk);
        String tail = deltaAccumulator.flush(sk);
        String result = "";
        if (leading != null && !leading.isEmpty()) { result = leading; }
        if (tail != null && !tail.isEmpty()) { result = result + tail; }
        return result;
    }

    private void clearDeltaSession(Message msg) {
        String sk = deltaSessionKey(msg);
        deltaAccumulator.clear(sk);
        deltaLeading.remove(sk);
    }

    // ── content extraction ──────────────────────────────

    /**
     * Extract content from a {@link Message} for WeChat display.
     *
     * @param msg the message
     * @return content string
     * @since 0.2.0
     */
    public static String extractContent(Message msg) {
        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm ? asMap(pm) : new LinkedHashMap<>();
        if (msg.getEventType() == EventType.CHAT_ERROR) {
            return "⚠️ " + strOrEmpty(payload.get("error"));
        }
        if (msg.getEventType() == EventType.HEARTBEAT_RELAY) {
            return strOrEmpty(payload.get("heartbeat"));
        }
        Object contentObj = msg.getParams() != null ? msg.getParams().get("content") : null;
        if (contentObj == null) { contentObj = payload.get("content"); }
        if (contentObj instanceof Map<?, ?> cm && cm.containsKey("output")) {
            contentObj = cm.get("output");
        }
        return strOrEmpty(contentObj);
    }

    /**
     * Extract the platform user id from message metadata.
     *
     * @param msg the message
     * @return user id
     * @since 0.2.0
     */
    public String extractPlatformUserId(Message msg) {
        Map<String, Object> meta = msg.getMetadata() != null ? msg.getMetadata() : new LinkedHashMap<>();
        for (String key : new String[]{"wechat_user_id", "reply_to_user_id", "from_user_id"}) {
            String val = strOrEmpty(meta.get(key)).strip();
            if (!val.isEmpty()) { return val; }
        }
        for (String key : new String[]{"user_id", "chat_id"}) {
            String val = strOrEmpty(meta.get(key)).strip();
            if (!val.isEmpty()) { return val; }
        }
        return strOrEmpty(msg.getSessionId());
    }

    /**
     * Extract the context token from message metadata (with caching).
     *
     * @param msg    the message
     * @param userId the user id (cache key)
     * @return context token
     * @since 0.2.0
     */
    public String extractContextToken(Message msg, String userId) {
        Map<String, Object> meta = msg.getMetadata() != null ? msg.getMetadata() : new LinkedHashMap<>();
        for (String key : new String[]{"wechat_context_token", "context_token"}) {
            String val = strOrEmpty(meta.get(key)).strip();
            if (!val.isEmpty()) {
                contextTokens.put(userId, val);
                return val;
            }
        }
        return contextTokens.getOrDefault(userId, "");
    }

    // ── static helpers ──────────────────────────────────

    private static String noticeSessionKey(String key) {
        return key != null ? key : "";
    }

    static String normalizeContinueCommand(String text) {
        if (text == null) { return ""; }
        return text.replaceAll("[。．!！?？,，]", "").strip().toLowerCase(Locale.ROOT);
    }

    boolean isContinueCommand(String text) {
        return normalizeContinueCommand(text).contains(normalizeContinueCommand(CONTINUE_TOKEN));
    }

    static String stripThinkTags(String text) {
        if (text == null) { return ""; }
        String result = text;
        // Remove complete <think>...</think> blocks
        result = result.replaceAll("(?s)<think>.*?</think>", "");
        // Remove unterminated trailing <think>...
        int idx = result.indexOf("<think>");
        if (idx >= 0) {
            result = result.substring(0, idx);
        }
        return result;
    }

    static boolean isThinkingOnlyContent(String text) {
        if (text == null || text.strip().isEmpty()) { return true; }
        String stripped = text.strip();
        return stripped.matches("^[.\\.\\.…\\s]*$");
    }

    static boolean isReasoningChunk(Message msg) {
        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm ? asMap(pm) : new LinkedHashMap<>();
        return "llm_reasoning".equals(strOrEmpty(payload.get("source_chunk_type")));
    }

    static boolean isStreamCompleteMarker(Message msg) {
        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm ? asMap(pm) : new LinkedHashMap<>();
        return Boolean.TRUE.equals(payload.get("is_complete"));
    }

    static boolean isStreamAcceptAckOnly(Message msg) {
        if (!"res".equals(msg.getType()) || !msg.isOk()) { return false; }
        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm ? asMap(pm) : new LinkedHashMap<>();
        return Boolean.TRUE.equals(payload.get("accepted"))
                && strOrEmpty(payload.get("content")).isEmpty();
    }

    static String formatToolCallMessage(Map<String, Object> payload) {
        Object toolCall = payload.get("tool_call");
        if (toolCall instanceof Map<?, ?> tm) {
            Map<String, Object> toolMap = asMap(tm);
            String toolName = firstNonEmpty(toolMap.get("tool_name"), toolMap.get("name"), "unknown_tool");
            Object args = firstOrNull(toolMap.get("arguments"), toolMap.get("args"),
                    toolMap.get("input"), toolMap.get("params"));
            String argsStr = strOrEmpty(args);
            return "[" + toolName + "] 调用中...\n" + argsStr;
        }
        return "[unknown_tool] 调用中...";
    }

    /**
     * Parse an iLink {@code item_list} into {@code [text, ref_text]}.
     *
     * @param itemList the raw item list
     * @return {@code [text, ref_text]}
     * @since 0.2.0
     */
    @SuppressWarnings("unchecked")
    public static String[] parseItemList(List<?> itemList) {
        StringBuilder text = new StringBuilder();
        StringBuilder refText = new StringBuilder();
        for (Object item : itemList) {
            if (!(item instanceof Map<?, ?> m)) { continue; }
            Object typeObj = m.get("type");
            int type = typeObj instanceof Number n ? n.intValue() : 0;
            if (type == 1) {
                Object textItem = m.get("text_item");
                if (textItem instanceof Map<?, ?> ti) {
                    if (text.length() > 0) { text.append("\n"); }
                    text.append(strOrEmpty(ti.get("text")));
                }
            } else if (type == 3) {
                Object voiceItem = m.get("voice_item");
                if (voiceItem instanceof Map<?, ?> vi) {
                    Object vt = vi.get("text");
                    if (vt != null) {
                        if (text.length() > 0) { text.append("\n"); }
                        text.append(strOrEmpty(vt));
                    }
                }
            }
        }
        String textStr = text.toString().strip();
        // Strip leading [引用]:
        if (textStr.startsWith("[引用]:")) {
            textStr = textStr.substring("[引用]:".length()).strip();
        }
        return new String[]{textStr, refText.toString().strip()};
    }

    /**
     * Chunk text into parts of at most {@code maxLen} chars, preferring natural breaks.
     *
     * @param text   the text
     * @param maxLen maximum chunk length
     * @return list of chunks
     * @since 0.2.0
     */
    public static List<String> chunkText(String text, int maxLen) {
        List<String> parts = new ArrayList<>();
        if (text == null || text.isEmpty()) { return parts; }
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(start + maxLen, text.length());
            if (end < text.length()) {
                // Try to break on \n\n, then \n, then space
                int breakPos = -1;
                int searchStart = Math.max(start, end - maxLen / 2);
                int p1 = text.lastIndexOf("\n\n", end);
                if (p1 > searchStart) { breakPos = p1 + 2; }
                else {
                    int p2 = text.lastIndexOf("\n", end);
                    if (p2 > searchStart) { breakPos = p2 + 1; }
                    else {
                        int p3 = text.lastIndexOf(" ", end);
                        if (p3 > searchStart) { breakPos = p3 + 1; }
                        else {
                            // Hard cut at 30% threshold
                            if (end - start > maxLen * 0.3) {
                                breakPos = end;
                            }
                        }
                    }
                }
                if (breakPos <= start || breakPos > end) { breakPos = end; }
                end = breakPos;
            }
            parts.add(text.substring(start, end));
            start = end;
        }
        return parts;
    }

    static String generateWechatUin() {
        int rand = (int) (Math.random() * 0xFFFFFFFFL);
        return Base64.getEncoder().encodeToString(String.valueOf(rand).getBytes(StandardCharsets.UTF_8));
    }

    // ── credentials ─────────────────────────────────────

    // ── login UI state (mirrors Python module-level _login_ui_state) ──

    private static final java.util.concurrent.locks.ReentrantLock LOGIN_UI_LOCK = new java.util.concurrent.locks.ReentrantLock();
    private static final java.util.Map<String, Object> LOGIN_UI_STATE = java.util.Collections.synchronizedMap(new LinkedHashMap<>());
    static {
        LOGIN_UI_STATE.put("phase", "idle");
        LOGIN_UI_STATE.put("message", "");
        LOGIN_UI_STATE.put("qr", null);
        LOGIN_UI_STATE.put("credentials", null);
        LOGIN_UI_STATE.put("credentials_source", null);
        LOGIN_UI_STATE.put("error", null);
        LOGIN_UI_STATE.put("updated_at", 0.0);
    }

    /**
     * Push login UI state (mirrors Python {@code push_wechat_login_ui}).
     */
    public static void pushWechatLoginUi(Map<String, Object> kwargs) {
        LOGIN_UI_LOCK.lock();
        try {
            for (Map.Entry<String, Object> e : kwargs.entrySet()) {
                String key = e.getKey();
                if ("credentials_source".equals(key)) continue;
                if (LOGIN_UI_STATE.containsKey(key)) {
                    LOGIN_UI_STATE.put(key, e.getValue());
                }
            }
            if (kwargs.containsKey("credentials")) {
                if (kwargs.get("credentials") == null) {
                    LOGIN_UI_STATE.put("credentials_source", null);
                } else {
                    Object source = kwargs.get("credentials_source");
                    if ("scan".equals(source) || "local_file".equals(source)) {
                        LOGIN_UI_STATE.put("credentials_source", source);
                    } else {
                        LOGIN_UI_STATE.put("credentials_source", "scan");
                    }
                }
            }
            LOGIN_UI_STATE.put("updated_at", System.currentTimeMillis() / 1000.0);
        } finally {
            LOGIN_UI_LOCK.unlock();
        }
    }

    /**
     * Snapshot login UI state (mirrors Python {@code snapshot_wechat_login_ui_state}).
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> snapshotWechatLoginUiState() {
        LOGIN_UI_LOCK.lock();
        try {
            return new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) LOGIN_UI_STATE);
        } finally {
            LOGIN_UI_LOCK.unlock();
        }
    }

    /**
     * Reset login UI state (mirrors Python {@code reset_wechat_login_ui_state}).
     */
    public static void resetWechatLoginUiState() {
        LOGIN_UI_LOCK.lock();
        try {
            LOGIN_UI_STATE.put("phase", "idle");
            LOGIN_UI_STATE.put("message", "");
            LOGIN_UI_STATE.put("qr", null);
            LOGIN_UI_STATE.put("credentials", null);
            LOGIN_UI_STATE.put("credentials_source", null);
            LOGIN_UI_STATE.put("error", null);
            LOGIN_UI_STATE.put("updated_at", System.currentTimeMillis() / 1000.0);
        } finally {
            LOGIN_UI_LOCK.unlock();
        }
    }

    /**
     * Load credentials: config bot_token → local file → QR login (if auto_login).
     *
     * @since 0.2.0
     */
    CompletableFuture<Void> loadOrLoginCredentials() {
        if (!config.getBotToken().isEmpty()) {
            LOG.info("[WechatChannel] using config bot_token, skipping QR login");
            pushWechatLoginUi(Map.of(
                    "phase", "idle",
                    "message", "已使用配置中的 bot_token",
                    "qr", null,
                    "credentials", null,
                    "error", null));
            return CompletableFuture.completedFuture(null);
        }
        Path credPath = expandPath(config.getCredentialFile());
        LOG.info("[WechatChannel] checking local credentials: {}", credPath);
        if (Files.exists(credPath)) {
            try {
                String content = Files.readString(credPath);
                Map<String, Object> data = Json.MAPPER.readValue(content, Json.MAP_TYPE);
                String tokenKey = data.containsKey("botToken") ? "botToken" : "bot_token";
                String token = strOrEmpty(data.getOrDefault(tokenKey, "")).strip();
                if (!token.isEmpty()) {
                    config.setBotToken(token);
                    String baseUrlKey = data.containsKey("baseUrl") ? "baseUrl" : "base_url";
                    String baseUrl = strOrEmpty(data.getOrDefault(baseUrlKey, "")).strip();
                    if (!baseUrl.isEmpty()) { config.setBaseUrl(baseUrl); }
                    String botIdKey = data.containsKey("ilinkBotId") ? "ilinkBotId" : "ilink_bot_id";
                    config.setIlinkBotId(strOrEmpty(data.getOrDefault(botIdKey, "")).strip());
                    String userIdKey = data.containsKey("ilinkUserId") ? "ilinkUserId" : "ilink_user_id";
                    config.setIlinkUserId(strOrEmpty(data.getOrDefault(userIdKey, "")).strip());
                    LOG.info("[WechatChannel] loaded local credentials: {}", credPath);
                    Map<String, Object> creds = new LinkedHashMap<>();
                    creds.put("bot_token", config.getBotToken());
                    creds.put("base_url", config.getBaseUrl());
                    creds.put("ilink_bot_id", config.getIlinkBotId());
                    creds.put("ilink_user_id", config.getIlinkUserId());
                    Map<String, Object> uiArgs = new LinkedHashMap<>();
                    uiArgs.put("phase", "success");
                    uiArgs.put("message", "已从本地凭据文件加载 token（未走扫码）。若需重新扫码，请删除或清空该凭据文件后保存配置。");
                    uiArgs.put("qr", null);
                    uiArgs.put("credentials", creds);
                    uiArgs.put("credentials_source", "local_file");
                    uiArgs.put("error", null);
                    pushWechatLoginUi(uiArgs);
                    return CompletableFuture.completedFuture(null);
                }
            } catch (Exception e) {
                LOG.warn("[WechatChannel] read credentials failed: {}", e.getMessage());
            }
        }
        if (!config.isAutoLogin()) {
            pushWechatLoginUi(Map.of(
                    "phase", "error",
                    "message", "",
                    "qr", null,
                    "credentials", null,
                    "error", "未配置 bot_token 且 auto_login=false"));
            return CompletableFuture.failedFuture(new SwarmException(
                    "WechatChannel no bot_token and auto_login=false"));
        }
        LOG.info("[WechatChannel] entering QR login flow (bot_token empty)");
        return loginByQrcode();
    }

    // ── QR code login ────────────────────────────────────

    /**
     * QR code login flow: fetch QR, poll status until confirmed/expired/timeout.
     *
     * @since 0.2.5
     */
    CompletableFuture<Void> loginByQrcode() {
        requireHttp();
        pushWechatLoginUi(Map.of(
                "phase", "fetching_qr",
                "message", "正在获取二维码…",
                "qr", null,
                "credentials", null,
                "error", null));
        return CompletableFuture.runAsync(() -> {
            try {
                LOG.info("[WechatChannel] fetching login QR code");
                Map<String, Object> qrData = getQrcode();
                String qrcode = strOrEmpty(qrData.get("qrcode")).strip();
                String qrContent = strOrEmpty(qrData.get("qrcode_img_content"));
                if (qrContent.isEmpty()) qrContent = qrcode;
                if (qrcode.isEmpty()) {
                    throw new RuntimeException("获取二维码失败：响应缺少 qrcode");
                }
                Map<String, Object> qrDisplay = buildWechatQrDisplay(qrData);
                pushWechatLoginUi(Map.of(
                        "phase", "awaiting_scan",
                        "message", "请使用微信扫描下方二维码登录",
                        "qr", qrDisplay,
                        "credentials", null,
                        "error", null));
                LOG.info("[WechatChannel] scan QR to login: {}", qrContent);

                long deadline = System.currentTimeMillis() + 5 * 60_000;
                while (System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep((long) (config.getQrcodePollIntervalSec() * 1000));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    Map<String, Object> status = getQrcodeStatus(qrcode);
                    String st = strOrEmpty(status.get("status")).strip().toLowerCase();
                    if ("scaned".equals(st)) {
                        LOG.info("[WechatChannel] scanned, please confirm on phone");
                        pushWechatLoginUi(Map.of(
                                "phase", "scanned",
                                "message", "已扫码，请在手机上确认登录",
                                "qr", qrDisplay,
                                "credentials", null,
                                "error", null));
                    } else if ("confirmed".equals(st)) {
                        String token = strOrEmpty(status.get("bot_token")).strip();
                        if (token.isEmpty()) {
                            throw new RuntimeException("登录成功但缺少 bot_token");
                        }
                        config.setBotToken(token);
                        config.setBaseUrl(strOrEmpty(status.getOrDefault("baseurl", config.getBaseUrl())));
                        config.setIlinkBotId(strOrEmpty(status.get("ilink_bot_id")));
                        config.setIlinkUserId(strOrEmpty(status.get("ilink_user_id")));
                        LOG.info("[WechatChannel] login successful");
                        saveCredentials();
                        Map<String, Object> creds = new LinkedHashMap<>();
                        creds.put("bot_token", config.getBotToken());
                        creds.put("base_url", config.getBaseUrl());
                        creds.put("ilink_bot_id", config.getIlinkBotId());
                        creds.put("ilink_user_id", config.getIlinkUserId());
                        pushWechatLoginUi(Map.of(
                                "phase", "success",
                                "message", "登录成功",
                                "qr", null,
                                "credentials", creds,
                                "error", null));
                        return;
                    } else if ("expired".equals(st)) {
                        throw new RuntimeException("二维码已过期，请重试");
                    }
                }
                throw new RuntimeException("登录超时，请重试");
            } catch (Exception e) {
                pushWechatLoginUi(Map.of(
                        "phase", "error",
                        "message", "",
                        "qr", null,
                        "credentials", null,
                        "error", e.getMessage()));
                throw new RuntimeException(e);
            }
        }, ExecutorsHolder.exec);
    }

    /**
     * Fetch QR code from iLink API.
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> getQrcode() {
        HttpClient http = requireHttp();
        String url = config.getBaseUrl() + "/ilink/bot/get_bot_qrcode?bot_type=3";
        LOG.info("[WechatChannel] requesting QR: {}", url);
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new RuntimeException("获取二维码失败: HTTP " + response.statusCode() + " " + response.body());
            }
            return Json.MAPPER.readValue(response.body(), Json.MAP_TYPE);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("getQrcode failed: " + e.getMessage(), e);
        }
    }

    /**
     * Poll QR code scan status from iLink API.
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> getQrcodeStatus(String qrcode) {
        HttpClient http = requireHttp();
        String url = config.getBaseUrl() + "/ilink/bot/get_qrcode_status?qrcode="
                + java.net.URLEncoder.encode(qrcode, StandardCharsets.UTF_8);
        LOG.debug("[WechatChannel] polling QR status: {}", url);
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("iLink-App-ClientVersion", "1")
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new RuntimeException("轮询二维码状态失败: HTTP " + response.statusCode());
            }
            return Json.MAPPER.readValue(response.body(), Json.MAP_TYPE);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("getQrcodeStatus failed: " + e.getMessage(), e);
        }
    }

    /**
     * Save credentials to local JSON file.
     */
    void saveCredentials() {
        Path path = expandPath(config.getCredentialFile());
        try {
            Files.createDirectories(path.getParent());
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("botToken", config.getBotToken());
            data.put("baseUrl", config.getBaseUrl());
            data.put("ilinkBotId", config.getIlinkBotId());
            data.put("ilinkUserId", config.getIlinkUserId());
            String json = Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(data);
            Files.writeString(path, json, StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOG.warn("[WechatChannel] save credentials failed: {}", e.getMessage());
        }
    }

    // ── channel metadata ────────────────────────────────

    /**
     * @return channel metadata
     * @since 0.2.0
     */
    public ChannelMetadata getMetadata() {
        ChannelMetadata md = new ChannelMetadata();
        md.setChannelId(name);
        md.setSource("http-long-polling");
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("base_url", config.getBaseUrl());
        extra.put("bot_token_preview", config.getBotToken().length() > 8
                ? config.getBotToken().substring(0, 8) + "..." : config.getBotToken());
        md.setExtra(extra);
        return md;
    }

    // ── util ─────────────────────────────────────────────

    private static Path expandPath(String path) {
        if (path == null || path.isEmpty()) { return Path.of(""); }
        if (path.startsWith("~")) {
            String home = System.getProperty("user.home");
            return Path.of(home + path.substring(1));
        }
        return Path.of(path);
    }

    private static int toInt(Object value, int def) {
        if (value == null) { return def; }
        if (value instanceof Number n) { return n.intValue(); }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> m) {
            return new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) m);
        }
        return new LinkedHashMap<>();
    }

    private static String strOrEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String firstNonEmpty(Object... values) {
        for (Object v : values) {
            String s = strOrEmpty(v).strip();
            if (!s.isEmpty()) { return s; }
        }
        return "";
    }

    private static Object firstOrNull(Object... values) {
        for (Object v : values) {
            if (v != null) { return v; }
        }
        return null;
    }

    // ── QR-code & image helpers (module-level functions in Python) ────

    /**
     * Strip whitespace from a base64 payload string.
     *
     * <p>Mirrors Python {@code _strip_base64_payload}.
     *
     * @param s the raw string
     * @return whitespace-stripped string
     * @since 0.2.0
     */
    public static String stripBase64Payload(String s) {
        if (s == null) { return ""; }
        return s.replaceAll("\\s+", "");
    }

    /**
     * If the API double-encoded a QR URL as base64, decode it to UTF-8 text.
     *
     * <p>Mirrors Python {@code _payload_from_possible_base64_text}.
     *
     * @param s the candidate string
     * @return decoded text starting with http/https/weixin, or null
     * @since 0.2.0
     */
    public static String payloadFromPossibleBase64Text(String s) {
        String payload = stripBase64Payload(s);
        if (payload.length() < 8) { return null; }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(payload);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (raw.length == 0 || raw.length > 8192) { return null; }
        String text;
        try {
            text = new String(raw, java.nio.charset.StandardCharsets.UTF_8).strip();
        } catch (Exception e) {
            return null;
        }
        if (text.startsWith("http://") || text.startsWith("https://") || text.startsWith("weixin://")) {
            return text;
        }
        return null;
    }

    /**
     * Guess the image MIME type from magic-number bytes.
     *
     * <p>Mirrors Python {@code _guess_image_mime_from_bytes}.
     *
     * @param head the first bytes of the image
     * @return the MIME type, or null if unrecognized
     * @since 0.2.0
     */
    public static String guessImageMimeFromBytes(byte[] head) {
        if (head == null || head.length < 12) { return null; }
        if (startsWith(head, new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', (byte) 0x1A, '\n'})) {
            return "image/png";
        }
        if (startsWith(head, new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF})) {
            return "image/jpeg";
        }
        if (startsWith(head, "GIF87a".getBytes(StandardCharsets.US_ASCII)) || startsWith(head, "GIF89a".getBytes(StandardCharsets.US_ASCII))) {
            return "image/gif";
        }
        if (head.length >= 12 && startsAt(head, 0, "RIFF".getBytes(StandardCharsets.US_ASCII))
                && startsAt(head, 8, "WEBP".getBytes(StandardCharsets.US_ASCII))) {
            return "image/webp";
        }
        return null;
    }

    /**
     * Validate that the decoded bytes form a plausible raster image.
     *
     * <p>Mirrors Python {@code _is_plausible_raster_image}.
     *
     * @param mime the MIME type from {@link #guessImageMimeFromBytes}
     * @param raw  the full decoded bytes
     * @return true if the bytes look like a valid image
     * @since 0.2.0
     */
    public static boolean isPlausibleRasterImage(String mime, byte[] raw) {
        if (raw == null || mime == null) { return false; }
        if ("image/png".equals(mime)) {
            if (raw.length < 64) { return false; }
            if (!(startsWith(raw, new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', (byte) 0x1A, '\n'})
                    && startsAt(raw, 12, "IHDR".getBytes(StandardCharsets.US_ASCII)))) {
                return false;
            }
            int width = readBigInt(raw, 16, 4);
            int height = readBigInt(raw, 20, 4);
            return width >= 1 && width <= 4096 && height >= 1 && height <= 4096;
        }
        if ("image/jpeg".equals(mime)) { return raw.length >= 100; }
        if ("image/gif".equals(mime)) { return raw.length >= 80; }
        if ("image/webp".equals(mime)) { return raw.length >= 64; }
        return false;
    }

    /**
     * Convert a base64 image string to a browser-usable data URL.
     *
     * <p>Mirrors Python {@code _coerce_base64_image_to_data_url}.
     *
     * @param s the base64 or data-URL string
     * @return the data URL, or null if not a valid image
     * @since 0.2.0
     */
    public static String coerceBase64ImageToDataUrl(String s) {
        if (s == null) { return null; }
        s = s.strip();
        if (s.isEmpty() || s.startsWith("http://") || s.startsWith("https://")) { return null; }
        String b64Payload;
        if (s.toLowerCase(Locale.ROOT).startsWith("data:image")) {
            String[] parts = s.split(",", 2);
            if (parts.length != 2) { return null; }
            b64Payload = stripBase64Payload(parts[1]);
        } else {
            b64Payload = stripBase64Payload(s);
        }
        if (b64Payload.isEmpty()) { return null; }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(b64Payload);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (raw.length < 12) { return null; }
        byte[] head = new byte[Math.min(16, raw.length)];
        System.arraycopy(raw, 0, head, 0, head.length);
        String mime = guessImageMimeFromBytes(head);
        if (mime == null || !isPlausibleRasterImage(mime, raw)) { return null; }
        String b64Out = Base64.getEncoder().encodeToString(raw);
        return "data:" + mime + ";base64," + b64Out;
    }

    /**
     * Normalize QR-code image content from various API forms (str / bytes / int list).
     *
     * <p>Mirrors Python {@code _as_qr_img_content_string}.
     *
     * @param v the raw value
     * @return base64 string, or empty if not convertible
     * @since 0.2.0
     */
    public static String asQrImgContentString(Object v) {
        if (v == null) { return ""; }
        if (v instanceof String s && !s.strip().isEmpty()) { return s.strip(); }
        if (v instanceof byte[] b) { return Base64.getEncoder().encodeToString(b); }
        if (v instanceof List<?> list && !list.isEmpty()) {
            try {
                byte[] b = new byte[list.size()];
                for (int i = 0; i < list.size(); i++) {
                    b[i] = (byte) (((Number) list.get(i)).intValue() & 0xFF);
                }
                return Base64.getEncoder().encodeToString(b);
            } catch (Exception e) {
                return "";
            }
        }
        return "";
    }

    /**
     * Build the QR-code display structure for the frontend.
     *
     * <p>Mirrors Python {@code build_wechat_qr_display}.
     *
     * @param qrData the get_bot_qrcode response
     * @return a map with {@code kind} and {@code value}, or null if no QR data
     * @since 0.2.0
     */
    public static Map<String, Object> buildWechatQrDisplay(Map<String, Object> qrData) {
        if (qrData == null) { return null; }
        String img = "";
        for (String key : new String[]{"qrcode_img_content", "qrcodeImgContent", "QRCodeImgContent"}) {
            String candidate = asQrImgContentString(qrData.get(key));
            if (!candidate.isEmpty()) {
                img = candidate;
                break;
            }
        }
        String qc = "";
        for (String key : new String[]{"qrcode", "QRCode"}) {
            Object v = qrData.get(key);
            if (v instanceof String s && !s.strip().isEmpty()) {
                qc = s.strip();
                break;
            }
        }
        if (!img.isEmpty()) {
            if (img.startsWith("http://") || img.startsWith("https://")) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("kind", "url");
                r.put("value", img);
                return r;
            }
            String dataUrl = coerceBase64ImageToDataUrl(img);
            if (dataUrl != null) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("kind", "data_url");
                r.put("value", dataUrl);
                return r;
            }
            String nested = payloadFromPossibleBase64Text(img);
            String toEncode = nested != null ? nested : img;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("kind", "encode");
            r.put("value", toEncode);
            return r;
        }
        if (qc.startsWith("http://") || qc.startsWith("https://")) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("kind", "url");
            r.put("value", qc);
            return r;
        }
        if (!qc.isEmpty()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("kind", "text");
            r.put("value", qc);
            return r;
        }
        return null;
    }

    /**
     * Format a tool-result payload as a displayable text message.
     *
     * <p>Mirrors Python {@code format_tool_result_message}.
     *
     * @param payload the tool result payload
     * @return the formatted text
     * @since 0.2.0
     */
    public static String formatToolResultMessage(Map<String, Object> payload) {
        if (payload == null) { return "[工具结果] 结果\n"; }
        Object nameVal = firstOrNull(payload.get("tool_name"), payload.get("name"));
        String toolName = strOrEmpty(nameVal);
        if (toolName.isEmpty()) { toolName = "工具结果"; }
        Object result = payload.get("result");
        String resultStr;
        if (result instanceof Map || result instanceof List) {
            try {
                resultStr = Json.stringify(result);
            } catch (Exception e) {
                resultStr = String.valueOf(result);
            }
        } else {
            resultStr = result != null ? String.valueOf(result) : "";
        }
        return ("[" + toolName + "] 结果\n" + resultStr).strip();
    }

    /**
     * Delete the credential file and return a cleaned config copy.
     *
     * <p>Mirrors Python {@code clear_wechat_bound_session}.
     *
     * @param conf the config map
     * @return a copy of the config with bot_token / ilink fields cleared
     * @since 0.2.0
     */
    public static Map<String, Object> clearWechatBoundSession(Map<String, Object> conf) {
        Map<String, Object> out = new LinkedHashMap<>(conf);
        String credDefault = "~/.wx-ai-bridge/credentials.json";
        String credPath = strOrEmpty(out.get("credential_file")).strip();
        if (credPath.isEmpty()) { credPath = credDefault; }
        Path path = expandPath(credPath);
        try {
            if (java.nio.file.Files.isRegularFile(path)) {
                java.nio.file.Files.delete(path);
                LOG.info("WechatChannel deleted local credential file: {}", path);
            }
        } catch (java.io.IOException e) {
            LOG.warn("WechatChannel failed to delete credential file: {}: {}", path, e.getMessage());
        }
        out.put("bot_token", "");
        out.put("ilink_bot_id", "");
        out.put("ilink_user_id", "");
        return out;
    }

    // ── byte-array helpers ─────────────────────────────

    private static boolean startsWith(byte[] data, byte[] prefix) {
        return startsAt(data, 0, prefix);
    }

    private static boolean startsAt(byte[] data, int offset, byte[] prefix) {
        if (data == null || prefix == null) { return false; }
        if (offset < 0 || offset + prefix.length > data.length) { return false; }
        for (int i = 0; i < prefix.length; i++) {
            if (data[offset + i] != prefix[i]) { return false; }
        }
        return true;
    }

    private static int readBigInt(byte[] data, int offset, int length) {
        int result = 0;
        for (int i = 0; i < length; i++) {
            result = (result << 8) | (data[offset + i] & 0xFF);
        }
        return result;
    }

    /**
     * Executor holder for async operations.
     *
     * @since 0.2.0
     */
    private static class ExecutorsHolder {
        static final java.util.concurrent.ExecutorService exec = ExecutorsHolder.createExecutor();

        private static java.util.concurrent.ExecutorService createExecutor() {
            return Threads.newCachedDaemonExecutor("wechat-async-");
        }
    }

    /**
     * Custom exception for WeChat sendmessage failures carrying {@code ret} and {@code response}.
     *
     * @since 0.2.0
     */
    public static class WechatSendMessageError extends RuntimeException {
        private final Integer ret;
        private final Map<String, Object> response;

        public WechatSendMessageError(String message, Integer ret, Map<String, Object> response) {
            super(message);
            this.ret = ret;
            this.response = response != null ? response : new LinkedHashMap<>();
        }

        public Integer getRet() { return ret; }
        public Map<String, Object> getResponse() { return response; }
    }

    /**
     * Per-session-key delta buffer with optional index-based ordering.
     *
     * <p>Mirrors Python's {@code StreamDeltaAccumulator}.
     *
     * @since 0.2.0
     */
    public static class StreamDeltaAccumulator {
        private final Map<String, StringBuilder> buffers = new ConcurrentHashMap<>();
        private final Map<String, Map<Integer, String>> indexPending = new ConcurrentHashMap<>();
        private final Map<String, Integer> indexCursor = new ConcurrentHashMap<>();

        /**
         * Append a chunk for a session.
         *
         * @param key   session key
         * @param chunk delta chunk
         * @param index optional ordering index
         * @return merged flushed text (empty if nothing contiguous)
         */
        public String addChunk(String key, String chunk, Integer index) {
            if (key == null || key.isEmpty() || chunk == null || chunk.isEmpty()) { return ""; }
            if (index != null) {
                Map<Integer, String> pending = indexPending.computeIfAbsent(key, k -> new ConcurrentHashMap<>());
                pending.put(index, chunk);
                int cursor = indexCursor.getOrDefault(key, 0);
                StringBuilder flushed = new StringBuilder();
                while (pending.containsKey(cursor)) {
                    flushed.append(pending.remove(cursor));
                    cursor++;
                }
                indexCursor.put(key, cursor);
                if (flushed.length() > 0) {
                    buffers.computeIfAbsent(key, k -> new StringBuilder()).append(flushed);
                    return flushed.toString();
                }
                return "";
            }
            buffers.computeIfAbsent(key, k -> new StringBuilder()).append(chunk);
            return "";
        }

        /**
         * Pop and return all buffered text for the key.
         *
         * @param key session key
         * @return buffered text, or empty string
         */
        public String flush(String key) {
            StringBuilder sb = buffers.remove(key);
            indexPending.remove(key);
            indexCursor.remove(key);
            return sb != null ? sb.toString() : "";
        }

        /**
         * Discard all buffers/cursors for the key.
         *
         * @param key session key
         */
        public void clear(String key) {
            buffers.remove(key);
            indexPending.remove(key);
            indexCursor.remove(key);
        }
    }
}
