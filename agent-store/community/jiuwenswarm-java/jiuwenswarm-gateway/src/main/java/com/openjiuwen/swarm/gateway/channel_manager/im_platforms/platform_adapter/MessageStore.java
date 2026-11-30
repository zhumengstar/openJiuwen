/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.im_platforms.platform_adapter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.gateway.im_pipeline.IMPlatformAdapter;

/**
 * Shared group-chat history store backed by JSON files on disk.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.im_platforms.platform_adapter.message.MessageStore}.
 * Each group chat ({@code chat_id}) gets its own JSON file under
     * {@code ~/.jiuwenswarm-java/agent/workspace/memory/group_chat/<chat_id>.json}; a legacy
 * unified file {@code feishu_memory.json} is kept for backward compatibility.
 *
 * <p>{@link #fetchHistoryFromFeishu} currently returns an empty list because remote
 * history retrieval is not connected. Local history remains available.
 *
 * @since 0.2.0
 */
public class MessageStore {

    private static final Logger LOG = LoggerFactory.getLogger(MessageStore.class);

    /** Placeholders for non-text message types, mirroring Python's {@code MSG_TYPE_MAP}. */
    private static final Map<String, String> MSG_TYPE_MAP = Map.of(
            "image", "[image]",
            "audio", "[audio]",
            "file", "[file]",
            "sticker", "[sticker]");

    private final Path memoryDir;
    private final Path memoryFile;
    private final ReentrantLock memoryLock = new ReentrantLock();

    private Object apiClient;
    private IMPlatformAdapter platformAdapter;

    /**
     * Default constructor; resolves the memory directory from {@link Paths}.
     *
     * @since 0.2.0
     */
    public MessageStore() {
        this(Paths.getAgentMemoryDir().resolve("group_chat"));
    }

    /**
     * Construct with an explicit memory directory (primarily for tests).
     *
     * @param memoryDir the group-chat memory directory
     * @since 0.2.0
     */
    public MessageStore(Path memoryDir) {
        this.memoryDir = memoryDir;
        this.memoryFile = memoryDir.resolve("feishu_memory.json");
    }

    /**
     * Construct with an API client and platform adapter.
     *
     * @param apiClient       optional Feishu API client
     * @param platformAdapter platform adapter for user-name resolution
     * @since 0.2.0
     */
    public MessageStore(Object apiClient, IMPlatformAdapter platformAdapter) {
        this();
        this.apiClient = apiClient;
        this.platformAdapter = platformAdapter;
    }

    /**
     * Set the Feishu API client.
     *
     * @param apiClient Feishu API client instance
     * @since 0.2.0
     */
    public void setApiClient(Object apiClient) {
        this.apiClient = apiClient;
        LOG.info("Feishu API client set up");
    }

    /**
     * Set the platform adapter.
     *
     * @param platformAdapter platform adapter instance
     * @since 0.2.0
     */
    public void setPlatformAdapter(IMPlatformAdapter platformAdapter) {
        this.platformAdapter = platformAdapter;
        LOG.info("Platform adapter set up");
    }

    /**
     * Resolve a user display name by open_id, preferring the platform adapter.
     *
     * <p>Mirrors Python's {@code get_user_name_by_open_id}. If a platform adapter is set,
     * delegates to {@link IMPlatformAdapter#resolveUserDisplayName}; otherwise returns
     * empty string.
     *
     * @param openId user open_id
     * @return user display name, or empty string if unavailable
     * @since 0.2.0
     */
    public String getUserNameByOpenId(String openId) {
        if (platformAdapter != null) {
            return platformAdapter.resolveUserDisplayName(openId);
        }
        return "";
    }

    /**
     * Get the memory file path for a specific group chat.
     *
     * @param chatId group chat id
     * @return path to the chat's JSON memory file
     * @since 0.2.0
     */
    public Path getMemoryFilePath(String chatId) {
        return memoryDir.resolve(chatId + ".json");
    }

