/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.im_pipeline;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.ReasoningInjector;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.gateway.routing.PendingInteraction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Outbound IM pipeline: routes digital-avatar group replies between group-send and DM.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.im_pipeline.im_outbound.IMOutboundPipeline}. Intercepts robot replies
 * before {@code MessageHandler.publishRobotMessages()} enqueues them; parses special followup prefixes
 * ({@code [群聊追问@name]} / {@code [私聊追问]}), and uses an LLM + keyword fallback to classify whether a reply is a
 * "personal action" (todo/reminder/scheduling → route as DM to the candidate user) versus a public group reply.
 *
 * <p>Results are written entirely into {@code msg.metadata} ({@code reply_scope=dm}, {@code reply_user_id_key}, etc.);
 * the channel's {@code send()} reads this metadata to perform the actual delivery.
 *
 * @since 0.2.0
 */
public class IMOutboundPipeline {

    private static final Logger LOG = LoggerFactory.getLogger(IMOutboundPipeline.class);

    private static final Set<String> SKIP_EVENT_TYPES = Set.of(
            "chat.delta", "chat.tool_call", "chat.tool_result", "todo.updated");

    private static final String[] GROUP_ACK_KEYWORDS = {
            "待办", "提醒", "定时", "日程", "会议", "行程", "安排", "记下了", "记住了"
    };

    private static final Pattern RE_GROUP_FOLLOWUP = Pattern.compile("^\\[群聊追问(?:@(.+?))?\\]\\s*");
    private static final Pattern RE_DM_FOLLOWUP = Pattern.compile("^\\[私聊追问\\]\\s*");

    private final Map<String, IMPlatformAdapter> adapters = new ConcurrentHashMap<>();
    // openjiuwen.core.foundation.llm.Model instance — lazy-initialized by ensureLlm().
    private Model llm;
    private String llmModelName = "";

