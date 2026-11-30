/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.routing;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Unified follow-up context supporting group-chat follow-ups and DM follow-ups.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.routing.interaction_context.PendingInteraction} dataclass.
 * Storage: {@code {workspace_dir}/agent/workspace/interactions/{interaction_id}.json}. Filename prefixes:
 * {@code gpq_*} group follow-up, {@code iact_*} DM follow-up. TTL 24h.
 *
 * <p>Mutable POJO (mirrors the Python dataclass, which is mutable by default).
 *
 * @since 0.2.0
 */
public class PendingInteraction {

    private static final Logger LOG = LoggerFactory.getLogger(PendingInteraction.class);

    private static final Set<String> SENSITIVE_KEYS = Set.of("api_key", "token", "authorization");
    private static final long DEFAULT_TTL_SECONDS = 86_400L;

    @JsonProperty("interaction_id")
    private String interactionId;
    private String mode;
    @JsonProperty("origin_channel_id")
    private String originChannelId;
    @JsonProperty("origin_session_id")
    private String originSessionId;
    @JsonProperty("origin_content")
    private String originContent;
    @JsonProperty("origin_sender_name")
    private String originSenderName;
    @JsonProperty("origin_sender_id")
    private String originSenderId;
    private String question;
    @JsonProperty("target_user_id")
    private String targetUserId;
    @JsonProperty("target_user_name")
    private String targetUserName = "";
    @JsonProperty("origin_metadata")
    private Map<String, Object> originMetadata = new LinkedHashMap<>();
    @JsonProperty("principal_id")
    private String principalId = "";
    private String status = "pending";
    @JsonProperty("created_at")
    private double createdAt = System.currentTimeMillis() / 1000.0;
    @JsonProperty("updated_at")
    private double updatedAt = System.currentTimeMillis() / 1000.0;

    public PendingInteraction() {
    }

    /**
     * Required-fields constructor.
     *
     * @param interactionId interaction id
     * @param mode mode ("dm" or group)
     * @param originChannelId origin channel id
     * @param originSessionId origin session id
     * @param originContent origin content
     * @param originSenderName origin sender name
     * @param originSenderId origin sender id
     * @param question question
     * @param targetUserId target user id
     * @since 0.2.0
     */
    public PendingInteraction(String interactionId, String mode, String originChannelId, String originSessionId,
            String originContent, String originSenderName, String originSenderId, String question,
            String targetUserId) {
        this.interactionId = interactionId;
        this.mode = mode;
        this.originChannelId = originChannelId;
        this.originSessionId = originSessionId;
        this.originContent = originContent;
        this.originSenderName = originSenderName;
        this.originSenderId = originSenderId;
        this.question = question;
        this.targetUserId = targetUserId;
    }

