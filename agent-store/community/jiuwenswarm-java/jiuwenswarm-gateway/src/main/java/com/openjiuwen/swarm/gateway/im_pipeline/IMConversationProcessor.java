/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.im_pipeline;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.ReasoningInjector;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.gateway.message_handler.command_parser.SlashCommandParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;

/**
 * LLM-driven inbound message rewriter for the digital-avatar feature.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.im_pipeline.im_inbound.IMConversationProcessor}. The processor uses an
 * LLM to decide whether a group-chat message is relevant to the principal user, and if so rewrites it into a clearer
 * self-directed query.
 *
 * <p>The LLM invocation uses {@code com.openjiuwen.core.foundation.llm.Model} (agent-core-java). The
 * {@link #rewriteQuery} method builds a system+user prompt and calls {@link Model#invoke} to rewrite
 * the inbound group message into a self-directed query; on failure it returns {@code null}, causing
 * the pipeline to fall back to the original message.
 *
 * @since 0.2.0
 */
public class IMConversationProcessor {

    private static final Logger LOG = LoggerFactory.getLogger(IMConversationProcessor.class);

    /**
     * System prompt template for the LLM rewriter (mirrors Python {@code SYSTEM_PROMPT_TEMPLATE}).
     *
     * <p>Placeholders: {@code {principal_name}}, {@code {bot_mention_hint}}.
     */
    static final String SYSTEM_PROMPT_TEMPLATE = """
            你是{principal_name}的数字分身，活跃在即时通讯群聊中。当群里有其他用户发送与{principal_name}相关的消息时，你的任务是改写这条消息，使其更清晰、更完整，以便后续帮助{principal_name}生成恰当的回复。

            ## 消息格式说明

            收到的消息格式为：`[时间戳] [发送者]: 消息内容`
            例如：`[2026-03-20 14:44:34] [某人]: {bot_mention_hint} @{principal_name} 111`

            ## 判断是否需要处理（按优先级顺序）

            ### 必须回复的情况（不能输出[无需处理]）：

            1. **消息中@了机器人**：如果消息内容中出现机器人 mention（例如 {bot_mention_hint}），无论发送者是谁，都必须回复
            2. **其他人@了用户本人**：如果发送者不是{principal_name}本人，且消息中@了{principal_name}，必须回复

            ### 由模型判断的情况：

            如果以上条件都不满足，则根据以下标准判断：
            - 当前消息中提到了{principal_name}的名字
            - 当前消息是对{principal_name}之前发言的回复或延续
            - 当前消息是群聊中需要{principal_name}参与讨论的话题
            - 当前消息是否与群里其他人所发历史消息有关

            如果判断为无关，输出：[无需处理]

            ## 改写原则

            1. 明确发送者意图：对方想表达什么？是提问、请求、讨论还是闲聊？
            2. 补充上下文：如果消息涉及历史对话（如"那个文件"、"刚才说的"），补充具体信息
            3. 明确回复期望：对方期望什么样的回应？是解答问题、确认信息、还是参与讨论？
            4. 保留原意：不要改变消息的核心意图

            ## 输出要求

            直接输出改写后的消息，不要添加任何解释或额外内容。""";

    private final Path userProfilePath;
    private final String modelName;
    private final Map<String, Object> modelClientRaw;
    private final Map<String, Object> modelConfigRaw;
    // openjiuwen.core.foundation.llm.Model instance — lazy-initialized by ensureLlm().
    private Model llm;

    /**
     * @param userProfilePath optional override for the USER.md path (null → default {@code USER.md})
     * @param modelNameOverride optional override for the LLM model name (null → config/env default)
     * @since 0.2.0
     */
    public IMConversationProcessor(Path userProfilePath, String modelNameOverride) {
        this.userProfilePath = userProfilePath != null ? userProfilePath : Paths.getDeepagentUserMdPath();
        Object[] triple = loadModelConfig(modelNameOverride);
        this.modelName = (String) triple[0];
        @SuppressWarnings("unchecked")
        Map<String, Object> cfg = (Map<String, Object>) triple[1];
        this.modelClientRaw = cfg;
        @SuppressWarnings("unchecked")
        Map<String, Object> mco = triple[2] instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        this.modelConfigRaw = mco;
    }

    /** Convenience constructor with defaults. */
    public IMConversationProcessor() {
        this(null, null);
    }

