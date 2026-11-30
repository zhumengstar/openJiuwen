/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.controllerir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * LLM support of the controller-IR demo — <strong>real LLM only</strong>, no scripted fallback
 * (the workflows are fixed IR LLM/QA nodes; the model-mapping empty endpoint/apiKey would fail
 * the §7 assembly-time {@code requireResolved} check anyway). The API key never enters code or
 * yml: it is read from the {@code LLM_API_KEY} environment variable only (sibling-demo
 * convention, see {@code agentcore-ext-studio-dsl-multiagent-demo}).
 *
 * <p>Model mapping follows the bundle {@code model-mapping.json} convention (§4): bundle model
 * ids resolve against the host overlay — {@link #modelOverlay(Set)} maps every bundle model id
 * to the environment endpoint/apiKey, merged into the §7 assembly context.</p>
 *
 * @since 0.1.1
 */
public final class LlmSupport {
    /** environment variable carrying the real API key — never committed anywhere. */
    public static final String ENV_LLM_API = "LLM_API_KEY";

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

    /** optional JSON object of additional model request headers. */
    public static final String ENV_EXTRA_HEADERS = "LLM_EXTRA_HEADERS";

    /** system-property alternative for {@link #ENV_EXTRA_HEADERS}. */
    public static final String PROPERTY_EXTRA_HEADERS = "llm.extra.headers";

    /** default OpenAI-compatible endpoint of Zhipu GLM. */
    public static final String DEFAULT_API_BASE = "https://open.bigmodel.cn/api/coding/paas/v4";

    /** default model name. */
    public static final String DEFAULT_MODEL_NAME = "glm-5.2";

    /** default client provider (OpenAI-compatible). */
    public static final String DEFAULT_MODEL_TYPE = "OpenAI";

    /** LLM call bound — {@code block()} without a timeout hangs forever on a half-open TCP connection. */
    private static final Duration LLM_CALL_TIMEOUT = Duration.ofSeconds(60);

    private static final Logger LOG = Logger.getLogger(LlmSupport.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static {
        if (hasLlm()) {
            LOG.info(() -> "ControllerIR LLM mode: real (" + modelName() + " @ " + apiBase() + ")");
        } else {
            LOG.warning(() -> "ControllerIR LLM mode: 无 " + ENV_LLM_API
                    + " —— 装配期模型映射强校验会失败（demo 契约：启动即失败并给出指引）");
        }
    }

    private LlmSupport() {
    }

    /**
     * Whether a real LLM call is available (i.e. {@code LLM_API_KEY} is set).
     *
     * @return true when the demo can run in real-LLM mode
     * @since 0.1.1
     */
    public static boolean hasLlm() {
        return !apiKey().isBlank();
    }

    /**
     * apiKey.
     *
     * @return the API key (never defaulted, never logged)
     * @since 0.1.1
     */
    public static String apiKey() {
        return envOr(ENV_LLM_API, "");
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
     * Host overlay for the §7 assembly context: every bundle model id → environment
     * endpoint/apiKey/clientProvider (model-mapping.json convention: fill per environment,
     * never commit keys). The provider matters under graph execution — Studio IR LLM nodes
     * carry a placeholder {@code modelType} ("LLM") which would otherwise reach core's model
     * client verbatim and fail with "unavailable model provider" (§4 resolveFromModelMap
     * falls back to the node modelType when the model-map row omits client_provider).
     *
     * @param modelIds bundle model ids (from the bundle model-mapping)
     * @return overlay mapping (empty-safe: no ids → empty mapping)
     * @since 0.1.1
     */
    public static IrModelMapping modelOverlay(Set<String> modelIds) {
        if (modelIds == null || modelIds.isEmpty()) {
            return IrModelMapping.empty();
        }
        Map<String, String> headers = extraHeaders();
        Map<String, IrModelMapping.Entry> entries = new LinkedHashMap<>();
        for (String modelId : modelIds) {
            if (modelId == null || modelId.isBlank()) {
                continue;
            }
            entries.put(modelId.strip(), new IrModelMapping.Entry(
                    modelId.strip(), apiBase(), apiKey(), modelType(), headers));
        }
        return new IrModelMapping(entries);
    }

    /**
     * Additional headers attached to controller intent and workflow model calls.
     *
     * @return immutable header map (empty when not configured)
     */
    static Map<String, String> extraHeaders() {
        String raw = envOrProperty(ENV_EXTRA_HEADERS, PROPERTY_EXTRA_HEADERS);
        if (raw.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode root = MAPPER.readTree(raw);
            if (!root.isObject()) {
                throw new IllegalStateException(ENV_EXTRA_HEADERS + " must be a JSON object");
            }
            Map<String, String> headers = new LinkedHashMap<>();
            root.fields().forEachRemaining(entry -> {
                if (entry.getValue() != null && entry.getValue().isValueNode()) {
                    String value = entry.getValue().asText("").strip();
                    if (!entry.getKey().isBlank() && !value.isEmpty()) {
                        headers.put(entry.getKey(), value);
                    }
                }
            });
            return Map.copyOf(headers);
        } catch (IOException exception) {
            throw new IllegalStateException(
                    ENV_EXTRA_HEADERS + " is not valid JSON: " + exception.getMessage(), exception);
        }
    }

    /**
     * Intent classifier for the controller agent: real LLM only (demo contract — no key means
     * startup fails in {@link ControllerIrGroupFactory#requireLlm()} before any request).
     * Produces the {@code {"class":"分类N","reason":...}} JSON the
     * {@code IntentionDetectModule.intentDetectionPostProcess} expects.
     *
     * @return the classifier invoker
     * @since 0.1.1
     */
    public static IntentDetectionLlmDetector.ModelInvoker intentInvoker() {
        return LlmSupport::invokeReal;
    }

    private static String invokeReal(List<BaseMessage> messages) {
        try {
            ModelClientConfig.Builder clientBuilder = ModelClientConfig.builder()
                    .clientProvider(modelType())
                    .apiKey(apiKey())
                    .apiBase(apiBase())
                    .verifySsl(true);
            Map<String, String> headers = extraHeaders();
            if (!headers.isEmpty()) {
                clientBuilder.headers(headers);
            }
            ModelClientConfig client = clientBuilder.build();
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

    private static String envOrProperty(String environment, String property) {
        String value = System.getenv(environment);
        if (value == null || value.isBlank()) {
            value = System.getProperty(property);
        }
        return value == null ? "" : value;
    }
}