    private static Path getInteractionsDir() {
        Path dir = Paths.getInteractionsDir();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            LOG.warn("failed to create interactions dir at {}: {}", dir, e.getMessage());
        }
        return dir;
    }

    private static Map<String, Object> filterSensitive(Map<String, Object> metadata) {
        if (metadata == null) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : metadata.entrySet()) {
            if (!SENSITIVE_KEYS.contains(e.getKey().toLowerCase())) {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    private Path path() {
        return getInteractionsDir().resolve(interactionId + ".json");
    }

    /**
     * Persist this interaction to disk.
     *
     * @since 0.2.0
     */
    public void save() {
        updatedAt = System.currentTimeMillis() / 1000.0;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("interaction_id", interactionId);
        data.put("mode", mode);
        data.put("origin_channel_id", originChannelId);
        data.put("origin_session_id", originSessionId);
        data.put("origin_content", originContent);
        data.put("origin_sender_name", originSenderName);
        data.put("origin_sender_id", originSenderId);
        data.put("question", question);
        data.put("target_user_id", targetUserId);
        data.put("target_user_name", targetUserName);
        data.put("origin_metadata", filterSensitive(originMetadata));
        data.put("principal_id", principalId);
        data.put("status", status);
        data.put("created_at", createdAt);
        data.put("updated_at", updatedAt);
        try {
            Path p = path();
            Files.createDirectories(p.getParent());
            String json = Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(data);
            Files.writeString(p, json);
            LOG.info("saved pending interaction: {}", interactionId);
        } catch (Exception e) {
            LOG.warn("failed to save pending interaction {}: {}", interactionId, e.getMessage());
        }
    }

    /**
     * Delete this interaction file from disk.
     *
     * @since 0.2.0
     */
    public void remove() {
        try {
            Path p = path();
            Files.deleteIfExists(p);
            LOG.info("removed pending interaction: {}", interactionId);
        } catch (Exception e) {
            LOG.warn("failed to remove pending interaction {}: {}", interactionId, e.getMessage());
        }
    }

    /**
     * Load a pending interaction by id.
     *
     * @param interactionId interaction id (filename stem)
     * @return the loaded interaction, or {@code null} if missing/invalid
     * @since 0.2.0
     */
    public static PendingInteraction load(String interactionId) {
        Path p = getInteractionsDir().resolve(interactionId + ".json");
        if (!Files.exists(p)) {
            return null;
        }
        try {
            String content = Files.readString(p);
            @SuppressWarnings("unchecked")
            Map<String, Object> data = Json.MAPPER.readValue(content, Map.class);
            return Json.MAPPER.convertValue(data, PendingInteraction.class);
        } catch (Exception e) {
            LOG.warn("failed to load pending interaction {}: {}", interactionId, e.getMessage());
            return null;
        }
    }

    /**
     * Find the oldest pending interaction matching the given channel + principal.
     *
     * <p>Iterates two glob patterns: {@code iact_{channel_id}_*} (DM follow-ups scoped to this channel) and
     * {@code gpq_*} (group follow-ups). Cleans up expired entries along the way.
     *
     * @param channelId channel id
     * @param principalId principal id
     * @return the oldest matching pending interaction, or {@code null}
     * @since 0.2.0
     */
    public static PendingInteraction findPending(String channelId, String principalId) {
        PendingInteraction oldest = null;
        Set<String> seen = new HashSet<>();
        try {
            Path dir = getInteractionsDir();
            List<Path> candidates = new ArrayList<>();
            collectGlob(dir, "iact_" + channelId + "_*.json", candidates);
            collectGlob(dir, "gpq_*.json", candidates);
            for (Path c : candidates) {
                String filename = c.getFileName().toString();
                if (!seen.add(filename)) {
                    continue;
                }
                String id = filename.endsWith(".json") ? filename.substring(0, filename.length() - 5) : filename;
                PendingInteraction pi = load(id);
                if (pi == null || !"pending".equals(pi.status)) {
                    continue;
                }
                if (System.currentTimeMillis() / 1000.0 - pi.createdAt > DEFAULT_TTL_SECONDS) {
                    pi.remove();
                    continue;
                }
                if (!principalId.equals(pi.principalId)) {
                    continue;
                }
                if (pi.targetUserId != null && !pi.targetUserId.isEmpty()
                        && !principalId.equals(pi.targetUserId)) {
                    continue;
                }
                if (oldest == null || pi.createdAt < oldest.createdAt) {
                    oldest = pi;
                }
            }
        } catch (Exception e) {
            LOG.warn("find_pending failed for channel={} principal={}: {}", channelId, principalId, e.getMessage());
        }
        cleanupExpired(DEFAULT_TTL_SECONDS);
        return oldest;
    }

    /**
     * Find all pending group follow-ups.
     *
     * @return a list of all pending {@code gpq_*} interactions (not expired)
     * @since 0.2.0
     */
    public static List<PendingInteraction> findAllGroupPending() {
        List<PendingInteraction> out = new ArrayList<>();
        try {
            Path dir = getInteractionsDir();
            List<Path> matches = new ArrayList<>();
            collectGlob(dir, "gpq_*.json", matches);
            double now = System.currentTimeMillis() / 1000.0;
            for (Path p : matches) {
                String filename = p.getFileName().toString();
                String id = filename.endsWith(".json") ? filename.substring(0, filename.length() - 5) : filename;
                PendingInteraction pi = load(id);
                if (pi == null || !"pending".equals(pi.status)) {
                    continue;
                }
                if (now - pi.createdAt > DEFAULT_TTL_SECONDS) {
                    pi.remove();
                    continue;
                }
                out.add(pi);
            }
        } catch (Exception e) {
            LOG.warn("find_all_group_pending failed: {}", e.getMessage());
        }
        return out;
    }

    /**
     * Find the group follow-up interaction for a (session, user) pair.
     *
     * @param sessionId session id
     * @param userId user id
     * @return the pending interaction, or {@code null}
     * @since 0.2.0
     */
    public static PendingInteraction findGroupPending(String sessionId, String userId) {
        return load("gpq_" + sessionId + "_" + userId);
    }

    /**
     * Delete all expired interactions, returning the count removed.
     *
     * @param ttlSeconds time-to-live in seconds
     * @return count of removed files
     * @since 0.2.0
     */
    public static int cleanupExpired(long ttlSeconds) {
        int count = 0;
        try {
            Path dir = getInteractionsDir();
            double now = System.currentTimeMillis() / 1000.0;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.json")) {
                for (Path p : ds) {
                    String filename = p.getFileName().toString();
                    String id = filename.endsWith(".json") ? filename.substring(0, filename.length() - 5) : filename;
                    PendingInteraction pi = load(id);
                    if (pi == null) {
                        continue;
                    }
                    if (now - pi.createdAt > ttlSeconds) {
                        pi.remove();
                        count++;
                    }
                }
            }
        } catch (Exception e) {
            LOG.warn("cleanup_expired failed: {}", e.getMessage());
        }
        return count;
    }

    /**
     * Build the resume content for a target user's answer.
     *
     * @param answer the target user's answer text
     * @return the resume prompt to feed back to the agent
     * @since 0.2.0
     */
    public String buildResumeContent(String answer) {
        if ("dm".equals(mode)) {
            return "[pending_followup_dm] 原始群聊请求: " + originContent
                    + "\n之前的问题: " + question
                    + "\n" + (originSenderName != null ? originSenderName : "") + " 的回答: " + answer
                    + "\n请综合上述信息并回复群聊。";
        }
        return "[pending_followup_group] 进行中的群请求: " + originContent
                + "\n向目标用户 " + (targetUserName != null ? targetUserName : "") + " 提问: " + question
                + "\n该用户的回答: " + answer
                + "\n请立即执行任务并回复群聊。";
    }

    private static void collectGlob(Path dir, String glob, List<Path> out) throws IOException {
        PathMatcher matcher = dir.getFileSystem().getPathMatcher("glob:" + glob);
        if (!Files.exists(dir)) {
            return;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, glob)) {
            for (Path p : ds) {
                if (matcher.matches(p.getFileName())) {
                    out.add(p);
                }
            }
        }
    }

    // ==================== getters / setters ====================

    public String getInteractionId() {
        return interactionId;
    }

    public void setInteractionId(String interactionId) {
        this.interactionId = interactionId;
    }

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public String getOriginChannelId() {
        return originChannelId;
    }

    public void setOriginChannelId(String originChannelId) {
        this.originChannelId = originChannelId;
    }

    public String getOriginSessionId() {
        return originSessionId;
    }

    public void setOriginSessionId(String originSessionId) {
        this.originSessionId = originSessionId;
    }

    public String getOriginContent() {
        return originContent;
    }

    public void setOriginContent(String originContent) {
        this.originContent = originContent;
    }

    public String getOriginSenderName() {
        return originSenderName;
    }

    public void setOriginSenderName(String originSenderName) {
        this.originSenderName = originSenderName;
    }

    public String getOriginSenderId() {
        return originSenderId;
    }

    public void setOriginSenderId(String originSenderId) {
        this.originSenderId = originSenderId;
    }

    public String getQuestion() {
        return question;
    }

    public void setQuestion(String question) {
        this.question = question;
    }

    public String getTargetUserId() {
        return targetUserId;
    }

    public void setTargetUserId(String targetUserId) {
        this.targetUserId = targetUserId;
    }

    public String getTargetUserName() {
        return targetUserName;
    }

    public void setTargetUserName(String targetUserName) {
        this.targetUserName = targetUserName;
    }

    public Map<String, Object> getOriginMetadata() {
        return originMetadata;
    }

    public void setOriginMetadata(Map<String, Object> originMetadata) {
        this.originMetadata = originMetadata;
    }

    public String getPrincipalId() {
        return principalId;
    }

    public void setPrincipalId(String principalId) {
        this.principalId = principalId;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public double getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(double createdAt) {
        this.createdAt = createdAt;
    }

    public double getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(double updatedAt) {
        this.updatedAt = updatedAt;
    }
}