    /**
     * Process an inbound message, returning whether to forward and what rewritten content to use.
     *
     * <p>Mirrors Python {@code process}. Returns an {@link InboundProcessResult}; {@code should_forward=false} suppresses
     * forwarding.
     *
     * @param msg            inbound message (read-only; the pipeline applies patches)
     * @param adapter        platform adapter
     * @param pendingContext optional pending-followup context string (nullable)
     * @return the processing result
     * @since 0.2.0
     */
    public CompletableFuture<InboundProcessResult> process(Message msg, IMPlatformAdapter adapter, String pendingContext) {
        if (msg.getReqMethod() != ReqMethod.CHAT_SEND) {
            return CompletableFuture.completedFuture(new InboundProcessResult(true, "non-chat-send"));
        }
        String text = extractText(msg);
        if (text == null || text.isEmpty()) {
            return CompletableFuture.completedFuture(new InboundProcessResult(true, "empty-content"));
        }
        if (SlashCommandParser.CONTROL_MESSAGE_TEXTS.contains(text.strip())) {
            return CompletableFuture.completedFuture(new InboundProcessResult(true, "control-message"));
        }

        Map<String, Object> metadata = msg.getMetadata() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(msg.getMetadata());
        String chatType = str(metadata.getOrDefault(metadata.containsKey("im_chat_type") ? "im_chat_type" : "chat_type", "")).strip().toLowerCase();
        if (!"group".equals(chatType)) {
            return CompletableFuture.completedFuture(new InboundProcessResult(true, "non-group-chat"));
        }

        String senderUserId = str(metadata.getOrDefault(
                metadata.containsKey("im_sender_user_id") ? "im_sender_user_id" : (metadata.containsKey("open_id") ? "open_id" : "sender_id"),
                "")).strip();
        String threadId = str(metadata.getOrDefault(
                metadata.containsKey("im_thread_id") ? "im_thread_id" : (metadata.containsKey("feishu_chat_id") ? "feishu_chat_id" : ""),
                msg.getSessionId() == null ? "" : msg.getSessionId())).strip();

        String principalUserId = adapter.getPrincipalUserId() == null ? "" : adapter.getPrincipalUserId().strip();
        String principalName = adapter.getPrincipalDisplayName() == null ? "" : adapter.getPrincipalDisplayName().strip();
        if (principalName.isEmpty()) {
            principalName = "用户";
        }
        if (principalUserId.isEmpty()) {
            return CompletableFuture.completedFuture(new InboundProcessResult(true, "missing-principal-user"));
        }

        if (shouldAlwaysReply(text, metadata, senderUserId, principalUserId, principalName, adapter.getBotMentionTokens())) {
            InboundProcessResult result = new InboundProcessResult(true, "always-reply");
            result.setMetadataPatch(adapter.buildRelevanceMetadata(metadata, senderUserId, true));
            return CompletableFuture.completedFuture(result);
        }

        String prompt = buildPrompt(threadId, senderUserId, text, resolveTimestampMs(msg.getTimestamp(), metadata),
                principalName, adapter, pendingContext);
        return rewriteQuery(prompt, principalName, adapter).thenCompose(rewrittenContent -> {
            if (rewrittenContent == null) {
                return CompletableFuture.completedFuture(new InboundProcessResult(true, "rewrite-failed"));
            }
            String normalized = rewrittenContent.strip();
            if ("[无需处理]".equals(normalized)) {
                if (hasImageContext(metadata)) {
                    return CompletableFuture.completedFuture(new InboundProcessResult(true, "image-fallback"));
                }
                InboundProcessResult r = new InboundProcessResult();
                r.setShouldForward(false);
                r.setReason("irrelevant");
                return CompletableFuture.completedFuture(r);
            }
            InboundProcessResult result = new InboundProcessResult(true, "rewritten");
            result.setRewrittenContent(normalized);
            result.setMetadataPatch(adapter.buildRelevanceMetadata(metadata, senderUserId, true));
            return CompletableFuture.completedFuture(result);
        });
    }

    // Helpers

