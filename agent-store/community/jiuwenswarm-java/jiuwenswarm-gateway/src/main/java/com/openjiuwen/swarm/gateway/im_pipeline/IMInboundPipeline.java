/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.im_pipeline;

import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.gateway.routing.PendingInteraction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Inbound IM pipeline: processes incoming IM messages for the digital-avatar feature.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.im_pipeline.im_inbound.IMInboundPipeline}. The pipeline orchestrates:
 * <ol>
 *   <li>Short-circuits non-avatar messages</li>
 *   <li>Handles "resume" messages that answer a prior {@link PendingInteraction}</li>
 *   <li>Peeks for pending followup questions and feeds them as context</li>
 *   <li>Invokes {@link IMConversationProcessor} to rewrite the message</li>
 *   <li>Patches metadata with relevance info and avatar-mode details</li>
 * </ol>
 *
 * @since 0.2.0
 */
public class IMInboundPipeline {

    private static final Logger LOG = LoggerFactory.getLogger(IMInboundPipeline.class);

    private IMConversationProcessor processor;
    private final Map<String, IMPlatformAdapter> adapters = new ConcurrentHashMap<>();

    /**
     * @param processor optional processor override (null → default {@link IMConversationProcessor})
     * @param adapters   optional initial adapter map (nullable)
     * @since 0.2.0
     */
    public IMInboundPipeline(IMConversationProcessor processor, Map<String, IMPlatformAdapter> adapters) {
        this.processor = processor != null ? processor : new IMConversationProcessor();
        if (adapters != null) {
            this.adapters.putAll(adapters);
        }
    }

    /** Convenience constructor with defaults. */
    public IMInboundPipeline() {
        this(null, null);
    }

    /**
     * @param processor the processor to use (replaces the default)
     * @since 0.2.0
     */
    public void setProcessor(IMConversationProcessor processor) {
        this.processor = processor;
    }

    /**
     * Register a platform adapter for a channel id.
     *
     * @param channelId channel id
     * @param adapter   platform adapter
     * @since 0.2.0
     */
    public void registerAdapter(String channelId, IMPlatformAdapter adapter) {
        adapters.put(channelId, adapter);
    }

    /**
     * Unregister a platform adapter.
     *
     * @param channelId channel id
     * @since 0.2.0
     */
    public void unregisterAdapter(String channelId) {
        adapters.remove(channelId);
    }

