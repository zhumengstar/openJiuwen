/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.im_pipeline;

import java.util.List;
import java.util.Map;

/**
 * Unified platform adapter interface, serving both the inbound and outbound IM pipelines.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.im_pipeline.im_inbound.IMPlatformAdapter} Protocol. Each IM platform
 * (Feishu, WeCom, ...) implements this adapter; once registered it is shared by
 * {@link IMInboundPipeline} and {@link IMOutboundPipeline}.
 *
 * <p>Python's {@code Protocol} has no runtime enforcement — Java surfaces the contract as a real interface. Methods
 * that the Python version declared as {@code @property} (platform_name, reply_user_id_key, use_keyword_override) become
 * plain accessor methods here.
 *
 * @since 0.2.0
 */
public interface IMPlatformAdapter {

    /**
     * @return the channel id this adapter is bound to (mirrors Python {@code channel_id} class attribute)
     */
    String getChannelId();

    // ── inbound capabilities ────────────────────────────────

    /**
     * @return the principal user id (the user this digital avatar represents)
     */
    String getPrincipalUserId();

    /**
     * @return the principal's display name (used in LLM prompts), never {@code null}
     */
    String getPrincipalDisplayName();

    /**
     * Resolve a display name for a user id.
     *
     * @param userId user id
     * @return display name (may be empty if unknown)
     */
    String resolveUserDisplayName(String userId);

    /**
     * @return the bot mention tokens (e.g. {@code @_user_1} on Feishu) that mark a message as bot-addressed
     */
    List<String> getBotMentionTokens();

    /**
     * Load recent messages for a thread (group chat).
     *
     * @param threadId thread/chat id
     * @param limit    maximum number of messages to return
     * @return a list of recent history messages (oldest-to-newest), possibly empty
     */
    List<IMHistoryMessage> loadRecentMessages(String threadId, int limit);

    /**
     * Build the relevance metadata patch for an inbound message.
     *
     * <p>Mirrors Python {@code build_relevance_metadata}. The result is merged into the inbound message's metadata.
     *
     * @param metadata     the inbound message metadata (read-only)
     * @param senderUserId  the sender user id
     * @param relevant      whether the message was deemed relevant
     * @return a metadata patch map (caller merges it)
     */
    Map<String, Object> buildRelevanceMetadata(Map<String, Object> metadata, String senderUserId, boolean relevant);

    // ── outbound capabilities ───────────────────────────────

    /**
     * @return the platform display name (e.g. "飞书", "企业微信") used in LLM prompts
     */
    String getPlatformName();

    /**
     * @return the metadata key for the reply target user id (e.g. "reply_feishu_open_id" / "reply_wecom_user_id")
     */
    String getReplyUserIdKey();

    /**
     * @return whether keyword hits should override an LLM CHAT decision and route as DM
     */
    boolean isUseKeywordOverride();

    /**
     * Extract the candidate DM target user id from metadata.
     *
     * @param metadata outbound message metadata
     * @return the candidate user id, or empty string if none
     */
    String getCandidateUserId(Map<String, Object> metadata);

    /**
     * Optional: resolve a user id by display name. Default returns empty (platforms without a user directory).
     *
     * <p>Mirrors Python's {@code hasattr(adapter, "resolve_user_id_by_name")} check in {@code _handle_group_followup}.
     *
     * @param displayName display name
     * @return user id, or empty string if unresolvable
     */
    default String resolveUserIdByName(String displayName) {
        return "";
    }
}