    /**
     * Read the model name, model-client config, and model-config-obj from {@code config.yaml}
     * (mirrors Python {@code _load_model_config}).
     *
     * @param modelNameOverride optional model-name override
     * @return {@code [name, model_client_config_map, model_config_obj_map]}
     */
    static Object[] loadModelConfig(String modelNameOverride) {
        Map<String, Object> cfg;
        try {
            cfg = Config.getConfig();
        } catch (Exception e) {
            cfg = Map.of();
        }
        Map<String, Object> react = cfg.get("react") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        Map<String, Object> mcc = react.get("model_client_config") instanceof Map<?, ?> m2 ? (Map<String, Object>) m2 : Map.of();
        Map<String, Object> mco = react.get("model_config_obj") instanceof Map<?, ?> m3 ? (Map<String, Object>) m3 : Map.of();
        String name = "";
        if (modelNameOverride != null && !modelNameOverride.strip().isEmpty()) {
            name = modelNameOverride.strip();
        } else if (react.get("model_name") instanceof String s && !s.isEmpty()) {
            name = s;
        } else if (mcc.get("model_name") instanceof String s2 && !s2.isEmpty()) {
            name = s2;
        } else {
            String env = System.getenv("MODEL_NAME");
            if (env != null && !env.strip().isEmpty()) {
                name = env.strip();
            } else {
                name = "gpt-4o";
            }
        }
        return new Object[]{name, mcc, mco};
    }

    /** Extract the text content from a message (mirrors Python {@code _extract_text}). */
    static String extractText(Message msg) {
        if (!(msg.getParams() instanceof Map<?, ?>)) {
            return "";
        }
        Object query = msg.getParams().get("query");
        if (query instanceof String s && !s.isBlank()) {
            return s;
        }
        Object content = msg.getParams().get("content");
        if (content instanceof String s) {
            return s;
        }
        return "";
    }

    /** Resolve the message timestamp in milliseconds (mirrors Python {@code _resolve_timestamp_ms}). */
    static long resolveTimestampMs(double timestamp, Map<String, Object> metadata) {
        Object rawTs = metadata.get("timestamp_ms");
        if (rawTs instanceof Integer i) {
            return i.longValue();
        }
        if (rawTs instanceof Long l) {
            return l;
        }
        if (rawTs instanceof String s && !s.strip().isEmpty() && s.strip().matches("\\d+")) {
            return Long.parseLong(s.strip());
        }
        return (long) (timestamp * 1000);
    }

