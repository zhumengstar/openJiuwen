/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.im_platforms.feishu;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.gateway.im_pipeline.IMHistoryMessage;
import com.openjiuwen.swarm.gateway.im_pipeline.IMPlatformAdapter;
import com.openjiuwen.swarm.gateway.channel_manager.im_platforms.platform_adapter.MessageStore;

/**
 * Feishu/Lark platform adapter — bridges the IM pipeline to Feishu's user directory and group-chat memory.
 *
 * <p>Feishu user-directory and remote message-history endpoints are not connected yet. Local
 * history through {@link MessageStore} and interaction-file discovery remain available.
 *
 * @since 0.2.0
 */
public class FeishuImAdapter implements IMPlatformAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(FeishuImAdapter.class);

    private volatile Object apiClient;
    private volatile String myOpenId = "";
    private volatile String botName = "";
    private final MessageStore messageStore;
    private final Map<String, String> targetUserNameCache = new LinkedHashMap<>();

    /**
     * @param apiClient lark_oapi client (opaque — nullable until {@link #setApiClient} is called)
     * @param myOpenId  the bot's own open_id
     * @param botName   the bot's display name
     * @since 0.2.0
     */
    public FeishuImAdapter(Object apiClient, String myOpenId, String botName) {
        this.apiClient = apiClient;
        this.myOpenId = myOpenId != null ? myOpenId.strip() : "";
        this.botName = botName != null ? botName : "";
        this.messageStore = new MessageStore();
    }

    // ── IMPlatformAdapter ───────────────────────────────

    @Override
    public String getChannelId() {
        return "feishu";
    }

    @Override
    public String getPrincipalUserId() {
        return myOpenId;
    }

    @Override
    public String getPrincipalDisplayName() {
        String cached = targetUserNameCache.get(myOpenId);
        if (cached != null && !cached.isEmpty()) return cached;
        String name = getUserNameByOpenId(myOpenId);
        if (name.isEmpty()) name = "我";
        targetUserNameCache.put(myOpenId, name);
        return name;
    }

    @Override
    public String resolveUserDisplayName(String userId) {
        return getUserNameByOpenId(userId);
    }

    @Override
    public List<String> getBotMentionTokens() {
        if (botName != null && !botName.isEmpty()) {
            List<String> tokens = new ArrayList<>();
            tokens.add("@" + botName);
            return tokens;
        }
        return new ArrayList<>();
    }

    @Override
    public List<IMHistoryMessage> loadRecentMessages(String threadId, int limit) {
        List<IMHistoryMessage> result = new ArrayList<>();
        if (threadId == null || threadId.isEmpty()) return result;
        int effectiveLimit = limit <= 0 ? 500 : limit;
        List<Map<String, Object>> raw = messageStore.getOrFetchHistory(threadId);
        for (Map<String, Object> entry : raw) {
            if (result.size() >= effectiveLimit) break;
            String openId = strOrEmpty(entry.get("user_id"));
            String content = strOrEmpty(entry.get("content"));
            long ts = toLongMs(entry.get("timestamp"));
            String userName = openId.isEmpty() ? "" : getUserNameByOpenId(openId);
            result.add(new IMHistoryMessage(openId, userName, content, ts));
        }
        return result;
    }

    @Override
    public Map<String, Object> buildRelevanceMetadata(Map<String, Object> metadata, String senderUserId, boolean relevant) {
        Map<String, Object> patch = new LinkedHashMap<>();
        if (!relevant) return patch;
        String key = getReplyUserIdKey();
        patch.put(key, senderUserId);
        patch.put("reply_candidate_relevant", true);
        return patch;
    }

    @Override
    public String getPlatformName() {
        return "飞书";
    }

    @Override
    public String getReplyUserIdKey() {
        return "reply_candidate_feishu_open_id";
    }

    @Override
    public boolean isUseKeywordOverride() {
        return true;
    }

    @Override
    public String getCandidateUserId(Map<String, Object> metadata) {
        if (metadata == null) return "";
        Object val = metadata.get(getReplyUserIdKey());
        return val == null ? "" : String.valueOf(val).strip();
    }

    @Override
    public String resolveUserIdByName(String name) {
        if (name == null || name.isEmpty()) return "";
        Path interactionsDir = Paths.getInteractionsDir();
        return scanInteractionFilesForName(interactionsDir, name);
    }

    // ── public setters ──────────────────────────────────

    /**
     * Inject or refresh the lark API client into this adapter and the shared {@link MessageStore}.
     *
     * @param apiClient the lark_oapi client (opaque)
     * @since 0.2.0
     */
    public void setApiClient(Object apiClient) {
        this.apiClient = apiClient;
        targetUserNameCache.clear();
    }

    /**
     * @return the bot's own open_id (trimmed)
     * @since 0.2.0
     */
    public String getMyOpenId() {
        return myOpenId;
    }

    // Feishu directory lookup

    /**
     * Fetch a user's display name via lark {@code contact.v3.user.get}.
     *
     * @param openId the user's open_id
     * @return {@code "bot"} for bot-prefixed ids; otherwise an empty string until
     *         the directory endpoint is available
     * @since 0.2.0
     */
    public String getUserNameByOpenId(String openId) {
        if (openId == null || openId.isEmpty()) return "";
        String cached = targetUserNameCache.get(openId);
        if (cached != null) return cached;
        if (openId.startsWith("bot_")) {
            targetUserNameCache.put(openId, "bot");
            return "bot";
        }
        // TODO: Call Feishu OpenAPI GET /open-apis/contact/v3/users/{open_id}.
        LOG.debug("[FeishuImAdapter] getUserNameByOpenId stub: open_id={}", openId);
        return "";
    }

    // ── interaction-file scan (resolve_user_id_by_name) ──

    /**
     * Scan interaction JSON files to find the open_id matching a user name.
     *
     * <p>Each interaction file is a JSON object; the method searches for a {@code user_id} field whose
     * associated {@code user_name} matches the target name.
     *
     * @param interactionsDir the interactions directory
     * @param name             the target display name
     * @return the matching open_id, or empty string
     * @since 0.2.0
     */
    @SuppressWarnings("unchecked")
    private String scanInteractionFilesForName(Path interactionsDir, String name) {
        if (interactionsDir == null || !java.nio.file.Files.isDirectory(interactionsDir)) return "";
        try (var stream = java.nio.file.Files.list(interactionsDir)) {
            for (Path file : (Iterable<Path>) stream::iterator) {
                if (!file.toString().endsWith(".json")) continue;
                try {
                    Map<String, Object> data = Json.MAPPER.readValue(file.toFile(), Json.MAP_TYPE);
                    Object uid = data.get("user_id");
                    Object uname = data.get("user_name");
                    if (uid instanceof String s && uname instanceof String un && name.equals(un.strip())) {
                        return s.strip();
                    }
                } catch (Exception e) {
                    // skip unreadable file
                }
            }
        } catch (Exception e) {
            LOG.debug("[FeishuImAdapter] scan interaction files failed: {}", e.getMessage());
        }
        return "";
    }

    // ── util ────────────────────────────────────────────

    private static String strOrEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static long toLongMs(Object value) {
        if (value == null) return 0L;
        if (value instanceof Number n) {
            double d = n.doubleValue();
            if (d < 1e12) return (long) (d * 1000);
            return n.longValue();
        }
        try {
            double d = Double.parseDouble(String.valueOf(value));
            if (d < 1e12) return (long) (d * 1000);
            return (long) d;
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
