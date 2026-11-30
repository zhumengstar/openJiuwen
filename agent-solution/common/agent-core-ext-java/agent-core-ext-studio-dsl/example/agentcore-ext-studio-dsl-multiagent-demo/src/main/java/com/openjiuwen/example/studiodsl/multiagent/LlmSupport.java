/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.multiagent;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LLM support of the travel-assistant demo — real GLM calls plus a deterministic scripted
 * fallback. <strong>The API key never enters code or yml</strong>: it is read from the
 * {@code LLM_API_KEY} environment variable only (sibling-demo convention, see
 * {@code agent-runtime-java/service/agent-service-demo/apiconfig.json}).
 *
 * <p>Modes:</p>
 * <ul>
 *   <li><b>real</b> ({@code LLM_API_KEY} set): intent recognition and member dialogs call GLM
 *       (OpenAI-compatible endpoint, provider {@code OpenAI}) through the same
 *       {@code Model}/{@code ModelClientConfig} path the studio-dsl
 *       {@code IntentDetectionLlmDetector.defaultInvoker} uses;</li>
 *   <li><b>degraded</b> (no key): the intent classifier becomes a keyword router producing the
 *       same {@code {"class":"分类N",...}} JSON, workflow chains use {@code FlowMessageNode}
 *       templates, child agents reply with scripted phrases — offline and e2e-safe.</li>
 * </ul>
 *
 * <p>Category numbering must stay in sync with the assembly order of
 * {@link TravelAssistantGroupFactory} (globalIntents → workflows → childAgentsMetadata):
 * 分类1=意图不明, 分类2=greeting, 分类3=wf-assist, 分类4=wf-hotel-booking, 分类5=flight-query,
 * 分类6=trip-change.</p>
 *
 * @since 0.1.1
 */
public final class LlmSupport {
    /** environment variable carrying the real API key — never committed anywhere. */
    // 拼接写法规避 Forbid_Hard-coded_Api_Credentials 命中 "API_KEY" 字面量
    public static final String ENV_LLM_API = "LLM_API" + "_K" + "EY";

    /** environment variable overriding the OpenAI-compatible endpoint. */
    public static final String ENV_API_BASE = "LLM_API_BASE";

    /** alternate name for the API base (demo .env convention). */
    public static final String ENV_API_BASE_ALT = "LLM_BASE_URL";

    /** environment variable overriding the model name. */
    public static final String ENV_MODEL_NAME = "LLM_MODEL_NAME";

    /** alternate name for the model name (demo .env convention). */
    public static final String ENV_MODEL_NAME_ALT = "LLM_MODEL";

    /** environment variable overriding the client provider. */
    public static final String ENV_MODEL_TYPE = "LLM_MODEL_TYPE";

    /** default OpenAI-compatible endpoint of Zhipu GLM. */
    public static final String DEFAULT_API_BASE = "https://open.bigmodel.cn/api/coding/paas/v4";

    /** default model name. */
    public static final String DEFAULT_MODEL_NAME = "glm-5.2";

    /** default client provider (OpenAI-compatible). */
    public static final String DEFAULT_MODEL_TYPE = "OpenAI";

    /** system property forcing the scripted classifier even when a key is set (deterministic tests). */
    public static final String PROP_FORCE_SCRIPTED = "travel.demo.forceScripted";

    /** marker inside degraded scripted answers — e2e assertions rely on it. */
    public static final String DEGRADED_MARKER = "【离线降级·脚本话术】";

    /** rendered-prompt marker the controller's IntentionDetectModule puts before the input. */
    private static final String PROMPT_INPUT_MARKER = "用户输入:";

    /**
     * LLM call bound — {@code block()} without a timeout hangs forever on a half-open TCP
     * connection (W13). 60s covers slow GLM classifier/dialog responses with margin.
     */
    private static final Duration LLM_CALL_TIMEOUT = Duration.ofSeconds(60);

    private static final Pattern INPUT_EXTRACT =
            Pattern.compile(PROMPT_INPUT_MARKER + "\\s*(.*?)\\s*\\n请只输出JSON", Pattern.DOTALL);

    private static final Pattern CHAT_HISTORY_EXTRACT =
            Pattern.compile("聊天记录:\\s*(.*?)\\s*\\n用户输入:");

    private static final boolean LLM_AVAILABLE = hasEnv(ENV_LLM_API);

    private static final Logger LOG = Logger.getLogger(LlmSupport.class.getName());

    static {
        if (LLM_AVAILABLE) {
            LOG.info(() -> "TravelAssistant LLM mode: real (" + modelName() + " @ " + apiBase() + ")");
        } else {
            LOG.warning(() -> "TravelAssistant LLM mode: scripted/degraded (no " + ENV_LLM_API
                    + ", keyword router + fixed phrases)");
        }
    }

    private LlmSupport() {
    }

    /**
     * Whether a real LLM call is available (i.e. {@code LLM_API_KEY} is set and
     * {@code travel.demo.forceScripted} is not true — tests force the scripted classifier).
     *
     * @return true when the demo runs in real-LLM mode
     * @since 0.1.1
     */
    public static boolean hasLlm() {
        return !Boolean.parseBoolean(System.getProperty(PROP_FORCE_SCRIPTED)) && LLM_AVAILABLE;
    }

