/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.extractor;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.conversation.MessageHistorySupport;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.util.StudioSessionModelMaps;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Extractor component engine — strict 1:1 with Python {@code flow_extractor.Extractor}.
 *
 * @since 2026-08-26
 */
public final class ExtractorEngine {
    private final String nodeId;
    private final ExtractorLlmExtractor.ModelInvoker presetInvoker;

    private ExtractorLlmExtractor llmExtractor;
    private ExtractorConfig config;
    private Map<String, Object> modelMap = Map.of();
    private String userResponse = "";
    private Map<String, Object> inputs = Map.of();
    private Map<String, Object> extractedKeyFields = new LinkedHashMap<>();

    /**
     * ExtractorEngine.
     *
     * @param nodeId nodeId
     * @since 0.1.0
     */
    public ExtractorEngine(String nodeId) {
        this.nodeId = nodeId;
        this.presetInvoker = null;
    }

    /**
     * Direct unit-test entry (init + invoke without lazy path).
     *
     * @param nodeId nodeId
     * @param config config
     * @param invoker invoker
     * @since 0.1.0
     */
    public ExtractorEngine(String nodeId, ExtractorConfig config, ExtractorLlmExtractor.ModelInvoker invoker) {
        this.nodeId = nodeId;
        this.presetInvoker = invoker;
        init(config.rawConfigs(), null, invoker);
    }

    /**
     * * Python {@code init(conf, session, context)} — validates config and wires LLM.
     *
     * @param conf conf
     * @param session session
     * @since 0.1.0
     */
    public void init(Map<String, Object> conf, NodeSessionApi session) {
        init(conf, session, presetInvoker);
    }
        private void init(Map<String, Object> conf, NodeSessionApi session,
            ExtractorLlmExtractor.ModelInvoker testInvoker) {
        ExtractorConfigValidator.checkConfig(nodeId, conf);
        this.config = ExtractorConfig.fromNodeConfigs(conf);
        this.modelMap = StudioSessionModelMaps.resolveModelMap(session);
        this.llmExtractor = createLlmInstance(testInvoker);
        this.extractedKeyFields = new LinkedHashMap<>();
        this.userResponse = "";
        this.inputs = Map.of();
    }

    /**
     * * Python {@code invoke} → {@code reply_key_fields} → {@code as_dict}.
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return result
     * @since 0.1.0
     */
    public Map<String, Object> invoke(
            Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        if (llmExtractor == null) {
            init(resolveConfig(inputs), session);
        }

        Map<String, Object> inputsData = userFieldsOf(inputs);

        List<Map<String, Object>> convHistory = getLatestChatHistory(context, null);
        userResponse =
                convHistory.isEmpty() ? "" : str(convHistory.get(convHistory.size() - 1).get("content"));

        traceUser(session, userResponse);

        this.inputs = inputsData.isEmpty() ? Map.of() : inputsData;

        Map<String, Object> keyFields = replyKeyFields(context, session);
        return asDict(keyFields);
    }

    private Map<String, Object> replyKeyFields(ModelContext context, NodeSessionApi session) {
        updateKeyFields(context, session);
        return new LinkedHashMap<>(extractedKeyFields);
    }

    private void updateKeyFields(ModelContext context, NodeSessionApi session) {
        List<Map<String, Object>> chatHistory =
                getLatestChatHistory(context, config.chatHistoryMaxRounds());
        Map<String, Object> cur = llmExtractor.extract(userResponse, chatHistory, session);
        extractedKeyFields.clear();
        extractedKeyFields.putAll(filterToKnownFields(cur));
    }

    private Map<String, Object> asDict(Map<String, Object> keyFields) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (userResponse != null && !userResponse.isBlank()) {
            result.put("USER_RESPONSE", userResponse);
        }
        // L1#26 / oracle reply_key_fields: ExtractorOutput.question is never assigned → omitted.
        result.putAll(keyFields);
        return result;
    }

    private ExtractorLlmExtractor createLlmInstance(ExtractorLlmExtractor.ModelInvoker testInvoker) {
        if (config.modelName().isBlank() || config.modelType().isBlank()) {
            throw new NodeExecutionException(
                    nodeId,
                    "jiuwen.extractor",
                    NodeCauseCode.NODE_CONFIG_INVALID,
                    "model_name and model_type are required");
        }
        ExtractorLlmExtractor.ModelInvoker invoker = testInvoker;
        if (invoker == null) {
            invoker = ExtractorLlmExtractor.createDefaultInvoker(config, modelMap);
        }
        return new ExtractorLlmExtractor(nodeId, config, invoker, modelMap);
    }

    private Map<String, Object> resolveConfig(Map<String, Object> inputs) {
        if (inputs != null) {
            Object c = inputs.get("config");
            if (c instanceof Map<?, ?> m) {
                Map<String, Object> out = new LinkedHashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
        }
        return Map.of();
    }

    /**
     * Python: keep only keys in {@code cn_fields_name} (empty config → no keys).
     *
     * @param extracted extracted
     * @return result
     * @since 0.1.0
     */
    private Map<String, Object> filterToKnownFields(Map<String, Object> extracted) {
        Map<String, Object> out = new LinkedHashMap<>();
        extracted.forEach((k, v) -> {
            if (config.cnFieldsName().containsKey(k)) {
                out.put(k, v);
            }
        });
        return out;
    }

    /**
     * * Python {@code get_latest_chat_history(context, k)} — context messages only.
     *
     * @param context context
     * @param k k
     * @return result
     * @since 0.1.0
     */
    private List<Map<String, Object>> getLatestChatHistory(ModelContext context, Object k) {
        Object effectiveK = k;
        if (!config.withChatHistory()) {
            effectiveK = 0;
        }

        List<Map<String, Object>> chatHistory = new ArrayList<>();
        if (context != null) {
            for (BaseMessage msg : context.getMessages()) {
                chatHistory.add(MessageHistorySupport.toHistoryTurn(msg));
            }
        }

        try {
            return ExtractorLlmExtractor.getLatestKRoundsChat(chatHistory, effectiveK);
        } catch (IllegalArgumentException e) {
            throw new NodeExecutionException(
                    nodeId,
                    "jiuwen.extractor",
                    NodeCauseCode.NODE_INVOKE_FAILED,
                    e.getMessage(),
                    e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> userFieldsOf(Map<String, Object> inputs) {
        if (inputs == null) {
            return Map.of();
        }
        Object uf = inputs.get("userFields");
        if (uf instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return Map.of();
    }

    private static void traceUser(NodeSessionApi session, String user) {
        if (session == null) {
        return;
    }
        try {
            session.trace(Map.of("user", user == null ? "" : user));
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock session
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
