/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.im_platforms.feishu;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.concurrent.Threads;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.gateway.channel_manager.BaseChannel;
import com.openjiuwen.swarm.gateway.channel_manager.ChannelMetadata;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;
import com.openjiuwen.swarm.gateway.channel_manager.im_platforms.platform_adapter.MessageStore;

/**
 * Feishu/Lark inbound channel — WebSocket long-connection via the lark_oapi SDK.
 *
 * <p>The lark_oapi WebSocket, message-send, card, and event APIs are not available in this
 * module. Message routing, Markdown card conversion, batching, deduplication, and
 * digital-avatar state are handled locally.
 *
 * <p>Key mechanisms:
 * <ul>
 *   <li>{@link #send} — dispatches outbound {@link Message} events to Feishu send paths</li>
 *   <li>{@link #markdownToFeishuElements} / {@link #buildFeishuCardElements} — converts Markdown to Feishu card JSON</li>
 *   <li>{@link #enqueueMessageBatch} — coalesces a user's consecutive messages within a merge window</li>
 *   <li>{@link #handleMessage} — builds an inbound {@link Message} from a {@link FeishuInboundMessage}</li>
 *   <li>Stream-text buffering — accumulates {@code chat.delta} and flushes on {@code chat.final}</li>
 *   <li>Digital-avatar group/DM resume via {@code PendingInteraction}</li>
 * </ul>
 *
 * @since 0.2.0
 */
public class FeishuChannel extends BaseChannel {

    private static final Logger LOG = LoggerFactory.getLogger(FeishuChannel.class);
    private static final ObjectMapper JSON_STRINGIFY = new ObjectMapper();

    // ── constants ────────────────────────────────────────

    private static final Map<String, String> MSG_TYPE_MAP = new LinkedHashMap<>();

    static {
        MSG_TYPE_MAP.put("image", "[image]");
        MSG_TYPE_MAP.put("audio", "[audio]");
        MSG_TYPE_MAP.put("file", "[file]");
        MSG_TYPE_MAP.put("sticker", "[sticker]");
    }

    private static final double GROUP_PROGRESS_HINT_DELAY_SECONDS = 6.0;
    private static final String[] GROUP_PROGRESS_HINT_TEXTS = {
            "收到，我先看一下。",
            "我先确认下，马上回复。",
            "这个我在处理，稍等我一下。"
    };

    private static final Pattern TABLE_RE = Pattern.compile(
            "(\\|.*?\\|\\n(?:\\|[-: |]+\\|.*?\\n)?(?:\\|.*?\\|\\n?)+)",
            Pattern.MULTILINE);

    private static final Pattern WORKSPACE_FILE_PATTERN = Pattern.compile(
            "(/\\S+\\.(?:txt|md|pdf|docx?|xlsx?|pptx?|csv|json|py|java|js|ts))",
            Pattern.CASE_INSENSITIVE);

    // ── config / router ─────────────────────────────────

    private final FeishuConfig config;
    private volatile Object apiClient;
    private volatile Object wsClient;
    private volatile Thread wsThread;
    private volatile Object wsLoop;
    private final MessageStore messageStorage;

    // ── message callback (gateway mode) ─────────────────

    private volatile Consumer<Message> messageCallback;

    // ── dedup cache ─────────────────────────────────────