    /** Whether the metadata indicates an image message (mirrors Python {@code _has_image_context}). */
    static boolean hasImageContext(Map<String, Object> metadata) {
        String msgType = str(metadata.get("msg_type")).strip();
        if ("image".equals(msgType)) {
            return true;
        }
        Object merged = metadata.get("merged_msg_types");
        if (merged instanceof List<?> list) {
            for (Object item : list) {
                if ("image".equals(str(item).strip())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Whether the message should always be replied to without LLM (mirrors Python {@code _should_always_reply}).
     *
     * <p>Returns true if: the principal user is mentioned, a bot mention token is in the text, or (another user)
     * mentioned the principal by name.
     */
    static boolean shouldAlwaysReply(String text, Map<String, Object> metadata, String senderUserId,
            String principalUserId, String principalName, List<String> botMentions) {
        Object mentioned = metadata.getOrDefault(
                metadata.containsKey("im_mentioned_user_ids") ? "im_mentioned_user_ids" : "mentioned_open_ids",
                List.of());
        if (mentioned instanceof List<?> list) {
            for (Object item : list) {
                if (principalUserId.equals(str(item).strip())) {
                    return true;
                }
            }
        }

        if (botMentions != null) {
            for (String token : botMentions) {
                if (token != null && !token.isEmpty() && text.contains(token)) {
                    return true;
                }
                // check bot_name from config too
                try {
                    Map<String, Object> cfg = Config.getConfig();
                    Object botNameObj = cfg.get("bot_name");
                    if (botNameObj == null || botNameObj.toString().isEmpty()) {
                        Object channels = cfg.get("channels");
                        if (channels instanceof Map<?, ?> ch && ch.get("wecom") instanceof Map<?, ?> wc) {
                            botNameObj = wc.get("bot_name");
                        }
                    }
                    String botName = botNameObj == null ? "" : botNameObj.toString().strip();
                    if (!botName.isEmpty() && text.contains(botName)) {
                        return true;
                    }
                } catch (Exception e) {
                    LOG.debug("failed to get bot_name from config: {}", e.getMessage());
                }
            }
        }

        boolean isNotMe = !senderUserId.isEmpty() && !senderUserId.equals(principalUserId);
        if (isNotMe && !principalName.isEmpty() && text.contains("@" + principalName)) {
            return true;
        }
        return false;
    }

    /**
     * Build the LLM prompt from chat history, user profile, pending context, and current message (mirrors Python
     * {@code _build_prompt}).
     */
    String buildPrompt(String threadId, String senderUserId, String text, long timestampMs,
            String principalName, IMPlatformAdapter adapter, String pendingContext) {
        List<String> parts = new ArrayList<>();
        parts.add("=== 群聊历史消息 ===");
        List<IMHistoryMessage> history = adapter.loadRecentMessages(threadId, 500);
        if (history != null && !history.isEmpty()) {
            parts.add("最近 " + history.size() + " 条消息：\n");
            DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
            for (IMHistoryMessage m : history) {
                ZonedDateTime dt = ZonedDateTime.ofInstant(
                        Instant.ofEpochMilli(m.getTimestampMs()), ZoneId.systemDefault());
                String name = m.getUserName() == null || m.getUserName().isEmpty() ? "未知用户" : m.getUserName();
                parts.add("[" + dt.format(fmt) + "] [" + name + "]: " + m.getContent());
            }
            parts.add("");
        } else {
            parts.add("暂无历史消息\n");
        }

        parts.add("=== 用户画像 ===");
        String userProfile = loadUserProfile();
        parts.add(userProfile.isEmpty() ? "暂无用户画像信息" : userProfile);
        parts.add("");

        if (pendingContext != null && !pendingContext.isEmpty()) {
            parts.add("=== 待回答的追问 ===");
            parts.add(pendingContext);
            parts.add("");
        }

        parts.add("=== 当前消息 ===");
        String senderName = adapter.resolveUserDisplayName(senderUserId);
        if (senderName == null || senderName.isEmpty()) {
            senderName = "未知用户";
        }
        ZonedDateTime dt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(timestampMs), ZoneId.systemDefault());
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        parts.add("[" + dt.format(fmt) + "] [" + senderName + "]: " + text);
        parts.add("");

        return String.join("\n", parts);
    }

    /** Load the USER.md profile (mirrors Python {@code _load_user_profile}). */
    String loadUserProfile() {
        try {
            if (!Files.exists(userProfilePath)) {
                return "";
            }
            return Files.readString(userProfilePath);
        } catch (Exception e) {
            LOG.warn("[IMConversationProcessor] failed to read USER.md: {}", e.getMessage());
            return "";
        }
    }

    /**
     * Ensure the LLM client is initialized (mirrors Python {@code _ensure_llm}).
     *
     * <p>Reads the {@code react.model_client_config} section from {@code config.yaml}, resolves
     * API key / base / provider from config-or-env, builds reasoning-injected request kwargs
     * via {@link ReasoningInjector#buildReasoningModelRequestKwargs}, and constructs a
     * {@link Model} backed by {@link ModelClientConfig} + {@link ModelRequestConfig}.
     *
     * @return the initialized {@link Model}, or {@code null} on config failure (the pipeline
     *         then falls back to the original message)
     */
    Model ensureLlm() {
        if (llm != null) {
            return llm;
        }
        try {
            Map<String, Object> mcc = modelClientRaw == null ? Map.of() : modelClientRaw;
            Map<String, Object> modelConfigObj = new LinkedHashMap<>(
                    modelConfigRaw == null ? Map.of() : modelConfigRaw);
            // Temperature/top_p overrides — match Python's 0.2 / 0.7 defaults for the rewriter.
            modelConfigObj.put("temperature", 0.2);
            modelConfigObj.put("top_p", 0.7);

            String apiKey = envOrCfg(mcc.get("api_key"), "API_KEY").strip();
            String apiBase = envOrCfg(mcc.get("api_base"), "API_BASE").strip();
            if (apiBase.endsWith("/chat/completions")) {
                apiBase = apiBase.substring(0, apiBase.length() - "/chat/completions".length());
            }
            String clientProvider = envOrCfgDefault(mcc.get("client_provider"), "MODEL_PROVIDER", "OpenAI");
            Map<String, Object> customHeaders = Config.parseCustomHeadersPublic(
                    mcc.get("custom_headers") != null ? mcc.get("custom_headers") : System.getenv("CUSTOM_HEADERS"));

            // Reasoning-injected request kwargs — resolve model name + reasoning params.
            Map<String, Object> reasoningMcc = new LinkedHashMap<>(mcc);
            reasoningMcc.put("client_provider", clientProvider);
            reasoningMcc.put("api_base", apiBase);
            Map<String, Object> requestKwargs = ReasoningInjector.buildReasoningModelRequestKwargs(
                    reasoningMcc, modelConfigObj, modelName);

            ModelRequestConfig modelCfg = ModelRequestConfig.builder()
                    .modelName((String) requestKwargs.getOrDefault("model", modelName))
                    .temperature(asDouble(requestKwargs.get("temperature")))
                    .topP(asDouble(requestKwargs.get("top_p")))
                    .maxTokens(asInteger(requestKwargs.get("max_tokens")))
                    .stop((String) requestKwargs.get("stop"))
                    .build();
            // Stash any extra reasoning keys (reasoning_effort, extra_body, etc.) as extra fields.
            for (Map.Entry<String, Object> e : requestKwargs.entrySet()) {
                if (!isStandardRequestKey(e.getKey())) {
                    modelCfg.setExtraField(e.getKey(), e.getValue());
                }
            }

            ModelClientConfig.Builder clientBuilder = ModelClientConfig.builder()
                    .clientId("im_conversation_processor_client")
                    .clientProvider(clientProvider)
                    .apiKey(apiKey.isEmpty() ? "" : apiKey)
                    .apiBase(apiBase.isEmpty() ? "" : apiBase)
                    .timeout(180.0)
                    .verifySsl(asBool(mcc.getOrDefault("verify_ssl", Boolean.TRUE)));
            if (mcc.get("ssl_cert") != null) {
                clientBuilder.sslCert(String.valueOf(mcc.get("ssl_cert")));
            }
            if (customHeaders != null) {
                clientBuilder.headers(customHeaders);
            }
            ModelClientConfig clientCfg = clientBuilder.build();

            llm = new Model(clientCfg, modelCfg);
        } catch (Exception exc) {
            LOG.warn("[IMConversationProcessor] 初始化 LLM 失败，将回退原始消息: {}", exc.getMessage());
            llm = null;
        }
        return llm;
    }

    /**
     * Call the LLM to rewrite the query (mirrors Python {@code _rewrite_query}).
     *
     * <p>Builds the system+user prompt and calls {@link Model#invoke}. On failure returns
     * {@code null}, causing the pipeline to fall back to the original message.
     */
    CompletableFuture<String> rewriteQuery(String prompt, String principalName, IMPlatformAdapter adapter) {
        Model llmRef = ensureLlm();
        if (llmRef == null) {
            return CompletableFuture.completedFuture(null);
        }
        List<String> botMentions = adapter.getBotMentionTokens();
        String botMentionHint = (botMentions == null || botMentions.isEmpty())
                ? "@机器人" : String.join(" / ", botMentions);
        String systemPrompt = SYSTEM_PROMPT_TEMPLATE
                .replace("{principal_name}", principalName)
                .replace("{bot_mention_hint}", botMentionHint);

        List<BaseMessage> messages = List.of(
                new SystemMessage(systemPrompt),
                new UserMessage(prompt));
        return CompletableFuture.supplyAsync(() -> {
            try {
                AssistantMessage response = llmRef.invoke(
                        messages, null, null, null, null, null, modelName, null, null, null);
                if (response != null && response.getContent() instanceof String s) {
                    return s.strip().isEmpty() ? null : s.strip();
                }
                return null;
            } catch (Exception exc) {
                LOG.warn("[IMConversationProcessor] 调用 LLM 改写失败，将回退原始消息: {}", exc.getMessage());
                return null;
            }
        }, Executors.newVirtualThreadPerTaskExecutor());
    }

    private static boolean isStandardRequestKey(String key) {
        return "model".equals(key) || "temperature".equals(key) || "top_p".equals(key)
                || "max_tokens".equals(key) || "stop".equals(key) || "user".equals(key)
                || "seed".equals(key);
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

    private static String envOrCfg(Object cfgVal, String envName) {
        if (cfgVal instanceof String s && !s.strip().isEmpty()) {
            return s;
        }
        String env = System.getenv(envName);
        return env == null ? "" : env;
    }

    private static String envOrCfgDefault(Object cfgVal, String envName, String def) {
        if (cfgVal instanceof String s && !s.strip().isEmpty()) {
            return s.strip();
        }
        String env = System.getenv(envName);
        return (env == null || env.strip().isEmpty()) ? def : env.strip();
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