    /**
     * Apply the inbound pipeline to a message (mirrors Python {@code apply}).
     *
     * <p>Mutates {@code msg.metadata} / {@code msg.params} in place; returns whether to forward the message.
     *
     * @param msg inbound message
     * @return a future completing with {@code true} if the message should be forwarded
     * @since 0.2.0
     */
    public CompletableFuture<Boolean> apply(Message msg) {
        if (!msg.isGroupDigitalAvatar()) {
            return CompletableFuture.completedFuture(true);
        }

        IMPlatformAdapter adapter = adapters.get(msg.getChannelId());
        if (adapter == null) {
            return CompletableFuture.completedFuture(true);
        }

        Map<String, Object> metadata = msg.getMetadata() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(msg.getMetadata());

        // resume message: answer a prior DM followup
        if (Boolean.TRUE.equals(metadata.get("is_resume_message"))) {
            String dmPendingId = str(metadata.get("dm_pending_interaction_id")).strip();
            if (!dmPendingId.isEmpty()) {
                PendingInteraction pi = PendingInteraction.load(dmPendingId);
                if (pi != null) {
                    String answer = "";
                    if (msg.getParams() instanceof Map<?, ?> pm) {
                        Object q = pm.get("query");
                        if (q == null) {
                            q = pm.get("content");
                        }
                        answer = q == null ? "" : String.valueOf(q).strip();
                    }
                    String resumeContent = pi.buildResumeContent(answer);
                    LOG.info("[IMInboundPipeline][DEBUG] dm_resume: id={} answer={}", dmPendingId, truncate(answer, 80));
                    LOG.info("[IMInboundPipeline][DEBUG] resume_content=\n{}", resumeContent);
                    if (!(msg.getParams() instanceof Map<?, ?>)) {
                        msg.setParams(new LinkedHashMap<>());
                    }
                    msg.getParams().put("query", resumeContent);
                    if (msg.getParams().containsKey("content")) {
                        msg.getParams().put("content", resumeContent);
                    }
                    Map<String, Object> merged = msg.getMetadata() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(msg.getMetadata());
                    merged.put("interaction_context", resumeContent);
                    msg.setMetadata(merged);
                    pi.setStatus("completed");
                    pi.save();
                    pi.remove();
                }
            }
            LOG.info("[IMInboundPipeline] resume 消息直接放行: channel={} id={}", msg.getChannelId(), msg.getId());
            return CompletableFuture.completedFuture(true);
        }

        // extract original query before processing
        String originalQuery = "";
        if (msg.getParams() instanceof Map<?, ?> pm) {
            Object query = pm.get("query");
            Object content = pm.get("content");
            if (query instanceof String s && !s.isBlank()) {
                originalQuery = s;
            } else if (content instanceof String s) {
                originalQuery = s;
            }
        }

        String pendingContext = peekPending(msg);
        if (pendingContext != null) {
            LOG.info("[IMInboundPipeline][DEBUG] pending_context=\n{}", pendingContext);
        }

        final String originalQueryFinal = originalQuery;
        return processor.process(msg, adapter, pendingContext).thenCompose(result -> {
            if (result.getMetadataPatch() != null && !result.getMetadataPatch().isEmpty()) {
                Map<String, Object> mergedMetadata = msg.getMetadata() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(msg.getMetadata());
                mergedMetadata.putAll(result.getMetadataPatch());
                msg.setMetadata(mergedMetadata);
            }

            if (result.getRewrittenContent() != null) {
                if (!(msg.getParams() instanceof Map<?, ?>)) {
                    msg.setParams(new LinkedHashMap<>());
                }
                msg.getParams().put("query", result.getRewrittenContent());
                if (msg.getParams().containsKey("content")) {
                    msg.getParams().put("content", result.getRewrittenContent());
                }
            }

            if (!originalQueryFinal.isEmpty()) {
                Map<String, Object> merged = msg.getMetadata() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(msg.getMetadata());
                merged.put("avatar_original_query", originalQueryFinal);
                msg.setMetadata(merged);
            }

            if (pendingContext != null && result.isShouldForward()) {
                Map<String, Object> merged = msg.getMetadata() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(msg.getMetadata());
                merged.put("interaction_context", pendingContext);
                String senderUserId = str(metadata.getOrDefault(
                        metadata.containsKey("im_sender_user_id") ? "im_sender_user_id" : (metadata.containsKey("open_id") ? "open_id" : "sender_id"),
                        "")).strip();
                if (!senderUserId.isEmpty()) {
                    merged.put("interaction_answered_user_id", senderUserId);
                }
                msg.setMetadata(merged);

                String sessionId = msg.getSessionId() == null ? "" : msg.getSessionId().strip();
                if (!sessionId.isEmpty() && !senderUserId.isEmpty()) {
                    PendingInteraction pi = PendingInteraction.findGroupPending(sessionId, senderUserId);
                    LOG.info("[IMInboundPipeline][DEBUG] find_group_pending={}", pi);
                    if (pi != null) {
                        String answer = result.getRewrittenContent() != null ? result.getRewrittenContent() : originalQueryFinal;
                        String resumeContent = pi.buildResumeContent(answer);
                        LOG.info("[IMInboundPipeline][DEBUG] resume_content=\n{}", resumeContent);
                        if (!(msg.getParams() instanceof Map<?, ?>)) {
                            msg.setParams(new LinkedHashMap<>());
                        }
                        msg.getParams().put("query", resumeContent);
                        if (msg.getParams().containsKey("content")) {
                            msg.getParams().put("content", resumeContent);
                        }
                    }
                }
            }

            if (result.isShouldForward() && !"non-group-chat".equals(result.getReason())) {
                String principalName = adapter.getPrincipalDisplayName() == null ? "" : adapter.getPrincipalDisplayName().strip();
                Map<String, Object> avatarDetail = new LinkedHashMap<>();
                avatarDetail.put("avatar_mode", true);
                avatarDetail.put("avatar_channel_type", adapter.getPlatformName());
                if (!principalName.isEmpty()) {
                    avatarDetail.put("avatar_principal_name", principalName);
                }
                String principalId = adapter.getPrincipalUserId() == null ? "" : adapter.getPrincipalUserId().strip();
                if (!principalId.isEmpty()) {
                    avatarDetail.put("principal_user_id", principalId);
                }
                Map<String, Object> merged = msg.getMetadata() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(msg.getMetadata());
                merged.putAll(avatarDetail);
                msg.setMetadata(merged);
            }

            String rewrittenPreview = truncate(result.getRewrittenContent() == null ? "" : result.getRewrittenContent(), 120).replace("\n", "\\n");
            String originalPreview = truncate(originalQueryFinal, 120).replace("\n", "\\n");
            java.util.List<String> metadataKeys = result.getMetadataPatch() == null
                    ? java.util.List.of()
                    : new java.util.ArrayList<>(result.getMetadataPatch().keySet());
            metadataKeys.sort(null);
            LOG.info(
                    "[IMInboundPipeline] channel={} request={} should_forward={} reason={} rewritten={} "
                            + "original_preview={} rewritten_preview={} metadata_keys={} pending={}",
                    msg.getChannelId(), msg.getId(), result.isShouldForward(), result.getReason(),
                    result.getRewrittenContent() != null, originalPreview, rewrittenPreview,
                    metadataKeys, pendingContext != null);
            return CompletableFuture.completedFuture(result.isShouldForward());
        });
    }

    /**
     * Peek for a pending group followup for the message's (session, sender) pair (mirrors Python
     * {@code _peek_pending}).
     */
    static String peekPending(Message msg) {
        Map<String, Object> metadata = msg.getMetadata() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(msg.getMetadata());
        String sessionId = msg.getSessionId() == null ? "" : msg.getSessionId().strip();
        String senderUserId = str(metadata.getOrDefault(
                metadata.containsKey("im_sender_user_id") ? "im_sender_user_id" : (metadata.containsKey("open_id") ? "open_id" : "sender_id"),
                "")).strip();
        if (sessionId.isEmpty() || senderUserId.isEmpty()) {
            return null;
        }
        PendingInteraction pi = PendingInteraction.findGroupPending(sessionId, senderUserId);
        if (pi == null) {
            return null;
        }
        String targetName = pi.getTargetUserName() == null || pi.getTargetUserName().isEmpty() ? "用户" : pi.getTargetUserName();
        return "【追问上下文】你之前在处理以下任务时向 " + targetName + " 追问了信息：\n"
                + "- 原始请求：" + pi.getOriginContent() + "\n"
                + "- 你的追问：" + pi.getQuestion() + "\n"
                + "现在 " + targetName + " 已回复，请综合「原始请求」和「用户回复」中的所有信息继续完成任务，"
                + "原始请求中已明确提供的信息（如时间、地点等）直接使用即可，不要再次追问。"
                + "不要与群聊历史中的其他任务混淆。";
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