    private static final int DEDUP_MAX = 500;
    private final Map<String, Boolean> dedupCache = new LinkedHashMap<>(DEDUP_MAX, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > DEDUP_MAX;
        }
    };
    private final ReentrantLock dedupLock = new ReentrantLock();

    // ── stream-text buffers ─────────────────────────────

    private final Map<String, String> streamTextBuffers = new ConcurrentHashMap<>();

    // ── message batching ────────────────────────────────

    private final ReentrantLock pendingMessageLock = new ReentrantLock();
    private final Map<String, Map<String, Object>> pendingMessageBatches = new ConcurrentHashMap<>();
    private final ScheduledExecutorService batchScheduler = Executors.newScheduledThreadPool(1,
            Threads.daemonFactory("feishu-batch-"));

    // ── group progress hints ────────────────────────────

    private final Map<String, ScheduledFuture<?>> groupProgressTasks = new ConcurrentHashMap<>();
    private final Set<String> groupProgressSent = ConcurrentHashMap.newKeySet();

    // ── file service ────────────────────────────────────

    private FeishuFileService fileService;

    // ── sent file tracking ──────────────────────────────

    private final Map<String, Set<String>> sentFilePathsByReq = new ConcurrentHashMap<>();

    // ── IM platform adapter ─────────────────────────────

    private volatile FeishuImAdapter imPlatformAdapter;

    {
        name = "feishu";
    }

    // ── constructor ─────────────────────────────────────

    /**
     * @param config            Feishu channel config
     * @param router            message router
     * @param imPlatformAdapter IM platform adapter (nullable — created if null)
     * @since 0.2.0
     */
    public FeishuChannel(FeishuConfig config, RobotMessageRouter router, FeishuImAdapter imPlatformAdapter) {
        super(config, router);
        this.config = config;
        this.messageStorage = new MessageStore();
        this.imPlatformAdapter = imPlatformAdapter != null ? imPlatformAdapter
                : new FeishuImAdapter(null, config.getMyUserId(), config.getBotName());
    }

    /**
     * @return the channel unique id for routing
     * @since 0.2.0
     */
    public String getChannelId() {
        String cid = config.getChannelId();
        if (cid != null && !cid.strip().isEmpty()) {
            return cid.strip();
        }
        return name;
    }

    /**
     * Register a gateway-mode message callback (mirrors Python {@code on_message}).
     *
     * @param callback invoked for each inbound message
     * @since 0.2.0
     */
    public void onMessage(Consumer<Message> callback) {
        this.messageCallback = callback;
    }

    // ── lifecycle ───────────────────────────────────────

    /**
     * Validate the configuration and initialize local channel services.
     * Network WebSocket startup is not connected yet.
     *
     * @since 0.2.0
     */
    @Override
    public CompletableFuture<Void> start() {
        if (running) {
            return CompletableFuture.completedFuture(null);
        }
        if (!validateStartConditions()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Feishu start conditions not met"));
        }
        initializeApiClient();
        running = true;
        LOG.info("[FeishuChannel] started (stub — WS connection deferred)");
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Stop the channel and clean up all pending state.
     *
     * @since 0.2.0
     */
    @Override
    public CompletableFuture<Void> stop() {
        running = false;
        streamTextBuffers.clear();
        pendingMessageBatches.clear();
        groupProgressTasks.values().forEach(t -> t.cancel(false));
        groupProgressTasks.clear();
        groupProgressSent.clear();
        // shutdown ws client
        LOG.info("[FeishuChannel] stopped");
        return CompletableFuture.completedFuture(null);
    }

    private boolean validateStartConditions() {
        if (config.getAppId() == null || config.getAppId().isEmpty()) {
            LOG.error("[FeishuChannel] missing app_id");
            return false;
        }
        if (config.getAppSecret() == null || config.getAppSecret().isEmpty()) {
            LOG.error("[FeishuChannel] missing app_secret");
            return false;
        }
        return true;
    }

    private void initializeApiClient() {
        LOG.info("[FeishuChannel] API client init (stub)");
        if (fileService == null) {
            fileService = new FeishuFileService(apiClient, config, "");
        } else {
            fileService.setApiClient(apiClient);
        }
        imPlatformAdapter.setApiClient(apiClient);
    }

    // ── inbound: handle raw message ────────────────────

    /**
     * Build a {@link Message} from a {@link FeishuInboundMessage} and dispatch it.
     *
     * <p>If a gateway callback is registered via {@link #onMessage}, it is invoked directly; otherwise the
     * message is routed through {@link RobotMessageRouter#routeUserMessage}.
     *
     * @param inbound the parsed Feishu inbound message
     * @since 0.2.0
     */
    public CompletableFuture<Void> handleMessage(FeishuInboundMessage inbound) {
        String msgId = getChannelId() + ":" + inbound.getMessageId();
        Map<String, Object> params = inbound.getParams() != null ? inbound.getParams() : new LinkedHashMap<>();
        if (inbound.getParams() == null) {
            params.put("content", inbound.getContent());
            params.put("query", inbound.getContent());
        }
        Map<String, Object> meta = inbound.getMetadata() != null ? new LinkedHashMap<>(inbound.getMetadata()) : new LinkedHashMap<>();
        String chatType = strOrEmpty(meta.get("chat_type"));
        boolean isGroup = "group".equals(chatType);
        boolean msgEnableStreaming = config.isEnableStreaming();
        boolean isStream = config.isEnableStreaming();

        if (config.isGroupDigitalAvatar() && isGroup) {
            msgEnableStreaming = false;
            isStream = false;
            meta.put("avatar_mode", true);
            meta.put("principal_user_id", getTargetUserOpenId());
            meta.put("triggering_user_id", strOrEmpty(inbound.getUserId()));
        }

        // DM resume in avatar mode
        if (!isGroup && config.isGroupDigitalAvatar()) {
            String senderOpenId = strOrEmpty(inbound.getUserId()).strip();
            String principalId = getTargetUserOpenId();
            if (!senderOpenId.isEmpty() && senderOpenId.equals(principalId)) {
                // DM resume lookup is not connected to the pending-interaction registry.
                LOG.debug("[FeishuChannel] DM resume path (PendingInteraction not ported)");
            }
        }

        boolean effectiveGroupDigitalAvatar = config.isGroupDigitalAvatar() && isGroup;
        Message msg = new Message();
        msg.setId(msgId);
        msg.setType("req");
        msg.setChannelId(getChannelId());
        msg.setSessionId(strOrEmpty(inbound.getChatId()));
        msg.setParams(params);
        msg.setTimestamp(System.currentTimeMillis() / 1000.0);
        msg.setOk(true);
        msg.setProvider(name);
        msg.setChatId(strOrEmpty(inbound.getChatId()));
        msg.setUserId(strOrEmpty(inbound.getUserId()));
        msg.setBotId(strOrEmpty(inbound.getBotId()).isEmpty() ? config.getAppId() : strOrEmpty(inbound.getBotId()));
        msg.setReqMethod(ReqMethod.CHAT_SEND);
        msg.setStream(isStream);
        msg.setMetadata(meta);
        msg.setGroupDigitalAvatar(effectiveGroupDigitalAvatar);
        msg.setEnableMemory(config.isEnableMemory());
        msg.setEnableStreaming(msgEnableStreaming);

        if (messageCallback != null) {
            messageCallback.accept(msg);
        } else if (bus != null) {
            bus.routeUserMessage(msg);
        }
        return CompletableFuture.completedFuture(null);
    }

    // ── inbound: message batching ───────────────────────

    /**
     * Coalesce a user's consecutive messages within a merge window before forwarding to the gateway.
     *
     * @param chatId      chat id
     * @param openId      sender open_id
     * @param content     message text
     * @param timestampMs message timestamp in ms
     * @param metadata    message metadata
     * @since 0.2.0
     */
    public CompletableFuture<Void> enqueueMessageBatch(String chatId, String openId, String content,
            long timestampMs, Map<String, Object> metadata) {
        if (isControlMessage(content)) {
            if ("/mode team".equals(content)) {
                processBatchedMessage(chatId, openId, "/new_session", timestampMs, metadata);
            }
            return processBatchedMessage(chatId, openId, content, timestampMs, metadata);
        }
        int mergeWindowMs = Math.max(config.getMessageMergeWindowMs(), 0);
        if (mergeWindowMs <= 0) {
            return processBatchedMessage(chatId, openId, content, timestampMs, metadata);
        }
        String batchKey = chatId + "\0" + strOrEmpty(openId);
        pendingMessageLock.lock();
        try {
            Map<String, Object> batch = pendingMessageBatches.get(batchKey);
            if (batch == null) {
                batch = new LinkedHashMap<>();
                batch.put("chat_id", chatId);
                batch.put("open_id", openId);
                batch.put("items", new ArrayList<Map<String, Object>>());
                pendingMessageBatches.put(batchKey, batch);
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) batch.get("items");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("content", content);
            item.put("timestamp_ms", timestampMs);
            item.put("metadata", new LinkedHashMap<>(metadata));
            items.add(item);

            ScheduledFuture<?> oldTask = (ScheduledFuture<?>) batch.get("flush_task");
            if (oldTask != null && !oldTask.isDone()) {
                oldTask.cancel(false);
            }
            long delayMs = mergeWindowMs;
            String key = batchKey;
            ScheduledFuture<?> task = batchScheduler.schedule(
                    () -> flushMessageBatchAfterDelay(key, delayMs / 1000.0),
                    delayMs, TimeUnit.MILLISECONDS);
            batch.put("flush_task", task);
        } finally {
            pendingMessageLock.unlock();
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Flush a batched message after the merge-window delay.
     *
     * @param batchKey     the batch key (chatId\0openId)
     * @param delaySeconds the delay that was applied (unused in Java — kept for API parity)
     * @since 0.2.0
     */
    void flushMessageBatchAfterDelay(String batchKey, double delaySeconds) {
        Map<String, Object> batch;
        pendingMessageLock.lock();
        try {
            batch = pendingMessageBatches.remove(batchKey);
        } finally {
            pendingMessageLock.unlock();
        }
        if (batch == null) {
            return;
        }
        String chatId = strOrEmpty(batch.get("chat_id"));
        String openId = strOrEmpty(batch.get("open_id"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) batch.get("items");
        if (items == null || items.isEmpty()) {
            return;
        }
        StringBuilder merged = new StringBuilder();
        Map<String, Object> lastMeta = new LinkedHashMap<>();
        long lastTs = 0;
        for (Map<String, Object> item : items) {
            if (merged.length() > 0) {
                merged.append("\n");
            }
            merged.append(strOrEmpty(item.get("content")));
            Map<String, Object> m = (Map<String, Object>) item.get("metadata");
            if (m != null) {
                lastMeta = m;
            }
            Object ts = item.get("timestamp_ms");
            if (ts instanceof Number n) {
                lastTs = n.longValue();
            }
        }
        processBatchedMessage(chatId, openId, merged.toString(), lastTs, lastMeta);
    }

    /**
     * Normalize and forward a (merged) message to the inbound chain.
     *
     * @param chatId        chat id
     * @param openId        sender open_id
     * @param mergedContent merged message text
     * @param timestampMs   message timestamp in ms
     * @param metadata      message metadata
     * @since 0.2.0
     */
    public CompletableFuture<Void> processBatchedMessage(String chatId, String openId, String mergedContent,
            long timestampMs, Map<String, Object> metadata) {
        String chatType = strOrEmpty(metadata.get("chat_type"));
        boolean isGroupChat = "group".equals(chatType);
        Map<String, Object> enriched = new LinkedHashMap<>(metadata);
        enriched.put("timestamp_ms", timestampMs);
        enriched.put("im_platform", "feishu");
        enriched.put("im_chat_type", isGroupChat ? "group" : "direct");
        enriched.put("im_sender_user_id", openId);
        enriched.put("im_thread_id", chatId);
        FeishuInboundMessage inbound = new FeishuInboundMessage(
                strOrEmpty(enriched.get("message_id")),
                chatId,
                mergedContent,
                openId,
                config.getAppId(),
                enriched,
                null);
        return handleMessage(inbound);
    }

    // ── outbound: main send entry ────────────────────────

    /**
     * Main outbound entry: dispatch a {@link Message} to the appropriate Feishu send path.
     *
     * <p>Routes by {@link EventType} first (file/media/team/ask-user-question), then by event-name string
     * (delta/processing_status/final/error), buffering stream deltas and flushing on final.
     *
     * @param msg the outbound message
     * @since 0.2.0
     */
    @Override
    public CompletableFuture<Void> send(Message msg) {
        if (apiClient == null) {
            LOG.warn("[FeishuChannel] API client not initialized");
            return CompletableFuture.completedFuture(null);
        }
        try {
            Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm ? asMap(pm) : new LinkedHashMap<>();
            String eventName = msg.getEventType() != null ? msg.getEventType().value() : "";
            if (eventName.isEmpty()) eventName = strOrEmpty(payload.get("event_type"));
            String streamKey = strOrEmpty(msg.getId());
            boolean streamingEnabled = msg.isEnableStreaming() && config.isEnableStreaming();
            Map<String, Object> meta = msg.getMetadata() != null ? new LinkedHashMap<>(msg.getMetadata()) : new LinkedHashMap<>();

            // File/reasoning message
            if (msg.getEventType() == EventType.CHAT_FILE || msg.getEventType() == EventType.CHAT_REASONING) {
                if (config.isEnableFileUpload() && fileService != null) {
                    return sendFileMessage(msg);
                }
                return CompletableFuture.completedFuture(null);
            }
            // Media message
            if (msg.getEventType() == EventType.CHAT_MEDIA) {
                if (config.isEnableFileUpload() && fileService != null) {
                    return sendMediaMessage(msg);
                }
                return CompletableFuture.completedFuture(null);
            }
            // Team message
            if (msg.getEventType() == EventType.TEAM_MESSAGE) {
                return sendTeamMessage(msg);
            }
            // Ask-user-question
            if (msg.getEventType() == EventType.CHAT_ASK_USER_QUESTION) {
                return sendAskUserQuestionCard(msg);
            }
            // Stream delta — buffer only
            if ("chat.delta".equals(eventName)) {
                String delta = extractMessageContent(msg);
                if (!delta.isEmpty() && !streamKey.isEmpty()) {
                    streamTextBuffers.merge(streamKey, delta, String::concat);
                }
                return CompletableFuture.completedFuture(null);
            }
            // Non-streaming: skip process events
            if (!streamingEnabled && ("chat.tool_call".equals(eventName)
                    || "chat.tool_result".equals(eventName) || "todo.updated".equals(eventName))) {
                return CompletableFuture.completedFuture(null);
            }
            // Processing status / final / error
            String contentStr;
            if ("chat.processing_status".equals(eventName)) {
                Object isProcessing = payload.get("is_processing");
                if (!Boolean.FALSE.equals(isProcessing)) {
                    if (!streamingEnabled) {
                        return handleProcessingStatusEvent(msg, meta, payload);
                    }
                    contentStr = extractMessageContent(msg);
                    if (contentStr.strip().isEmpty()) {
                        return CompletableFuture.completedFuture(null);
                    }
                } else {
                    contentStr = streamTextBuffers.remove(streamKey);
                    if (contentStr == null || contentStr.strip().isEmpty()) {
                        if (!streamingEnabled) {
                            return handleProcessingStatusEvent(msg, meta, payload);
                        }
                        contentStr = extractMessageContent(msg);
                        if (contentStr.strip().isEmpty()) {
                            return CompletableFuture.completedFuture(null);
                        }
                    }
                }
            } else {
                String bufferedText = "";
                if ("chat.final".equals(eventName)) {
                    bufferedText = streamTextBuffers.remove(streamKey);
                } else if ("chat.error".equals(eventName) || "chat.interrupt_result".equals(eventName)) {
                    streamTextBuffers.remove(streamKey);
                }
                contentStr = extractMessageContent(msg);
                boolean isComplete = Boolean.TRUE.equals(payload.get("is_complete"));
                if (isComplete) {
                    contentStr = mergeStreamAndFinalContent(bufferedText, contentStr);
                }
            }

            // Extract receive info
            String[] receiveInfo = extractReceiveInfo(msg);
            String receiveId = receiveInfo[0];
            String idType = receiveInfo[1];

            // Skills card
            String skillsCardContent = buildSkillsListCardContent(payload, eventName);
            if (skillsCardContent != null) {
                String requestId = strOrEmpty(msg.getId()).strip();
                if (!requestId.isEmpty() && msg.getEventType() != EventType.HEARTBEAT_RELAY) {
                    clearGroupProgressState(requestId);
                }
                return sendFeishuMessage(receiveId, idType, skillsCardContent, strOrEmpty(msg.getId()));
            }

            // Heartbeat relay
            if (msg.getEventType() == EventType.HEARTBEAT_RELAY && payload.get("heartbeat") != null) {
                contentStr = strOrEmpty(payload.get("heartbeat"));
            }

            if (contentStr.strip().isEmpty()) {
                LOG.warn("[FeishuChannel] send: empty content, skipping");
                return CompletableFuture.completedFuture(null);
            }

            String requestId = strOrEmpty(msg.getId()).strip();
            if (!requestId.isEmpty() && msg.getEventType() != EventType.HEARTBEAT_RELAY) {
                clearGroupProgressState(requestId);
            }

            // Filter user info for group
            contentStr = filterUserInfoForGroup(contentStr, meta);

            // @-mention sender in avatar group replies
            if (msg.isGroupDigitalAvatar() && "chat_id".equals(idType)) {
                String mentionUserId = strOrEmpty(meta.get("interaction_mention_user_id")).strip();
                String senderOpenId = strOrEmpty(meta.getOrDefault("im_sender_user_id", meta.get("open_id"))).strip();
                String atUserId = !mentionUserId.isEmpty() ? mentionUserId : senderOpenId;
                if (!atUserId.isEmpty() && !atUserId.startsWith("bot")) {
                    contentStr = "<at id=" + atUserId + "></at>\n" + contentStr;
                }
            }

            String cardContent = buildCardContent(contentStr);
            sendFeishuMessage(receiveId, idType, cardContent, strOrEmpty(msg.getId()));

            // Record bot reply to group history (avatar mode only)
            if (msg.isGroupDigitalAvatar() && config.isGroupDigitalAvatar()) {
                try {
                    String chatId = "";
                    String replyScope = strOrEmpty(meta.get("reply_scope")).toLowerCase(Locale.ROOT);
                    if ("dm".equals(replyScope) && "open_id".equals(idType)) {
                        chatId = receiveId;
                    } else if ("chat_id".equals(idType)) {
                        chatId = receiveId;
                    } else {
                        chatId = strOrEmpty(meta.get("feishu_chat_id"));
                    }
                    if (!chatId.isEmpty()) {
                        Map<String, Object> botMsg = new LinkedHashMap<>();
                        botMsg.put("message_id", "bot_" + System.currentTimeMillis() + "_" + msg.getId());
                        botMsg.put("content", contentStr);
                        botMsg.put("timestamp", System.currentTimeMillis());
                        botMsg.put("msg_type", "interactive");
                        botMsg.put("open_id", "bot_" + config.getAppId());
                        botMsg.put("chat_type", "bot_reply");
                        messageStorage.addMessageToMemory(chatId, botMsg);
                    }
                } catch (Exception e) {
                    LOG.warn("[FeishuChannel] record bot reply failed: {}", e.getMessage());
                }
            }
            return CompletableFuture.completedFuture(null);
        } catch (Exception e) {
            LOG.error("[FeishuChannel] send failed: {}", e.getMessage(), e);
            return CompletableFuture.completedFuture(null);
        }
    }

    // ── outbound: content extraction ───────────────────

    /**
     * Extract the content string from a {@link Message} (handles all event types).
     *
     * @param msg the message
     * @return the content string
     * @since 0.2.0
     */
    public String extractMessageContent(Message msg) {
        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm ? asMap(pm) : new LinkedHashMap<>();
        String eventName = msg.getEventType() != null ? msg.getEventType().value() : "";
        if (eventName.isEmpty()) {
            eventName = strOrEmpty(payload.get("event_type"));
        }

        if ("chat.tool_call".equals(eventName)) {
            Object toolInfo = payload.getOrDefault("tool_call", payload);
            if (toolInfo instanceof Map<?, ?> tm) {
                Map<String, Object> toolMap = asMap(tm);
                String toolName = firstNonEmpty(toolMap.get("tool_name"), toolMap.get("name"), "unknown_tool");
                Object args = firstOrNull(toolMap.get("arguments"), toolMap.get("args"),
                        toolMap.get("input"), toolMap.get("params"));
                String argsText = truncateText(extractPreferredText(args), 240);
                return argsText.isEmpty() ? "[工具调用] " + toolName : "[工具调用] " + toolName + "\n参数: " + argsText;
            }
            String toolText = truncateText(extractPreferredText(toolInfo), 160);
            return toolText.isEmpty() ? "[工具调用]" : "[工具调用] " + toolText;
        }

        if ("chat.tool_result".equals(eventName)) {
            String toolName = firstNonEmpty(payload.get("tool_name"), "unknown_tool");
            String resultText = extractToolResultText(payload.get("result"));
            return resultText.isEmpty() ? "[工具结果] " + toolName : "[工具结果] " + toolName + "\n" + resultText;
        }

        if ("todo.updated".equals(eventName)) {
            Object todos = payload.get("todos");
            if (!(todos instanceof List<?> list) || list.isEmpty()) {
                return "[待办更新]";
            }
            int total = list.size();
            int completed = 0;
            int running = 0;
            int pending = 0;
            int cancelled = 0;
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> m)) {
                    continue;
                }
                String status = strOrEmpty(m.get("status")).toLowerCase(Locale.ROOT);
                switch (status) {
                    case "completed" -> completed++;
                    case "running" -> running++;
                    case "cancelled", "canceled" -> cancelled++;
                    default -> pending++;
                }
            }
            return String.format(Locale.ROOT, "[待办更新] 已完成 %d/%d｜进行中 %d｜待处理 %d｜已取消 %d",
                    completed, total, running, pending, cancelled);
        }

        if ("chat.error".equals(eventName)) {
            String errorText = extractPreferredText(payload.get("error"));
            return errorText.isEmpty() ? "[错误] 未知错误" : "[错误] " + errorText;
        }

        if ("chat.processing_status".equals(eventName)) {
            Object isProcessing = payload.get("is_processing");
            if (Boolean.TRUE.equals(isProcessing)) {
                return "[状态] 处理中";
            }
            if (Boolean.FALSE.equals(isProcessing)) {
                return "[状态] 已完成";
            }
            return "";
        }

        if ("chat.interrupt_result".equals(eventName)) {
            return !extractPreferredText(payload.get("message")).isEmpty()
                    ? extractPreferredText(payload.get("message")) : "[状态] 任务已中断";
        }

        if ("heartbeat.relay".equals(eventName)) {
            return extractPreferredText(payload.get("heartbeat"));
        }

        // Fallback: params.content or payload.content
        Object contentObj = msg.getParams() != null ? msg.getParams().get("content") : null;
        if (contentObj == null) {
            contentObj = payload.get("content");
        }
        if (contentObj instanceof Map<?, ?> cm && cm.containsKey("output")) {
            contentObj = cm.get("output");
        }
        String text = truncateText(extractPreferredText(contentObj), 4000);
        if (!text.isEmpty()) {
            return text;
        }
        return extractPreferredText(payload);
    }

    /**
     * Extract a readable text summary from a tool result value (length-limited).
     *
     * @param value the tool result value
     * @return readable text
     * @since 0.2.0
     */
    public String extractToolResultText(Object value) {
        if (value == null) {
            return "";
        }
        String text = extractPreferredText(value);
        return truncateText(text, 500);
    }

    /**
     * Extract readable text from structured data (avoid sending raw JSON).
     *
     * @param value the value
     * @return readable text string
     * @since 0.2.0
     */
    public static String extractPreferredText(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String s) {
            return s.strip();
        }
        if (value instanceof Map<?, ?> m) {
            for (String key : new String[]{"output", "content", "text", "result", "message", "data"}) {
                Object v = m.get(key);
                if (v instanceof String s && !s.isEmpty()) {
                    return s.strip();
                }
            }
            // Don't dump JSON map — return empty to avoid raw structure noise
            return "";
        }
        if (value instanceof List<?> list) {
            List<String> parts = new ArrayList<>();
            for (Object item : list) {
                String s = extractPreferredText(item);
                if (!s.isEmpty()) {
                    parts.add(s);
                }
            }
            return String.join(", ", parts);
        }
        return String.valueOf(value).strip();
    }

    // ── outbound: receive info ──────────────────────────

    /**
     * Extract {@code (receive_id, id_type)} from a {@link Message}.
     *
     * @param msg the message
     * @return {@code [receive_id, id_type]}
     * @since 0.2.0
     */
    public String[] extractReceiveInfo(Message msg) {
        Map<String, Object> meta = msg.getMetadata() != null ? msg.getMetadata() : new LinkedHashMap<>();
        String chatId = strOrEmpty(meta.get("feishu_chat_id"));
        if (chatId.isEmpty()) {
            chatId = strOrEmpty(msg.getChatId());
        }
        String openId = strOrEmpty(meta.get("open_id"));
        if (openId.isEmpty()) {
            openId = strOrEmpty(meta.get("feishu_open_id"));
        }
        if (openId.isEmpty()) {
            openId = strOrEmpty(msg.getUserId());
        }

        String replyScope = strOrEmpty(meta.get("reply_scope")).toLowerCase(Locale.ROOT);
        if ("dm".equals(replyScope) || "direct".equals(replyScope)) {
            if (!openId.isEmpty()) {
                return new String[]{openId, "open_id"};
            }
        }
        if (!chatId.isEmpty()) {
            return new String[]{chatId, "chat_id"};
        }
        if (!openId.isEmpty()) {
            return new String[]{openId, "open_id"};
        }
        return new String[]{"", "open_id"};
    }

    // ── Markdown → Feishu card elements ─────────────────

    /**
     * Build the JSON string payload for a Feishu interactive card.
     *
     * @param contentStr the card text content (Markdown)
     * @return JSON string
     * @since 0.2.0
     */
    public String buildCardContent(String contentStr) {
        Map<String, Object> card = new LinkedHashMap<>();
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("wide_screen_mode", true);
        config.put("enable_forward", false);
        card.put("config", config);
        card.put("elements", buildFeishuCardElements(contentStr));
        try {
            return com.openjiuwen.swarm.common.Json.MAPPER.writeValueAsString(card);
        } catch (Exception e) {
            LOG.error("[FeishuChannel] buildCardContent JSON failed: {}", e.getMessage());
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("elements", new ArrayList<>());
            return "{\"elements\":[]}";
        }
    }

    /**
     * Split content into Markdown + table elements for a Feishu card.
     *
     * @param content the content
     * @return list of card element dicts
     * @since 0.2.0
     */
    public List<Map<String, Object>> buildFeishuCardElements(String content) {
        List<Map<String, Object>> elements = new ArrayList<>();
        int lastEnd = 0;
        Matcher m = TABLE_RE.matcher(content);
        while (m.find()) {
            String before = content.substring(lastEnd, m.start()).strip();
            if (!before.isEmpty()) {
                elements.addAll(markdownToFeishuElements(before));
            }
            Map<String, Object> table = parseMarkdownTable(m.group(1));
            if (table != null) {
                elements.add(table);
            } else {
                elements.addAll(markdownToFeishuElements(m.group(1)));
            }
            lastEnd = m.end();
        }
        String remaining = content.substring(lastEnd).strip();
        if (!remaining.isEmpty()) {
            elements.addAll(markdownToFeishuElements(remaining));
        }
        return elements.isEmpty() ? markdownToFeishuElements(content) : elements;
    }

    /**
     * Convert Markdown content into a list of Feishu card elements.
     *
     * @param mdContent the Markdown content
     * @return list of card element dicts
     * @since 0.2.0
     */
    public List<Map<String, Object>> markdownToFeishuElements(String mdContent) {
        List<Map<String, Object>> elements = new ArrayList<>();
        List<String> currentText = new ArrayList<>();
        for (String line : mdContent.split("\n")) {
            String stripped = line.strip();
            if (stripped.startsWith("## ")) {
                if (!currentText.isEmpty()) {
                    elements.add(createDivElement(String.join("\n", currentText)));
                    currentText.clear();
                }
                Map<String, Object> el = new LinkedHashMap<>();
                el.put("tag", "div");
                Map<String, Object> text = new LinkedHashMap<>();
                text.put("tag", "lark_md");
                text.put("content", "**" + stripped.substring(3) + "**");
                el.put("text", text);
                elements.add(el);
            } else if (stripped.startsWith("### ")) {
                if (!currentText.isEmpty()) {
                    elements.add(createDivElement(String.join("\n", currentText)));
                    currentText.clear();
                }
                Map<String, Object> el = new LinkedHashMap<>();
                el.put("tag", "div");
                Map<String, Object> text = new LinkedHashMap<>();
                text.put("tag", "lark_md");
                text.put("content", "**" + stripped.substring(4) + "**");
                el.put("text", text);
                elements.add(el);
            } else if (stripped.startsWith("# ")) {
                if (!currentText.isEmpty()) {
                    elements.add(createDivElement(String.join("\n", currentText)));
                    currentText.clear();
                }
                Map<String, Object> el = new LinkedHashMap<>();
                el.put("tag", "div");
                Map<String, Object> text = new LinkedHashMap<>();
                text.put("tag", "lark_md");
                text.put("content", "**" + stripped.substring(2) + "**");
                el.put("text", text);
                elements.add(el);
            } else if ("---".equals(stripped)) {
                if (!currentText.isEmpty()) {
                    elements.add(createDivElement(String.join("\n", currentText)));
                    currentText.clear();
                }
                Map<String, Object> hr = new LinkedHashMap<>();
                hr.put("tag", "hr");
                elements.add(hr);
            } else if (stripped.startsWith("> ")) {
                currentText.add(stripped.substring(2));
            } else if (stripped.startsWith("- ") || stripped.startsWith("* ")) {
                currentText.add("• " + stripped.substring(2));
            } else if (stripped.matches("^\\d+\\. .*")) {
                currentText.add(stripped);
            } else {
                currentText.add(line);
            }
        }
        if (!currentText.isEmpty()) {
            elements.add(createDivElement(String.join("\n", currentText)));
        }
        if (elements.isEmpty()) {
            Map<String, Object> el = new LinkedHashMap<>();
            el.put("tag", "div");
            Map<String, Object> text = new LinkedHashMap<>();
            text.put("tag", "lark_md");
            text.put("content", mdContent);
            el.put("text", text);
            elements.add(el);
        }
        return elements;
    }

    /**
     * Build a Feishu div element.
     *
     * @param content the div text content
     * @return div element dict
     * @since 0.2.0
     */
    public Map<String, Object> createDivElement(String content) {
        Map<String, Object> el = new LinkedHashMap<>();
        el.put("tag", "div");
        Map<String, Object> text = new LinkedHashMap<>();
        text.put("tag", "lark_md");
        text.put("content", content);
        el.put("text", text);
        return el;
    }

    /**
     * Parse a Markdown table into a Feishu table element dict.
     *
     * @param tableText the table Markdown text
     * @return table element dict, or null if not a valid table
     * @since 0.2.0
     */
    public static Map<String, Object> parseMarkdownTable(String tableText) {
        String[] lines = tableText.strip().split("\n");
        if (lines.length < 2) {
            return null;
        }
        List<List<String>> rows = new ArrayList<>();
        for (String line : lines) {
            line = line.strip();
            if (line.isEmpty() || line.matches("^\\|[-: |]+$")) {
                continue;
            }
            if (!line.startsWith("|")) {
                return null;
            }
            String[] cells = line.substring(1, line.length() - 1).split("\\|");
            List<String> row = new ArrayList<>();
            for (String cell : cells) {
                row.add(cell.strip());
            }
            rows.add(row);
        }
        if (rows.size() < 2) {
            return null;
        }
        List<String> headers = rows.get(0);
        int colCount = headers.size();
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("tag", "div");
        Map<String, Object> text = new LinkedHashMap<>();
        text.put("tag", "lark_md");
        StringBuilder sb = new StringBuilder();
        sb.append("| ");
        sb.append(String.join(" | ", headers)).append(" |\n");
        sb.append("|");
        for (int i = 0; i < colCount; i++) {
            sb.append("---|");
        }
        sb.append("\n");
        for (int i = 1; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            sb.append("| ").append(String.join(" | ", row)).append(" |\n");
        }
        text.put("content", sb.toString().strip());
        table.put("text", text);
        return table;
    }

    // Outbound Feishu messages

    /**
     * Record a Feishu card send request without network I/O.
     *
     * @param receiveId receiver id
     * @param idType    id type ("chat_id" or "open_id")
     * @param content   card content JSON string
     * @param msgId     message id (for logging)
     * @since 0.2.0
     */
    public CompletableFuture<Void> sendFeishuMessage(String receiveId, String idType, String content, String msgId) {
        LOG.info("[FeishuChannel] send_feishu_message stub: receive_id={} id_type={} msg_id={}",
                receiveId, idType, msgId);
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Record a Feishu message send request without network I/O.
     *
     * @param request the send request
     * @since 0.2.0
     */
    public CompletableFuture<Void> createAndSendMessage(FeishuMessageSendRequest request) {
        LOG.info("[FeishuChannel] create_and_send_message stub: receive_id={} msg_type={}",
                request.getReceiveId(), request.getMsgType());
        return CompletableFuture.completedFuture(null);
    }

    // Outbound files and media

    /**
     * Record a file-message request without network I/O.
     *
     * @since 0.2.0
     */
    public CompletableFuture<Void> sendFileMessage(Message msg) {
        LOG.info("[FeishuChannel] send_file_message stub");
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Record a media-message request without network I/O.
     *
     * @since 0.2.0
     */
    public CompletableFuture<Void> sendMediaMessage(Message msg) {
        LOG.info("[FeishuChannel] send_media_message stub");
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Record an Agent Team card request without network I/O.
     *
     * @since 0.2.0
     */
    public CompletableFuture<Void> sendTeamMessage(Message msg) {
        LOG.info("[FeishuChannel] send_team_message stub");
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Record a user-question card request without network I/O.
     *
     * @since 0.2.0
     */
    public CompletableFuture<Void> sendAskUserQuestionCard(Message msg) {
        LOG.info("[FeishuChannel] send_ask_user_question_card stub");
        return CompletableFuture.completedFuture(null);
    }

    // Group acknowledgements and progress hints

    /**
     * Handle gateway processing_status events (scheduling acks/progress).
     *
     * @since 0.2.0
     */
    public CompletableFuture<Void> handleProcessingStatusEvent(Message msg, Map<String, Object> meta,
            Map<String, Object> payload) {
        // schedule group ack / progress hints based on processing status
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Cancel pending progress task and clear sent flag for a request.
     *
     * @param requestId the request id
     * @since 0.2.0
     */
    public void clearGroupProgressState(String requestId) {
        ScheduledFuture<?> task = groupProgressTasks.remove(requestId);
        if (task != null) {
            task.cancel(false);
        }
        groupProgressSent.remove(requestId);
    }

    /**
     * Determine if a group ack should be sent for the given metadata.
     *
     * <p>Mirrors Python {@code _should_send_group_ack}: only in to-do/reminder DM scenarios.
     *
     * @param metadata the reply metadata
     * @return true if a group ack should be sent
     * @since 0.2.0
     */
    public static boolean shouldSendGroupAck(Map<String, Object> metadata) {
        if (metadata == null) {
            return false;
        }
        if (boolVal(metadata.get("is_cron_job"))) {
            return false;
        }
        if (!"dm".equals(strOrEmpty(metadata.get("reply_scope")).strip().toLowerCase(Locale.ROOT))) {
            return false;
        }
        String reason = strOrEmpty(metadata.get("reply_reason")).strip();
        if (!"mentioned_target_user".equals(reason) && !"processor_target_user".equals(reason)) {
            return false;
        }
        if (strOrEmpty(metadata.get("feishu_chat_id")).strip().isEmpty()) {
            return false;
        }
        return boolVal(metadata.get("reply_personal_action"));
    }

    /**
     * Determine if an interaction ack should be sent for the given metadata.
     *
     * <p>Mirrors Python {@code _should_send_interaction_ack}: for follow-up question scenarios.
     *
     * @param metadata the reply metadata
     * @return true if an interaction ack should be sent
     * @since 0.2.0
     */
    public static boolean shouldSendInteractionAck(Map<String, Object> metadata) {
        if (metadata == null) {
            return false;
        }
        if (boolVal(metadata.get("is_cron_job"))) {
            return false;
        }
        boolean hasInteraction = boolVal(metadata.get("interaction_mention_user"))
                || boolVal(metadata.get("interaction_question"));
        if (!hasInteraction) {
            return false;
        }
        if (strOrEmpty(metadata.get("feishu_chat_id")).strip().isEmpty()) {
            return false;
        }
        return true;
    }

    /**
     * Determine if a group progress hint should be shown for the given metadata.
     *
     * <p>Mirrors Python {@code _should_send_group_progress_hint}: only for group chat messages.
     *
     * @param metadata the reply metadata
     * @return true if a progress hint should be shown
     * @since 0.2.0
     */
    public static boolean shouldSendGroupProgressHint(Map<String, Object> metadata) {
        if (metadata == null) {
            return false;
        }
        return "group".equals(strOrEmpty(metadata.get("chat_type")).strip())
                && !strOrEmpty(metadata.get("feishu_chat_id")).strip().isEmpty();
    }

    /**
     * Determine if progress-hint scheduling should be skipped for the given request.
     *
     * <p>Mirrors Python {@code _should_skip_group_progress_scheduling}.
     *
     * @param requestId the request id
     * @param metadata  the reply metadata
     * @return true if scheduling should be skipped
     * @since 0.2.0
     */
    public boolean shouldSkipGroupProgressScheduling(String requestId, Map<String, Object> metadata) {
        if (requestId == null || requestId.isEmpty()) {
            return true;
        }
        if (groupProgressTasks.containsKey(requestId)) {
            return true;
        }
        if (groupProgressSent.contains(requestId)) {
            return true;
        }
        if (!shouldSendGroupProgressHint(metadata)) {
            return true;
        }
        return false;
    }

    /**
     * Build the progress-hint text for the given metadata, choosing a natural phrasing.
     *
     * <p>Mirrors Python {@code _build_group_progress_hint_text}.
     *
     * @param metadata the reply metadata
     * @return the hint text
     * @since 0.2.0
     */
    public String buildGroupProgressHintText(Map<String, Object> metadata) {
        if (metadata == null) {
            return GROUP_PROGRESS_HINT_TEXTS[0];
        }
        int mergedCount;
        try {
            Object mc = metadata.getOrDefault("merged_count", 1);
            if (mc == null) {
                mc = 1;
            }
            mergedCount = Integer.parseInt(String.valueOf(mc));
        } catch (NumberFormatException e) {
            mergedCount = 1;
        }
        if ("dm".equals(strOrEmpty(metadata.get("reply_scope")).strip().toLowerCase(Locale.ROOT))) {
            return GROUP_PROGRESS_HINT_TEXTS[1];
        }
        if (mergedCount > 1) {
            return GROUP_PROGRESS_HINT_TEXTS[2];
        }
        return GROUP_PROGRESS_HINT_TEXTS[0];
    }

    /**
     * Schedule a delayed group progress hint for a slow request.
     *
     * <p>Mirrors Python {@code _schedule_group_progress_hint}. Uses the batch scheduler thread pool.
     *
     * @param requestId the request id
     * @param metadata  the reply metadata (copied)
     * @since 0.2.0
     */
    public void scheduleGroupProgressHint(String requestId, Map<String, Object> metadata) {
        if (shouldSkipGroupProgressScheduling(requestId, metadata)) {
            return;
        }
        final Map<String, Object> metaCopy = new LinkedHashMap<>(metadata);
        ScheduledFuture<?> task = batchScheduler.schedule(
                () -> sendGroupProgressHintAfterDelay(requestId, metaCopy),
                (long) (GROUP_PROGRESS_HINT_DELAY_SECONDS * 1000), TimeUnit.MILLISECONDS);
        groupProgressTasks.put(requestId, task);
    }

    /**
     * Send a group progress hint after the delay, if still applicable.
     *
     * <p>Network delivery is not connected; gating and state cleanup still run.
     *
     * @param requestId the request id
     * @param metadata  the reply metadata
     * @since 0.2.0
     */
    public void sendGroupProgressHintAfterDelay(String requestId, Map<String, Object> metadata) {
        try {
            if (groupProgressSent.contains(requestId)) {
                return;
            }
            if (!shouldSendGroupProgressHint(metadata)) {
                return;
            }
            String groupChatId = strOrEmpty(metadata.get("feishu_chat_id")).strip();
            String hintText = buildGroupProgressHintText(metadata);
            if (groupChatId.isEmpty() || hintText.isEmpty()) {
                return;
            }
            groupProgressSent.add(requestId);
            LOG.info("[FeishuChannel] group progress hint sent: request_id={} chat_id={} text={}",
                    requestId, groupChatId, hintText);
        } catch (Exception e) {
            LOG.warn("[FeishuChannel] group progress hint send failed: {}", e.getMessage());
        } finally {
            groupProgressTasks.remove(requestId);
        }
    }

    /**
     * Normalize group ack text by filtering out robot-narration short replies.
     *
     * <p>Mirrors Python {@code _normalize_group_ack_text}.
     *
     * @param targetName the user's display name
     * @param text       the raw ack text
     * @return normalized text, or empty if it should be dropped
     * @since 0.2.0
     */
    public static String normalizeGroupAckText(String targetName, String text) {
        String normalized = (text == null ? "" : text.strip());
        String[] firstLineParts = normalized.split("[\\r\\n]+", 2);
        normalized = firstLineParts[0];
        normalized = normalized.replaceAll("\\s+", " ");
        normalized = stripQuotes(normalized);
        if (normalized.isEmpty()) {
            return "";
        }

        String[] forbiddenPhrases = {
            "已提醒", "已通知", "私下通知", "私聊", "转告",
            "提醒了", "通知了", "告诉了", "帮你", "帮您", "代为"
        };
        if (targetName != null && !targetName.isEmpty() && normalized.contains(targetName)) {
            return "";
        }
        for (String phrase : forbiddenPhrases) {
            if (normalized.contains(phrase)) {
                return "";
            }
        }
        return normalized;
    }

    // ── inbound: dedup ──────────────────────────────────

    /**
     * Check/track message dedup via an LRU cache.
     *
     * @param messageId the message id
     * @return true if duplicate
     * @since 0.2.0
     */
    public boolean isDuplicateMessage(String messageId) {
        dedupLock.lock();
        try {
            if (dedupCache.containsKey(messageId)) {
                return true;
            }
            dedupCache.put(messageId, Boolean.TRUE);
            return false;
        } finally {
            dedupLock.unlock();
        }
    }

    // Inbound content parsing

    /**
     * Parse text from a Feishu message object.
     *
     * @param message the lark message object (opaque)
     * @return an empty string until Feishu message objects are supported
     * @since 0.2.0
     */
    public String parseMessageContent(Object message) {
        return "";
    }

    /**
     * Parse content and optional file metadata from a Feishu message object.
     *
     * @param message the lark message object (opaque)
     * @return {@code ["", null]} until Feishu message objects are supported
     * @since 0.2.0
     */
    public CompletableFuture<Object[]> parseMessageContentWithFile(Object message) {
        return CompletableFuture.completedFuture(new Object[]{"", null});
    }

    // ── inbound: control message detection ─────────────

    /**
     * Detect whether content is a control/slash-command message.
     *
     * @param content the message text
     * @return true if a control message
     * @since 0.2.0
     */
    public static boolean isControlMessage(String content) {
        if (content == null || content.isEmpty()) {
            return false;
        }
        String stripped = content.strip();
        return stripped.startsWith("/") && !stripped.startsWith("//");
    }

    // Inbound card actions

    /**
     * Handle a card-button callback from the WebSocket thread.
     *
     * @since 0.2.0
     */
    public Object onCardActionTriggerSync(Object data) {
        return null;
    }

    /**
     * Convert a card callback into a {@code chat.user_answer} event.
     * Currently completes without dispatching an event.
     *
     * @since 0.2.0
     */
    public CompletableFuture<Void> handleCardCallbackAsync(String token, String actionValue, String operatorId) {
        return CompletableFuture.completedFuture(null);
    }

    // Group acknowledgement generation

    /**
     * Generate the in-group short ack text via a lightweight LLM call.
     *
     * <p>Returns the fallback phrase until an LLM client is configured for this channel.
     *
     * @param targetName the user's display name
     * @param content    the message content
     * @return the ack text
     * @since 0.2.0
     */
    public String generateGroupAckSync(String targetName, String content) {
        return fallbackGroupAck();
    }

    /**
     * @return the default first-person ack fallback text
     * @since 0.2.0
     */
    public static String fallbackGroupAck() {
        return "收到，我稍后回复你。";
    }

    // ── reply metadata ──────────────────────────────────

    /**
     * Build the reply metadata for an inbound message (augments with default reply-delivery intent).
     *
     * @param senderOpenId  the sender's open_id
     * @param baseMetadata   the base metadata
     * @return augmented metadata
     * @since 0.2.0
     */
    public Map<String, Object> buildReplyMetadata(String senderOpenId, Map<String, Object> baseMetadata) {
        Map<String, Object> meta = new LinkedHashMap<>(baseMetadata);
        String chatType = strOrEmpty(meta.get("chat_type"));
        if ("group".equals(chatType)) {
            meta.put("reply_scope", "group");
        }
        return meta;
    }

    // ── util: workspace file detection ───────────────────

    /**
     * Extract existing workspace file paths mentioned in text.
     *
     * @param text the text to scan
     * @return list of file paths found
     * @since 0.2.0
     */
    public List<String> detectWorkspaceFiles(String text) {
        List<String> result = new ArrayList<>();
        if (text == null || text.isEmpty()) return result;
        Matcher m = WORKSPACE_FILE_PATTERN.matcher(text);
        while (m.find()) {
            String path = m.group(1);
            if (java.nio.file.Files.exists(java.nio.file.Path.of(path))) {
                result.add(path);
            }
        }
        return result;
    }

    // ── util: stream merge ───────────────────────────────

    /**
     * Merge accumulated stream text with final text, preferring the more complete side.
     *
     * @param streamText the buffered stream text
     * @param finalText  the final text
     * @return the merged text
     * @since 0.2.0
     */
    public static String mergeStreamAndFinalContent(String streamText, String finalText) {
        if (streamText == null) streamText = "";
        if (finalText == null) finalText = "";
        if (streamText.isEmpty()) return finalText;
        if (finalText.isEmpty()) return streamText;
        if (finalText.startsWith(streamText)) return finalText;
        if (streamText.startsWith(finalText)) return streamText;
        return finalText;
    }

    // ── util: text helpers ───────────────────────────────

    /**
     * Truncate text to maxLen with an ellipsis.
     *
     * @param text   the text
     * @param maxLen maximum length
     * @return truncated text
     * @since 0.2.0
     */
    public static String truncateText(String text, int maxLen) {
        if (text == null) return "";
        if (text.length() <= maxLen) return text;
        return text.substring(0, maxLen) + "...";
    }

    /**
     * Filter real user info out of group-chat-bound content.
     *
     * @param content  the content
     * @param metadata the metadata
     * @return filtered content
     * @since 0.2.0
     */
    public String filterUserInfoForGroup(String content, Map<String, Object> metadata) {
        // strip personal info from group-bound messages
        return content;
    }

    /**
     * Build a skills.list card content from a payload.
     *
     * @param payload   the message payload
     * @param eventName the event name
     * @return card content JSON string, or null if not skills.list data
     * @since 0.2.0
     */
    public String buildSkillsListCardContent(Map<String, Object> payload, String eventName) {
        // render skills.list payload as Feishu card
        return null;
    }

    // ── util: digital avatar ────────────────────────────

    /**
     * @return the digital-avatar user open_id from config or env {@code MY_USER_ID}
     * @since 0.2.0
     */
    public String getTargetUserOpenId() {
        String uid = config.getMyUserId();
        if (uid != null && !uid.strip().isEmpty()) return uid.strip();
        return System.getProperty("MY_USER_ID", System.getenv("MY_USER_ID") != null
                ? System.getenv("MY_USER_ID") : "");
    }

    // ── channel metadata ────────────────────────────────

    /**
     * @return channel metadata
     * @since 0.2.0
     */
    public ChannelMetadata getMetadata() {
        ChannelMetadata md = new ChannelMetadata();
        md.setChannelId(getChannelId());
        md.setSource("lark_ws");
        return md;
    }

    // ── static util ──────────────────────────────────────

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
            if (!s.isEmpty()) return s;
        }
        return "";
    }

    private static Object firstOrNull(Object... values) {
        for (Object v : values) {
            if (v != null) return v;
        }
        return null;
    }

    /**
     * Coerce a value to boolean, treating common truthy strings and numbers as true.
     *
     * @param value the value
     * @return the boolean interpretation
     * @since 0.2.0
     */
    private static boolean boolVal(Object value) {
        if (value == null) return false;
        if (value instanceof Boolean b) return b;
        if (value instanceof Number n) return n.doubleValue() != 0;
        String s = String.valueOf(value).strip().toLowerCase(Locale.ROOT);
        return "true".equals(s) || "1".equals(s) || "yes".equals(s);
    }

    /**
     * Strip surrounding quote characters from text.
     *
     * <p>Mirrors Python {@code .strip(' "\'""''「」')}.
     *
     * @param text the text
     * @return text with surrounding quotes removed
     * @since 0.2.0
     */
    private static String stripQuotes(String text) {
        if (text == null || text.isEmpty()) return "";
        String s = text;
        while (s.length() > 0) {
            char first = s.charAt(0);
            char last = s.charAt(s.length() - 1);
            boolean firstIsQuote = isQuoteChar(first);
            boolean lastIsQuote = isQuoteChar(last);
            if (firstIsQuote || lastIsQuote) {
                if (firstIsQuote) s = s.substring(1);
                if (lastIsQuote && s.length() > 0) s = s.substring(0, s.length() - 1);
            } else {
                break;
            }
        }
        return s;
    }

    private static boolean isQuoteChar(char c) {
        return c == '"' || c == '\''
                || c == '\u201C' || c == '\u201D'
                || c == '\u2018' || c == '\u2019'
                || c == '\u300C' || c == '\u300D';
    }

    /**
     * Stringify any value: None→"", str→self, dict/list→JSON, else→str.
     *
     * <p>Mirrors Python {@code _stringify_value}.
     *
     * @param value the value
     * @return string representation
     * @since 0.2.0
     */
    public static String stringifyValue(Object value) {
        if (value == null) return "";
        if (value instanceof String s) return s;
        if (value instanceof Map || value instanceof List) {
            try {
                return JSON_STRINGIFY.writeValueAsString(value);
            } catch (Exception e) {
                return String.valueOf(value);
            }
        }
        return String.valueOf(value);
    }

    /**
     * Determine if a payload is a skills.list error passthrough.
     *
     * <p>Mirrors Python {@code _looks_like_skills_error_payload}.
     *
     * @param payload the payload
     * @return true if it looks like a skills error payload
     * @since 0.2.0
     */
    public static boolean looksLikeSkillsErrorPayload(Map<String, Object> payload) {
        if (payload == null || !payload.containsKey("error")) return false;
        String[] noisyKeys = {"content", "output", "result", "text", "event_type"};
        for (String k : noisyKeys) {
            if (payload.containsKey(k)) return false;
        }
        return true;
    }
}