    /**
     * Load the memory file for a chat (or the legacy unified file).
     *
     * <p>When {@code chatId} is non-null, loads {@code <chatId>.json} as a list of message
     * dicts; otherwise loads the unified {@code feishu_memory.json} as a dict of chat-id →
     * message-list. Missing files yield an empty list / empty map.
     *
     * @param chatId chat id, or {@code null} to load the legacy unified file
     * @return list of message maps (per-chat) or map of chat-id → list (unified); never {@code null}
     * @since 0.2.0
     */
    public Object loadMemory(String chatId) {
        memoryLock.lock();
        try {
            if (chatId != null) {
                Path memoryFile = getMemoryFilePath(chatId);
                LOG.info("[debug] _load_memory: group memory file path={}, exists={}", memoryFile, Files.exists(memoryFile));
                if (!Files.exists(memoryFile)) {
                    LOG.info("[debug] _load_memory: group memory file does not exist, returning empty list: chat_id={}", chatId);
                    return new ArrayList<Map<String, Object>>();
                }
                try {
                    String content = Files.readString(memoryFile);
                    Object data = Json.MAPPER.readValue(content, Object.class);
                    if (data instanceof List<?>) {
                        LOG.info("[debug] _load_memory: group memory loaded, message count={}, chat_id={}", ((List<?>) data).size(), chatId);
                        @SuppressWarnings({"unchecked", "rawtypes"})
                        List<Map<String, Object>> typed = new ArrayList<>((List) data);
                        return typed;
                    }
                    return new ArrayList<Map<String, Object>>();
                } catch (Exception e) {
                    LOG.warn("[debug] failed to load group memory file: {}, chat_id={}", e.getMessage(), chatId);
                    return new ArrayList<Map<String, Object>>();
                }
            }

            LOG.info("[debug] _load_memory: unified memory file path={}, exists={}", memoryFile, Files.exists(memoryFile));
            if (!Files.exists(memoryFile)) {
                LOG.info("[debug] _load_memory: unified memory file does not exist, returning empty map");
                return new LinkedHashMap<String, Object>();
            }
            try {
                String content = Files.readString(memoryFile);
                Object data = Json.MAPPER.readValue(content, Object.class);
                if (data instanceof Map<?, ?>) {
                    LOG.info("[debug] _load_memory: unified memory loaded, session count={}", ((Map<?, ?>) data).size());
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    Map<String, Object> typed = new LinkedHashMap<>((Map) data);
                    return typed;
                }
                return new LinkedHashMap<String, Object>();
            } catch (Exception e) {
                LOG.warn("[debug] failed to load Feishu memory file: {}", e.getMessage());
                return new LinkedHashMap<String, Object>();
            }
        } finally {
            memoryLock.unlock();
        }
    }

    /**
     * Save memory data to the per-chat file (or the legacy unified file).
     *
     * @param memory memory data (list for per-chat, map for unified)
     * @param chatId chat id, or {@code null} to save to the unified file
     * @since 0.2.0
     */
    public void saveMemory(Object memory, String chatId) {
        memoryLock.lock();
        try {
            try {
                Files.createDirectories(memoryDir);
                if (chatId != null) {
                    Path memoryFile = getMemoryFilePath(chatId);
                    String json = Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(memory);
                    Files.writeString(memoryFile, json);
                    int size = memory instanceof List<?> ? ((List<?>) memory).size() : 0;
                    LOG.info("[debug] _save_memory: group memory saved: {}, message count={}", memoryFile, size);
                } else {
                    String json = Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(memory);
                    Files.writeString(memoryFile, json);
                }
            } catch (Exception e) {
                LOG.warn("Failed to save Feishu memory file: {}", e.getMessage());
            }
        } finally {
            memoryLock.unlock();
        }
    }

    /**
     * Fetch history messages from the Feishu OpenAPI.
     *
     * @param chatId    chat id
     * @param startTime start timestamp in milliseconds (0 = all history)
     * @return remote message records, or an empty list while the endpoint is unavailable
     * @since 0.2.0
     */
    public List<Map<String, Object>> fetchHistoryFromFeishu(String chatId, long startTime) {
        if (apiClient == null) {
            LOG.warn("Feishu API client not initialized, cannot fetch history");
            return new ArrayList<>();
        }
        // Call Feishu OpenAPI im.v1.message.list via OkHttp (replaces lark_oapi)
        LOG.warn("fetchHistoryFromFeishu not yet implemented (lark_oapi not ported): chatId={}", chatId);
        return new ArrayList<>();
    }