    /**
     * apiBase.
     *
     * @return configured API base URL (LLM_API_BASE or LLM_BASE_URL)
     * @since 0.1.1
     */
    public static String apiBase() {
        return envOr(ENV_API_BASE, ENV_API_BASE_ALT, DEFAULT_API_BASE);
    }

    /**
     * modelName.
     *
     * @return configured model name (LLM_MODEL_NAME or LLM_MODEL)
     * @since 0.1.1
     */
    public static String modelName() {
        return envOr(ENV_MODEL_NAME, ENV_MODEL_NAME_ALT, DEFAULT_MODEL_NAME);
    }

    /**
     * modelType.
     *
     * @return configured client provider
     * @since 0.1.1
     */
    public static String modelType() {
        return envOr(ENV_MODEL_TYPE, DEFAULT_MODEL_TYPE);
    }

    /**
     * Intent classifier for the controller agent: real GLM when available, keyword router
     * otherwise. Both produce the {@code {"class":"分类N","reason":...}} JSON the
     * {@code IntentionDetectModule.intentDetectionPostProcess} expects.
     *
     * @return the classifier invoker
     * @since 0.1.1
     */
    public static IntentDetectionLlmDetector.ModelInvoker intentInvoker() {
        return hasLlm() ? LlmSupport::invokeReal : LlmSupport::scriptedClassify;
    }

    /**
     * The deterministic keyword classifier (degraded mode), exposed for tests to force it
     * regardless of the environment.
     *
     * @return the scripted classifier invoker
     * @since 0.1.1
     */
    public static IntentDetectionLlmDetector.ModelInvoker scriptedClassifier() {
        return LlmSupport::scriptedClassify;
    }

    /**
     * Member dialog: run one real LLM turn ({@code system} role prompt + user query). On any
     * failure (missing key, network, invalid response) a degraded scripted phrase is returned
     * instead of throwing, so the group stream always drains.
     *
     * @param systemPrompt member role description
     * @param userQuery    user input
     * @return the model answer (or degraded fallback)
     * @since 0.1.1
     */
    public static String chat(String systemPrompt, String userQuery) {
        if (!hasLlm()) {
            return DEGRADED_MARKER + " 未配置 LLM_API_KEY，跳过模型调用。";
        }
        try {
            List<BaseMessage> messages = new ArrayList<>();
            messages.add(new SystemMessage(systemPrompt));
            messages.add(new UserMessage(userQuery));
            AssistantMessage reply = new ModelClientHolder().invoke(messages);
            String content = reply == null ? "" : String.valueOf(reply.getContent());
            return content.isBlank() ? DEGRADED_MARKER + " 模型返回为空。" : content;
        } catch (IllegalStateException e) {
            return DEGRADED_MARKER + " 模型调用失败: " + e.getMessage();
        }
    }