    public IMOutboundPipeline() {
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
     * Ensure the LLM client is initialized (mirrors Python {@code _ensure_llm}).
     *
     * <p>Reads the {@code react.model_client_config} section from {@code config.yaml}, resolves
     * API key / base / provider from config-or-env, builds reasoning-injected request kwargs
     * via {@link ReasoningInjector#buildReasoningModelRequestKwargs}, and constructs a
     * {@link Model} backed by {@link ModelClientConfig} + {@link ModelRequestConfig}.
     * Returns {@code false} (causing the keyword fallback) when API key/base are missing or
     * init fails.
     */
    boolean ensureLlm() {
        if (llm != null) {
            return true;
        }
        Map<String, Object> cfg;
        try {
            cfg = Config.getConfig();
        } catch (Exception e) {
            cfg = Map.of();
        }
        Map<String, Object> react = cfg.get("react") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        Map<String, Object> mccRaw = react.get("model_client_config") instanceof Map<?, ?> m2 ? (Map<String, Object>) m2 : Map.of();
        Map<String, Object> modelConfigObj = react.get("model_config_obj") instanceof Map<?, ?> m3 ? (Map<String, Object>) m3 : Map.of();

        String apiKey = envOr(mccRaw.get("api_key"), "API_KEY").strip();
        String apiBase = envOr(mccRaw.get("api_base"), "API_BASE").strip();
        if (apiBase.endsWith("/chat/completions")) {
            apiBase = apiBase.substring(0, apiBase.length() - "/chat/completions".length());
        }
        String modelName = resolveModelName(react, mccRaw);
        String clientProvider = mccRaw.get("client_provider") instanceof String s && !s.isEmpty()
                ? s : "OpenAI";
        Map<String, Object> customHeaders = Config.parseCustomHeadersPublic(
                mccRaw.get("custom_headers") != null ? mccRaw.get("custom_headers") : System.getenv("CUSTOM_HEADERS"));

        if (apiKey.isEmpty() || apiBase.isEmpty()) {
            LOG.warn("[IMOutboundPipeline] LLM 跳过：API_KEY={} API_BASE={}",
                    apiKey.isEmpty() ? "empty" : "set",
                    apiBase.isEmpty() ? "empty" : "set");
            return false;
        }
        try {
            ModelClientConfig.Builder clientBuilder = ModelClientConfig.builder()
                    .clientProvider(clientProvider)
                    .apiKey(apiKey)
                    .apiBase(apiBase)
                    .verifySsl(asBool(mccRaw.getOrDefault("verify_ssl", Boolean.TRUE)));
            if (mccRaw.get("ssl_cert") != null) {
                clientBuilder.sslCert(String.valueOf(mccRaw.get("ssl_cert")));
            }
            if (customHeaders != null) {
                clientBuilder.headers(customHeaders);
            }
            ModelClientConfig clientConfig = clientBuilder.build();

            Map<String, Object> reasoningMcc = new LinkedHashMap<>(mccRaw);
            reasoningMcc.put("client_provider", clientProvider);
            reasoningMcc.put("api_base", apiBase);
            Map<String, Object> runtimeModelConfigObj = new LinkedHashMap<>(modelConfigObj);
            runtimeModelConfigObj.put("temperature", 0.1);
            runtimeModelConfigObj.put("top_p", 0.1);
            Map<String, Object> requestKwargs = ReasoningInjector.buildReasoningModelRequestKwargs(
                    reasoningMcc, runtimeModelConfigObj, modelName);

            ModelRequestConfig modelConfig = ModelRequestConfig.builder()
                    .modelName((String) requestKwargs.getOrDefault("model", modelName))
                    .temperature(asDouble(requestKwargs.get("temperature")))
                    .topP(asDouble(requestKwargs.get("top_p")))
                    .maxTokens(asInteger(requestKwargs.get("max_tokens")))
                    .stop((String) requestKwargs.get("stop"))
                    .build();
            for (Map.Entry<String, Object> e : requestKwargs.entrySet()) {
                if (!isStandardRequestKey(e.getKey())) {
                    modelConfig.setExtraField(e.getKey(), e.getValue());
                }
            }

            llm = new Model(clientConfig, modelConfig);
            llmModelName = modelName;
            LOG.info("[IMOutboundPipeline] LLM 初始化完成: model={} provider={} api_base={}",
                    modelName, clientProvider,
                    apiBase.length() > 30 ? apiBase.substring(0, 30) + "..." : apiBase);
            return true;
        } catch (Exception exc) {
            LOG.warn("[IMOutboundPipeline] LLM 初始化失败: {}", exc.getMessage());
            return false;
        }
    }

    /**
     * Apply the outbound pipeline to a message (mirrors Python {@code apply}).
     *
     * <p>Mutates {@code msg.metadata} / {@code msg.payload} in place.
     *
     * @param msg outbound message
     * @return a future completing when routing is done
     * @since 0.2.0
     */
    public CompletableFuture<Void> apply(Message msg) {
        Map<String, Object> meta = msg.getMetadata() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(msg.getMetadata());
        boolean isDigitalAvatar = msg.isGroupDigitalAvatar() || Boolean.TRUE.equals(meta.get("avatar_mode"));
        if (!isDigitalAvatar) {
            return CompletableFuture.completedFuture(null);
        }

        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm ? copyMap(pm) : new LinkedHashMap<>();
        String eventType = str(payload.get("event_type"));
        if (SKIP_EVENT_TYPES.contains(eventType)) {
            return CompletableFuture.completedFuture(null);
        }

        String chatType = str(meta.get("chat_type")).strip();
        if (!"group".equals(chatType)) {
            return CompletableFuture.completedFuture(null);
        }

        IMPlatformAdapter adapter = adapters.get(msg.getChannelId());
        if (adapter == null) {
            return CompletableFuture.completedFuture(null);
        }

        String content = extractContent(msg);
        if (content.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        // clear answered pending interaction (must happen before followup prefix parsing)
        String answeredUserId = str(meta.get("interaction_answered_user_id")).strip();
        if (!answeredUserId.isEmpty()) {
            String sessionId = msg.getSessionId() == null ? "" : msg.getSessionId().strip();
            if (!sessionId.isEmpty()) {
                PendingInteraction existing = PendingInteraction.findGroupPending(sessionId, answeredUserId);
                if (existing != null) {
                    existing.remove();
                    LOG.info("[IMOutboundPipeline] clear_pending: session={} user={}", sessionId, answeredUserId);
                }
            }
        }

        // followup prefix parsing (takes priority over the routing logic)
        Matcher groupMatch = RE_GROUP_FOLLOWUP.matcher(content);
        if (groupMatch.find()) {
            return handleGroupFollowup(msg, meta, adapter, content, groupMatch);
        }
        Matcher dmMatch = RE_DM_FOLLOWUP.matcher(content);
        if (dmMatch.find()) {
            return handleDmFollowup(msg, meta, adapter, content);
        }

        // existing routing logic
        if (!str(meta.get("reply_scope")).strip().isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        String candidateUserId = adapter.getCandidateUserId(meta);
        if (candidateUserId.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        LOG.info("[IMOutboundPipeline] 继续处理: channel={} candidate={} content_len={}",
                msg.getChannelId(), candidateUserId, content.length());

        boolean keywordHit = isPersonalActionReply(content);

        return classifyPersonalAction(adapter.getPlatformName(), meta, content).thenCompose(classification -> {
            Boolean isPersonal = (Boolean) classification[0];
            String llmRaw = (String) classification[1];
            if (isPersonal == null) {
                LOG.info("[IMOutboundPipeline] LLM 无结果，关键词兜底={}: channel={} request={} llm_output={} content_snippet={}",
                        keywordHit, msg.getChannelId(), msg.getId(), llmRaw, truncate(content, 100));
                isPersonal = keywordHit;
            } else if (isPersonal) {
                LOG.info("[IMOutboundPipeline] LLM=DM: channel={} request={} keyword_hit={} llm_output={} content_snippet={}",
                        msg.getChannelId(), msg.getId(), keywordHit, llmRaw, truncate(content, 100));
            } else {
                LOG.info("[IMOutboundPipeline] LLM=CHAT: channel={} request={} keyword_hit={} llm_output={} content_snippet={}",
                        msg.getChannelId(), msg.getId(), keywordHit, llmRaw, truncate(content, 100));
            }

            if (!isPersonal) {
                LOG.info("[IMOutboundPipeline] 判定为群聊，不升级 DM: channel={} request={}", msg.getChannelId(), msg.getId());
                return CompletableFuture.completedFuture(null);
            }
            meta.put("reply_scope", "dm");
            meta.put(adapter.getReplyUserIdKey(), candidateUserId);
            meta.put("reply_reason", str(meta.getOrDefault("reply_candidate_reason", "processor_target_user")).strip());
            meta.put("reply_personal_action", true);
            msg.setMetadata(meta);
            LOG.info("[IMOutboundPipeline] 升级为私发: channel={} request={} reply_user_id_key={}",
                    msg.getChannelId(), msg.getId(), adapter.getReplyUserIdKey());
            return CompletableFuture.completedFuture(null);
        });
    }

    // ── followup handlers ────────────────────────────────────────────────

    private CompletableFuture<Void> handleGroupFollowup(Message msg, Map<String, Object> meta,
            IMPlatformAdapter adapter, String content, Matcher match) {
        String targetName = match.group(1) == null ? "" : match.group(1).strip();
        String stripped = RE_GROUP_FOLLOWUP.matcher(content).replaceAll("").strip();

        String targetUserId = "";
        if (!targetName.isEmpty()) {
            targetUserId = adapter.resolveUserIdByName(targetName);
        }

        if (targetUserId.isEmpty()) {
            String senderUserId = str(meta.getOrDefault(
                    meta.containsKey("im_sender_user_id") ? "im_sender_user_id" : (meta.containsKey("open_id") ? "open_id" : "sender_id"),
                    "")).strip();
            if (!senderUserId.isEmpty()) {
                targetUserId = senderUserId;
                if (targetName.isEmpty()) {
                    targetName = adapter.resolveUserDisplayName(senderUserId);
                }
            } else {
                String candidateUserId = adapter.getCandidateUserId(meta);
                if (!candidateUserId.isEmpty()) {
                    targetUserId = candidateUserId;
                    if (targetName.isEmpty()) {
                        targetName = str(meta.get("reply_target_name")).strip();
                    }
                }
            }
        }

        meta.put("interaction_mention_user", targetName);
        meta.put("interaction_mention_user_id", targetUserId);
        meta.put("interaction_question", true);

        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm ? copyMap(pm) : new LinkedHashMap<>();
        payload.put("content", content);
        msg.setPayload(payload);

        String sessionId = msg.getSessionId() == null ? "" : msg.getSessionId().strip();
        String originContent = str(meta.get("avatar_original_query")).strip();
        String originSenderId = str(meta.getOrDefault(
                meta.containsKey("im_sender_user_id") ? "im_sender_user_id" : (meta.containsKey("open_id") ? "open_id" : "sender_id"),
                "")).strip();
        String originSenderName = targetName;

        PendingInteraction pi = new PendingInteraction(
                "gpq_" + sessionId + "_" + targetUserId,
                "group",
                msg.getChannelId(),
                sessionId,
                originContent,
                originSenderName,
                originSenderId,
                stripped,
                targetUserId);
        pi.setTargetUserName(targetName);
        pi.setOriginMetadata(new LinkedHashMap<>(meta));
        pi.save();

        msg.setMetadata(meta);
        LOG.info("[IMOutboundPipeline] 群聊追问: session={} target={}({}) question={}",
                sessionId, targetName, targetUserId, truncate(stripped, 80));
        return CompletableFuture.completedFuture(null);
    }

    private CompletableFuture<Void> handleDmFollowup(Message msg, Map<String, Object> meta,
            IMPlatformAdapter adapter, String content) {
        String stripped = RE_DM_FOLLOWUP.matcher(content).replaceAll("").strip();

        meta.put("reply_scope", "dm");
        meta.put("interaction_question", true);

        String candidateUserId = adapter.getCandidateUserId(meta);
        if (!candidateUserId.isEmpty()) {
            meta.put(adapter.getReplyUserIdKey(), candidateUserId);
        }

        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm ? copyMap(pm) : new LinkedHashMap<>();
        payload.put("content", content);
        msg.setPayload(payload);

        String sessionId = msg.getSessionId() == null ? "" : msg.getSessionId().strip();
        String originContent = str(meta.get("avatar_original_query")).strip();
        String originSenderName = str(meta.get("reply_target_name")).strip();
        String originSenderId = str(meta.getOrDefault(
                meta.containsKey("im_sender_user_id") ? "im_sender_user_id" : (meta.containsKey("open_id") ? "open_id" : "sender_id"),
                "")).strip();
        String targetUserId = candidateUserId.isEmpty() ? "" : candidateUserId;

        SecureRandom rnd = new SecureRandom();
        byte[] buf = new byte[4];
        rnd.nextBytes(buf);
        StringBuilder hex = new StringBuilder();
        for (byte b : buf) {
            hex.append(String.format("%02x", b));
        }
        PendingInteraction pi = new PendingInteraction(
                "iact_" + msg.getChannelId() + "_" + hex,
                "dm",
                msg.getChannelId(),
                sessionId,
                originContent,
                originSenderName,
                originSenderId,
                stripped,
                targetUserId);
        pi.setOriginMetadata(new LinkedHashMap<>(meta));
        pi.save();

        msg.setMetadata(meta);
        LOG.info("[IMOutboundPipeline] DM 追问: session={} target={} question={}",
                sessionId, targetUserId, truncate(stripped, 80));
        return CompletableFuture.completedFuture(null);
    }

    // ── helpers ───────────────────────────────────────────────────────────

    /** Extract the text content from an outbound message (mirrors Python {@code _extract_content}). */
    @SuppressWarnings("unchecked")
    static String extractContent(Message msg) {
        Map<String, Object> payload = msg.getPayload() instanceof Map<?, ?> pm ? (Map<String, Object>) pm : Map.of();
        Object content = payload.get("content");
        if (content instanceof String s) {
            return s.strip();
        }
        if (content instanceof Map<?, ?> cm) {
            for (String key : new String[]{"output", "text", "message"}) {
                Object val = cm.get(key);
                if (val instanceof String s && !s.isBlank()) {
                    return s.strip();
                }
            }
        }
        return content == null ? "" : String.valueOf(content).strip();
    }

    /**
     * Classify whether the reply is a personal action (mirrors Python {@code _classify_personal_action}).
     *
     * <p>Builds a prompt and calls {@link Model#invoke} with {@code temperature=0, timeout=60s}.
     * Parses the response text for "DM" (→ true) / "CHAT" (→ false); on failure returns
     * {@code null}, causing the pipeline to fall back to the keyword classifier.
     *
     * @return {@code [Boolean, llm_raw_text]} — {@code true}=DM, {@code false}=CHAT, {@code null}=failed
     */
    CompletableFuture<Object[]> classifyPersonalAction(String platformName, Map<String, Object> metadata, String content) {
        if (!ensureLlm()) {
            return CompletableFuture.completedFuture(new Object[]{null, ""});
        }
        String targetName = str(metadata.get("reply_target_name")).strip();
        if (targetName.isEmpty()) {
            targetName = "目标用户";
        }
        String originalQuery = str(metadata.get("avatar_original_query")).strip();

        String querySection = "";
        if (!originalQuery.isEmpty()) {
            querySection = "群聊中的原始提问：\n" + truncate(originalQuery, 300) + "\n\n";
        }
        String prompt =
                "请判断下面这条" + platformName + "机器人回复，是否应该私发给特定用户，而不是直接回到群里。\n\n"
                + "判断标准：\n"
                + "- 如果内容是在为该用户记录待办、设置提醒、安排日程、私下跟进、单独通知，输出 DM\n"
                + "- 如果内容是在公开回复群讨论、解释问题、同步信息、继续群聊协作，输出 CHAT\n"
                + "- 只输出 DM 或 CHAT，不要输出其他内容\n\n"
                + querySection
                + "目标用户：" + targetName + "\n"
                + "机器人回复：\n" + truncate(content, 500);

        LOG.info("[IMOutboundPipeline] LLM 请求: model={} target={} content_len={} prompt:\n{}",
                llmModelName, targetName, content == null ? 0 : content.length(), prompt);

        final Model llmRef = llm;
        final String finalLlmModelName = llmModelName;
        final String finalPrompt = prompt;
        return CompletableFuture.supplyAsync(() -> {
            try {
                List<UserMessage> messages = new ArrayList<>();
                messages.add(new UserMessage(finalPrompt));
                AssistantMessage result = llmRef.invoke(
                        messages, null, 0f, null, null, null, finalLlmModelName, null, 60f, null);
                String text = (result != null && result.getContent() != null)
                        ? String.valueOf(result.getContent()).strip().toUpperCase() : "";
                LOG.info("[IMOutboundPipeline] LLM 原始返回: {}", text);
                if (text.contains("DM")) {
                    return new Object[]{Boolean.TRUE, text};
                }
                if (text.contains("CHAT")) {
                    return new Object[]{Boolean.FALSE, text};
                }
                LOG.warn("[IMOutboundPipeline] LLM 返回无法解析为 DM/CHAT: {}", text);
                return new Object[]{null, text};
            } catch (Exception e) {
                LOG.warn("[IMOutboundPipeline] LLM 判断回复投递意图失败: {}", e.getMessage());
                return new Object[]{null, ""};
            }
        }, Executors.newVirtualThreadPerTaskExecutor());
    }

    /** Keyword fallback: roughly judge whether the reply is better sent as DM (mirrors Python {@code _is_personal_action_reply}). */
    static boolean isPersonalActionReply(String content) {
        String normalized = content == null ? "" : content.replaceAll("\\s+", "");
        if (normalized.isEmpty()) {
            return false;
        }
        for (String kw : GROUP_ACK_KEYWORDS) {
            if (normalized.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> copyMap(Map<?, ?> src) {
        return new LinkedHashMap<>((Map<String, Object>) src);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String envOr(Object cfgVal, String envName) {
        if (cfgVal instanceof String s && !s.strip().isEmpty()) {
            return s;
        }
        String env = System.getenv(envName);
        return env == null ? "" : env;
    }

    private static String resolveModelName(Map<String, Object> react, Map<String, Object> mcc) {
        if (react.get("model_name") instanceof String s && !s.strip().isEmpty()) {
            return s.strip();
        }
        if (mcc.get("model_name") instanceof String s2 && !s2.strip().isEmpty()) {
            return s2.strip();
        }
        String env = System.getenv("MODEL_NAME");
        return (env != null && !env.strip().isEmpty()) ? env.strip() : "gpt-4o";
    }

    private static Double asDouble(Object o) {
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        return null;
    }

    private static Integer asInteger(Object o) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        return null;
    }

    private static boolean asBool(Object o) {
        if (o instanceof Boolean b) {
            return b;
        }
        if (o instanceof String s) {
            return Boolean.parseBoolean(s);
        }
        return true;
    }

    private static boolean isStandardRequestKey(String key) {
        return "model".equals(key) || "temperature".equals(key) || "top_p".equals(key)
                || "max_tokens".equals(key) || "stop".equals(key) || "user".equals(key)
                || "seed".equals(key);
    }
}