    /**
     * Get or fetch conversation history for a chat.
     *
     * <p>First fetch: pulls the past 7 days from Feishu and caches to disk. Subsequent
     * calls: incremental update from the last cached timestamp. Falls back to existing
     * memory when the API is unavailable.
     *
     * @param chatId chat id
     * @return history message list (never {@code null})
     * @since 0.2.0
     */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> getOrFetchHistory(String chatId) {
        Object memoryRaw = loadMemory(chatId);
        Path memoryFile = getMemoryFilePath(chatId);

        if (!Files.exists(memoryFile)) {
            LOG.info("[debug] local memory file does not exist, fetching last 7 days history: chat_id={}", chatId);
            long startTime = Instant.now().minus(7, ChronoUnit.DAYS).toEpochMilli();
            List<Map<String, Object>> history = fetchHistoryFromFeishu(chatId, startTime);
            saveMemory(history, chatId);
            LOG.info("[debug] initial history fetch completed: chat_id={}, message count={}", chatId, history.size());
            return history;
        }

        LOG.info("[debug] local memory file exists, performing incremental update: chat_id={}", chatId);
        List<Map<String, Object>> memory;
        if (memoryRaw instanceof List<?>) {
            memory = new ArrayList<>((List<Map<String, Object>>) (List<?>) memoryRaw);
        } else {
            memory = new ArrayList<>();
        }

        if (!memory.isEmpty()) {
            Map<String, Object> last = memory.get(memory.size() - 1);
            Object tsObj = last.get("timestamp");
            long lastTimestamp = 0;
            if (tsObj instanceof Number) {
                lastTimestamp = ((Number) tsObj).longValue();
            } else if (tsObj != null) {
                try {
                    lastTimestamp = Long.parseLong(String.valueOf(tsObj));
                } catch (NumberFormatException ignored) { // ignore: non-numeric timestamp, leave lastTimestamp=0
                }
            }
            if (lastTimestamp > 0) {
                LOG.info("[debug] fetching from last message timestamp: last_timestamp={}", lastTimestamp);
                List<Map<String, Object>> newMessages = fetchHistoryFromFeishu(chatId, lastTimestamp);

                java.util.Set<String> existingIds = new java.util.HashSet<>();
                for (Map<String, Object> msg : memory) {
                    Object mid = msg.get("message_id");
                    if (mid != null) {
                        existingIds.add(String.valueOf(mid));
                    }
                }
                int addedCount = 0;
                for (Map<String, Object> msg : newMessages) {
                    Object mid = msg.get("message_id");
                    String idStr = mid == null ? "" : String.valueOf(mid);
                    if (!existingIds.contains(idStr)) {
                        memory.add(msg);
                        addedCount++;
                    }
                }
                if (addedCount > 0) {
                    saveMemory(memory, chatId);
                    LOG.info("[debug] incremental update completed: chat_id={}, new messages={}, total messages={}", chatId, addedCount, memory.size());
                } else {
                    LOG.info("[debug] no new messages to add: chat_id={}", chatId);
                }
                return memory;
            }
        }
        return memory;
    }

    /**
     * Append a message to the local memory for a chat.
     *
     * @param chatId  chat id
     * @param message message data (mutated: {@code user_name} is filled in)
     * @since 0.2.0
     */
    @SuppressWarnings("unchecked")
    public void addMessageToMemory(String chatId, Map<String, Object> message) {
        Object historyRaw = loadMemory(chatId);
        List<Map<String, Object>> history;
        if (historyRaw instanceof List<?>) {
            history = new ArrayList<>((List<Map<String, Object>>) (List<?>) historyRaw);
        } else {
            history = new ArrayList<>();
        }

        String openId = strOrEmpty(message.get("open_id"));
        String userName = getUserNameByOpenId(openId);
        message.put("user_name", userName);

        history.add(message);
        saveMemory(history, chatId);
        LOG.info("[debug] new messages added to group memory: chat_id={}, total messages={}", chatId, history.size());
    }

    private static String strOrEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * @return the message-type placeholder map (read-only)
     * @since 0.2.0
     */
    public static Map<String, String> getMsgTypeMap() {
        return MSG_TYPE_MAP;
    }
}