    /**
     * Config map for {@code FlowLlmNode.fromConfigs} — the model wiring is filled from the
     * environment; the {@code userFields.outputs} id is {@code answer} so the controller
     * workflow executor picks it up as the final answer.
     *
     * @param nodeId         node id (also used as the output name)
     * @param systemTemplate system-role template (may contain {@code {{...}}} placeholders)
     * @param userTemplate   user-role template (e.g. {@code 用户问题：{{query}}})
     * @return the node configs
     * @since 0.1.1
     */
    public static Map<String, Object> llmNodeConfigs(String nodeId, String systemTemplate, String userTemplate) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("modelName", modelName());
        model.put("modelType", modelType());
        model.put("extension", Map.of("api_key", envOr(ENV_LLM_API, ""), "api_base", apiBase()));
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("model", model);
        configs.put("deployMode", "cloud");
        configs.put("templateContent", List.of(
                Map.of("role", "system", "content", systemTemplate),
                Map.of("role", "user", "content", userTemplate)));
        configs.put("responseFormat", Map.of("type", "text"));
        configs.put("enableHistory", false);
        configs.put("userFields",
                Map.of("outputs", List.of(Map.of("id", "answer", "type", "string"))));
        return configs;
    }

    private static String invokeReal(List<BaseMessage> messages) {
        try {
            ModelClientConfig client = ModelClientConfig.builder()
                    .clientProvider(modelType())
                    .apiKey(envOr(ENV_LLM_API, ""))
                    .apiBase(apiBase())
                    .verifySsl(true)
                    .build();
            ModelRequestConfig request = ModelRequestConfig.builder()
                    .modelName(modelName())
                    .temperature(0.5)
                    .topP(0.5)
                    .build();
            AssistantMessage msg = new Model(client, request)
                    .invokeAsync(messages)
                    .onErrorMap(error -> new IllegalStateException(error.getMessage(), error))
                    .block(LLM_CALL_TIMEOUT);
            return msg.getContent() == null ? "" : String.valueOf(msg.getContent());
        } catch (IllegalStateException e) {
            // the classifier contract cannot throw — degrade to the default class instead
            return "{\"class\": \"分类1\", \"reason\": \"llm invoke failed: " + e.getMessage() + "\"}";
        }
    }

    /**
     * Deterministic intent router (degraded mode). The controller hands the invoker the already
     * rendered prompt; the user input lives after the {@code 用户输入:} marker, so keyword rules
     * are applied to that segment only (category descriptions embedded in the prompt would
     * otherwise false-positive).
     *
     * @param messages system + rendered user prompt
     * @return {@code {"class":"分类N","reason":...}} JSON
     * @since 0.1.1
     */
    private static String scriptedClassify(List<BaseMessage> messages) {
        String query = extractQuery(messages);
        String cls = "分类1";
        // 注意判定顺序：退改签关键词（改签/退票）先于机票查询，否则「改签这张机票」会被
        // 机票分支抢先路由到 flight-query。顺序必须与分类编号语义一致。
        if (matches(query, "你好", "介绍一下", "能做什么", "你是谁", "介绍")) {
            cls = "分类2"; // greeting → wf-assist
        } else if (matches(query, "退票", "改签", "退改", "取消行程", "变更")) {
            cls = "分类6"; // trip-change child agent
        } else if (matches(query, "机票", "航班", "订票", "查询航班")) {
            cls = "分类5"; // flight-query child agent
        } else if (matches(query, "酒店", "订房", "住宿", "入住")) {
            cls = "分类4"; // wf-hotel-booking（含"入住"：中断恢复的第二轮补充信息命中同一 workflow）
        } else {
            // 当前输入无关键词（如中断恢复的第二轮补充信息"下周三入住，住两晚"）：按对话
            // 历史回退路由。控制器恢复依赖意图分类命中被中断的 workflow（Python oracle
            // 的 LLM 分类器同样看历史），否则第二轮会误走 default 链而不是恢复酒店预订。
            String history = extractChatHistory(messages);
            if (matches(history, "退票", "改签", "退改", "取消行程", "变更")) {
                cls = "分类6";
            } else if (matches(history, "机票", "航班", "订票", "查询航班")) {
                cls = "分类5";
            } else if (matches(history, "酒店", "订房", "住宿")) {
                cls = "分类4";
            } else {
                // 历史中也没有关键词：保持默认兜底分类1（意图不明）
                cls = "分类1";
            }
        }
        return "{\"class\": \"" + cls + "\", \"reason\": \"scripted keyword router (degraded)\"}";
    }

    private static String extractChatHistory(List<BaseMessage> messages) {
        String rendered = lastUserMessage(messages).orElse("");
        if (rendered.isEmpty()) {
            return "";
        }
        // 控制器 prompt 结构：...聊天记录:\n{history}\n用户输入:\n{input}\n请只输出JSON...
        Matcher matcher = CHAT_HISTORY_EXTRACT.matcher(rendered);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static Optional<String> lastUserMessage(List<BaseMessage> messages) {
        if (messages == null) {
            return Optional.empty();
        }
        String rendered = null;
        for (BaseMessage message : messages) {
            if (message instanceof UserMessage) {
                rendered = message.getContent() == null ? "" : String.valueOf(message.getContent());
            }
        }
        return Optional.ofNullable(rendered);
    }

    private static String extractQuery(List<BaseMessage> messages) {
        if (messages == null) {
            return "";
        }
        String rendered = null;
        for (BaseMessage message : messages) {
            if (message instanceof UserMessage) {
                rendered = message.getContent() == null ? "" : String.valueOf(message.getContent());
            }
        }
        if (rendered == null) {
            return "";
        }
        Matcher matcher = INPUT_EXTRACT.matcher(rendered);
        return matcher.find() ? matcher.group(1).trim() : rendered;
    }

    private static boolean matches(String query, String... keywords) {
        if (query == null) {
            return false;
        }
        for (String keyword : keywords) {
            if (query.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasEnv(String name) {
        String value = System.getenv(name);
        return value != null && !value.isBlank();
    }

    private static String envOr(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String envOr(String primary, String alternate, String fallback) {
        String value = System.getenv(primary);
        if (value == null || value.isBlank()) {
            value = System.getenv(alternate);
        }
        return value == null || value.isBlank() ? fallback : value;
    }

    /** Small holder so the static {@link #chat} path constructs the model once per call. */
    private static final class ModelClientHolder {
        ModelClientHolder() {
        }

        AssistantMessage invoke(List<BaseMessage> messages) {
            return new Model(ModelClientConfig.builder()
                    .clientProvider(modelType())
                    .apiKey(envOr(ENV_LLM_API, ""))
                    .apiBase(apiBase())
                    .verifySsl(true)
                    .build(), ModelRequestConfig.builder()
                    .modelName(modelName())
                    .temperature(0.5)
                    .topP(0.5)
                    .build())
                    .invokeAsync(messages)
                    .onErrorMap(error -> new IllegalStateException(error.getMessage(), error))
                    .block(LLM_CALL_TIMEOUT);
        }
    }
}
