/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.intentdetection;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.BranchRouter;
import com.openjiuwen.studio.dsl.contract.ToolRegistry;
import com.openjiuwen.studio.dsl.conversation.MessageHistorySupport;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.util.StudioSessionModelMaps;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * IntentDetection component — strict 1:1 with Python {@code intent_detection.IntentDetection}.
 *
 * @since 2026-08-26
 */
public final class IntentDetectionEngine {
    private static final String INPUT = "input";
    private static final String WORKFLOW_GLOBAL_INTENTS = "global_intents";
    private static final String WORKFLOW_CHAT_HISTORY = "workflow_chat_history";
    private static final String MEMORY_MESSAGE = "memory_message";
    private static final String USER_PROFILE_KEY = "userProfile";
    private static final String ENABLE_KEY = "enable";

    /**
     * * * Test-only LLM stub wired via constructor (mirrors Python patch).
     */
    private final String nodeId;
    private final Map<String, Object> llmConf;
    private final Map<String, Object> faqConfig;
    private final Map<String, Object> memConf;
    private final ToolRegistry toolRegistry;
    private final BranchRouter router;
    private final boolean hasBranch0;
    private final IntentDetectionLlmDetector.ModelInvoker testInvoker;

    private IntentDetectionConfig intentConfig;
    private final IntentDetectionConfig intentConfigRetry;
    private IntentDetectionState nodeState = new IntentDetectionState();
    private final IntentDetectionState nodeStateRetry = new IntentDetectionState();
    private String fewShotExample = "";

    private boolean enableKnowledge;

    /**
     * IntentDetectionEngine.
     *
     * @param nodeId nodeId
     * @param nodeConfigs nodeConfigs
     * @since 0.1.0
     */
    public IntentDetectionEngine(String nodeId, Map<String, Object> nodeConfigs) {
        this(nodeId, nodeConfigs, null, null);
    }

    /**
     * IntentDetectionEngine.
     *
     * @param nodeId nodeId
     * @param nodeConfigs nodeConfigs
     * @param toolRegistry toolRegistry
     * @since 0.1.0
     */
    public IntentDetectionEngine(String nodeId, Map<String, Object> nodeConfigs, ToolRegistry toolRegistry) {
        this(nodeId, nodeConfigs, null, toolRegistry);
    }

    /**
     * IntentDetectionEngine.
     *
     * @param nodeId nodeId
     * @param nodeConfigs nodeConfigs
     * @param modelInvoker modelInvoker
     * @param toolRegistry toolRegistry
     * @since 0.1.0
     */
    public IntentDetectionEngine(
            String nodeId,
            Map<String, Object> nodeConfigs,
            IntentDetectionLlmDetector.ModelInvoker modelInvoker,
            ToolRegistry toolRegistry) {
        this(
                nodeId,
                IntentDetectionConfig.fromNodeConfigs(nodeConfigs),
                nodeConfigs == null ? Map.of() : nodeConfigs,
                modelInvoker,
                toolRegistry);
    }

    IntentDetectionEngine(
            String nodeId,
            IntentDetectionConfig config,
            Map<String, Object> rawConfigs,
            IntentDetectionLlmDetector.ModelInvoker modelInvoker,
            ToolRegistry toolRegistry) {
        this.nodeId = nodeId;
        Map<String, Object> conf = rawConfigs == null ? Map.of() : rawConfigs;
        this.llmConf = conf;
        this.faqConfig = config.kgConfig();
        this.memConf = mapOf(conf.get("memory"));
        this.toolRegistry = toolRegistry;
        this.router = new BranchRouter();
        this.hasBranch0 =
                config.branches().stream().anyMatch(b -> "branch_0".equals(str(b.get("id"))));
        this.intentConfig = config;
        this.intentConfigRetry = config;
        this.enableKnowledge = config.enableKnowledge();
        this.testInvoker = modelInvoker;
        getKgInstance(faqConfig);
    }

    // --------------------------------------------------------------------------
    // State management (Python reset / get_state / load_state)
    // --------------------------------------------------------------------------

    /**
     * reset.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean reset() {
        this.intentConfig = intentConfigRetry;
        this.nodeState = nodeStateRetry.copy();
        this.fewShotExample = "";
        if (!hasBranch0) {
            this.intentConfig =
                    IntentDetectionConfigFormatter.withDefaultClass(
                            intentConfig, IntentDetectionConfig.DEFAULT_CLASS_ID_LEGACY);
        }
        return true;
    }

    /**
     * getState.
     *
     * @return result
     * @since 0.1.0
     */
    public IntentDetectionState getState() {
        return nodeState;
    }

    /**
     * loadState.
     *
     * @param state state
     * @since 0.1.0
     */
    public void loadState(IntentDetectionState state) {
        this.nodeState = state == null ? new IntentDetectionState() : state.copy();
    }
    // --------------------------------------------------------------------------
    // Branch router (Python add_branch / router / add_component)
    // --------------------------------------------------------------------------

    /**
     * addBranch.
     *
     * @param condition condition
     * @param target target
     * @param branchId branchId
     * @since 0.1.0
     */
    public void addBranch(Object condition, Object target, String branchId) {
        router.addBranch(condition, target, branchId);
    }

    /**
     * router.
     *
     * @return result
     * @since 0.1.0
     */
    public BranchRouter router() {
        return router;
    }
    // --------------------------------------------------------------------------
    // Main entry (Python invoke)
    // --------------------------------------------------------------------------

    /**
     * invoke.
     *
     * @param inputs inputs
     * @param session session
     * @param context context
     * @return result
     * @since 0.1.0
     */
    public Map<String, Object> invoke(
            Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        long startTime = System.nanoTime();
        // core 0.1.17：BranchRouter.setSession 对 null / mock 会话（getInner 不可解析）
        // 由容忍改为 fail-fast —— 无法绑定时保持默认路由（0.1.16 语义）；
        // setSession(Object) 形态不可解析时抛 IllegalArgumentException（反射异常 core 内已收敛）
        try {
            router.setSession(session);
        } catch (IllegalArgumentException e) {
            // keep default routing when the session shape cannot be resolved
        }
        Map<String, Object> modelMap = StudioSessionModelMaps.resolveModelMap(session);

        List<Map<String, Object>> chatHistory = getChatHistory(context, session);
        Map<String, Object> currentInputs = new LinkedHashMap<>();
        Map<String, Object> globalIntentMap = new LinkedHashMap<>();
        String intentClass = intentConfig.defaultClass();

        try {
            currentInputs = prepareDetectionInputs(inputs, chatHistory, session, globalIntentMap);
            globalIntentMap = mapOf(currentInputs.remove("global_intent_map"));
        } catch (IllegalArgumentException e) {
            raiseInputError(e.getMessage());
        }

        if (enableKnowledge) {
            intentClass = getFaqResult(currentInputs, chatHistory);
        }

        if (!intentClass.equals(intentConfig.defaultClass())) {
            Map<String, Object> idName = intentIdName(intentClass);
            return output(
                    intentClass,
                    "",
                    idName.get("classificationId"),
                    str(idName.get("name")));
        }

        String llmOutput = getLlmResult(currentInputs, session, modelMap);
        Map<String, Object> intentRes = handleDetectionResult(llmOutput, globalIntentMap, session);

        long durationMs = Math.round((System.nanoTime() - startTime) / 1_000_000.0);
        tracePerformance(session, durationMs);
        return intentRes;
    }

    // --------------------------------------------------------------------------
    // FAQ / knowledge (Python get_faq_result / get_kg_instance)
    // --------------------------------------------------------------------------

    private void getKgInstance(Map<String, Object> conf) {
        if (!enableKnowledge) {
        return;
    }
        String apiId = str(conf.get("apiId"));
        if (apiId.isBlank()) {
            apiId = str(conf.get("id"));
            if (apiId.isBlank() || toolRegistry == null || toolRegistry.find(apiId).isEmpty()) {
                enableKnowledge = false;
            }
        } else if (toolRegistry == null || toolRegistry.find(apiId).isEmpty()) {
            enableKnowledge = false;
        } else {
            String.valueOf(Boolean.FALSE);
        }
    }

    private String getFaqResult(Map<String, Object> currentInputs, List<Map<String, Object>> chatHistory) {
        String query = str(currentInputs.get(INPUT));
        IntentFaqMatcher.FaqMatchResult faq =
                IntentFaqMatcher.match(intentConfig, toolRegistry, query, chatHistory, enableKnowledge);
        String fewShot = faq.fewShotExample();
        if (fewShot != null && !fewShot.isEmpty()) {
            fewShotExample = fewShotExample.isEmpty() ? fewShot : fewShotExample + "\n" + fewShot;
        }
        currentInputs.put("example_content", fewShot);
        return faq.intentClass();
    }

    // --------------------------------------------------------------------------
    // LLM (Python get_llm_result)
    // --------------------------------------------------------------------------

    private String getLlmResult(
            Map<String, Object> currentInputs, NodeSessionApi session, Map<String, Object> modelMap) {
        IntentDetectionLlmDetector.ModelInvoker invoker = resolveInvoker();
        if (invoker == null && !intentConfig.hasModelWiring()) {
            throw new NodeExecutionException(
                    nodeId,
                    "jiuwen.intentDetection",
                    NodeCauseCode.NODE_CONFIG_INVALID,
                    "intent detection llm init error: model wiring is required",
                    IntentDetectionStatusCode.WORKFLOW_INTENT_DETECTION_LLM_INIT_ERROR.code());
        }
        IntentDetectionLlmDetector detector =
                new IntentDetectionLlmDetector(nodeId, intentConfig, invoker, modelMap);

        String chatHistory = str(currentInputs.get("chat_history"));
        String categoryInfo = str(currentInputs.get("category_info"));
        String input = str(currentInputs.get(INPUT));
        String example = str(currentInputs.get("example_content"));
        if (example.isBlank()) {
            example = String.join("\n\n", intentConfig.exampleContent());
        }

        return detector.invokeLlm(
                new IntentDetectionLlmDetector.IntentPromptInputs(input, chatHistory, categoryInfo, example),
                memConf,
                session);
    }

    private IntentDetectionLlmDetector.ModelInvoker resolveInvoker() {
        return resolveInvokerOpt().orElse(null);
    }

    private Optional<IntentDetectionLlmDetector.ModelInvoker> resolveInvokerOpt() {
        if (testInvoker != null) {
        return Optional.ofNullable(testInvoker);
    }
        return Optional.empty();
    }

    // --------------------------------------------------------------------------
    // Global intents (Python add_global_intents / _handle_global_intent)
    // --------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private String addGlobalIntents(List<?> globalIntents, Map<String, Object> globalIntentMap) {
        String categoryInfo = intentConfig.categoryInfo();
        if (globalIntents == null || globalIntents.isEmpty()) {
            return categoryInfo;
        }

        List<String> categoryInfoList = new ArrayList<>();
        if (!categoryInfo.isBlank()) {
            for (String line : categoryInfo.split("\n")) {
                if (!line.isBlank()) {
                    categoryInfoList.add(line);
                }
            }
        }

        int otherIndex = findOtherCategoryIndex(categoryInfoList);
        boolean otherInLocalDetection = otherIndex > -1;

        if (intentConfig.overridable() && otherInLocalDetection) {
            overrideOtherCategory(globalIntents, categoryInfoList, otherIndex, globalIntentMap);
        }

        int curIndex = categoryInfo.contains("分类0")
                ? categoryInfoList.size() - 1
                : categoryInfoList.size();

        for (Object item : globalIntents) {
            Map<String, Object> intent = asIntentMap(item);
            String name = str(intent.get("name"));
            String desc = str(intent.get("description"));
            if (desc.isBlank() || (!name.isBlank() && categoryInfo.contains(name))) {
                continue;
            }
            String categoryName = "分类" + (curIndex + 1);
            categoryInfoList.add(categoryName + ": " + desc);
            curIndex++;
            globalIntentMap.put(categoryName, intent);
        }

        return String.join("\n", categoryInfoList);
    }

    private int findOtherCategoryIndex(List<String> categoryInfoList) {
        for (int i = 0; i < categoryInfoList.size(); i++) {
            if (categoryInfoList.get(i).contains("其他")) {
                return i;
            }
        }
        return -1;
    }

    @SuppressWarnings("unchecked")
    private void overrideOtherCategory(
            List<?> globalIntents, List<String> categoryInfoList, int otherIndex,
            Map<String, Object> globalIntentMap) {
        for (Object item : globalIntents) {
            Map<String, Object> intent = asIntentMap(item);
            String name = str(intent.get("name"));
            if (name.contains("其他")) {
                String desc = str(intent.get("description"));
                if (!desc.isBlank()) {
                    String categoryName = "分类" + otherIndex;
                    categoryInfoList.set(otherIndex, categoryName + ": " + desc);
                    globalIntentMap.put(categoryName, intent);
                }
                break;
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> handleDetectionResult(
            String llmOutput, Map<String, Object> globalIntentMap, NodeSessionApi session) {
        String[] parsed = IntentDetectionLlmDetector.postProcess(intentConfig, llmOutput);
        String intentClass = parsed[0];
        String reason = parsed[1];

        if (globalIntentMap.containsKey(intentClass)) {
            return handleGlobalIntent(intentClass, reason, globalIntentMap.get(intentClass), session);
        }
        if ("分类0".equals(intentClass)
                && intentConfig.overridable()
                && !globalIntentMap.isEmpty()) {
            return handleGlobalOtherIntent(session);
        }

        if (!intentConfig.categoryList().contains(intentClass)) {
            Map<String, Object> idName = intentIdName(intentConfig.defaultClass());
            return output(
                    intentConfig.defaultClass(),
                    String.format(
                            IntentDetectionLlmDetector.VALIDATION_FAIL_REASON,
                            intentClass,
                            intentConfig.categoryList()),
                    idName.get("classificationId"),
                    str(idName.get("name")));
        }

        nodeState.setStatus(IntentDetectionState.ExecutionStatus.END);
        Map<String, Object> idName = intentIdName(intentClass);
        return output(intentClass, reason, idName.get("classificationId"), str(idName.get("name")));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> handleGlobalIntent(
            String intentClass, String reason, Object matchedIntent, NodeSessionApi session) {
        // Python: dict(intent_id=matched_intent.intent_id, reason=reason) — no extra fields
        Map<String, Object> intent = new LinkedHashMap<>();
        if (matchedIntent instanceof Map<?, ?> m) {
            Object id = m.get("intent_id");
            if (id == null) {
                id = m.get("intentId");
            }
            intent.put("intent_id", id == null ? "" : String.valueOf(id));
        } else {
            intent.put("intent_id", String.valueOf(matchedIntent));
        }
        intent.put("reason", reason);
        nodeState.setStatus(IntentDetectionState.ExecutionStatus.USER_INTERACT);
        if (session == null) {
            return Map.of("type", "GLOBAL_INTENT", "intent", intent);
        }
        return session.interact(Map.of("type", "GLOBAL_INTENT", "intent", intent));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> handleGlobalOtherIntent(NodeSessionApi session) {
        Map<String, Object> intent = Map.of("intent_id", "0", "reason", "其他");
        nodeState.setStatus(IntentDetectionState.ExecutionStatus.USER_INTERACT);
        if (session == null) {
            return Map.of("type", "GLOBAL_INTENT", "intent", intent);
        }
        return session.interact(Map.of("type", "GLOBAL_INTENT", "intent", intent));
    }

    // --------------------------------------------------------------------------
    // Input preparation (Python _prepare_detection_inputs / _get_chat_history)
    // --------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private Map<String, Object> prepareDetectionInputs(
            Map<String, Object> inputs,
            List<Map<String, Object>> chatHistory,
            NodeSessionApi session,
            Map<String, Object> globalIntentMap) {
        Map<String, Object> currentInputs = new LinkedHashMap<>();

        String categoryInfo = intentConfig.categoryInfo();
        Object globalIntents = getWorkflowParam(session, WORKFLOW_GLOBAL_INTENTS);
        if (globalIntents instanceof List<?> list) {
            categoryInfo = addGlobalIntents(list, globalIntentMap);
        }

        currentInputs.put("user_prompt", intentConfig.userPrompt());
        currentInputs.put("category_info", categoryInfo);
        currentInputs.put("default_class", intentConfig.defaultClass());
        currentInputs.put("enable_history", intentConfig.enableHistory());
        currentInputs.put("enable_input", intentConfig.enableInput());
        currentInputs.put("example_content", String.join("\n\n", intentConfig.exampleContent()));
        currentInputs.put("chat_history_max_turn", intentConfig.chatHistoryMaxTurn());

        if (!intentConfig.enableHistory() && !intentConfig.enableInput()) {
            throw new IllegalArgumentException(
                    "AT LEAST ONE OF INTENT_DETECTION'S ENABLE_HISTORY AND ENABLE_INPUT SHOULD ENABLE.");
        }

        if (intentConfig.enableHistory()) {
            currentInputs.put("chat_history", IntentDetectionLlmDetector.formatChatHistory(
                    chatHistory, intentConfig.chatHistoryMaxTurn()));
        }

        if (intentConfig.enableInput()) {
            currentInputs.put(INPUT, inputs == null ? null : inputs.get(INPUT));
        }

        currentInputs.put("global_intent_map", globalIntentMap);
        return currentInputs;
    }

    private List<Map<String, Object>> getChatHistory(ModelContext context, NodeSessionApi session) {
        List<Map<String, Object>> messages = new ArrayList<>();

        if (intentConfig.enableHistory() && context != null) {
            try {
                for (BaseMessage msg : context.getMessages()) {
                    messages.add(MessageHistorySupport.toHistoryTurn(msg));
                }
                        } catch (IllegalStateException | ClassCastException
                    | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
                // Python logs and continues
            }
        }

        if (messages.isEmpty() && session != null) {
            loadSessionChatHistory(session, messages);
        }
        return messages;
    }

    private void loadSessionChatHistory(NodeSessionApi session, List<Map<String, Object>> messages) {
        try {
            Object raw = session.getGlobalState(WORKFLOW_CHAT_HISTORY);
            if (!(raw instanceof List<?> list)) {
                return;
            }
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, Object> turn = new LinkedHashMap<>();
                    turn.put("role", str(m.get("role")));
                    turn.put("content", str(m.get("content")));
                    turn.put("enable_history", true);
                    messages.add(turn);
                }
            }
                } catch (IllegalStateException | ClassCastException
                    | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock session
        }
    }

    // --------------------------------------------------------------------------
    // Helpers
    // --------------------------------------------------------------------------

    private Map<String, Object> intentIdName(String intentClass) {
        Map<String, Object> intentRes = new LinkedHashMap<>();
        intentRes.put("classificationId", intentConfig.defaultClass());
        intentRes.put("name", IntentDetectionConfig.DEFAULT_CLASS_NAME);

        for (int i = 0; i < intentConfig.categoryList().size(); i++) {
            if (intentConfig.categoryList().get(i).equals(intentClass)) {
                int idx = IntentDetectionLlmDetector.classificationIndex(intentClass);
                intentRes.put("classificationId", idx);
                if (i < intentConfig.categoryNameList().size()) {
                    intentRes.put("name", intentConfig.categoryNameList().get(i));
                }
                break;
            }
        }
        return intentRes;
    }

    private static Map<String, Object> output(Object result, String reason, Object classificationId, String name) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("result", result);
        out.put("reason", reason == null ? "" : reason);
        out.put("classificationId", classificationId);
        out.put("name", name == null ? "" : name);
        return out;
    }

    private void raiseInputError(String errorMsg) {
        throw new NodeExecutionException(
                nodeId,
                "jiuwen.intentDetection",
                NodeCauseCode.NODE_INVOKE_FAILED,
                "intent detection user input error, reason: " + errorMsg,
                IntentDetectionStatusCode.WORKFLOW_INTENT_DETECTION_USER_INPUT_ERROR.code());
    }

    private void tracePerformance(NodeSessionApi session, long durationMs) {
        if (session == null) {
        return;
    }
        try {
            session.trace(Map.of("performance_metric", Map.of("intent llm cost", durationMs)));
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock session
        }
    }

    private static Object getWorkflowParam(NodeSessionApi session, String key) {
        return getWorkflowParamOpt(session, key).orElse(null);
    }

    private static Optional<Object> getWorkflowParamOpt(NodeSessionApi session, String key) {
        if (session == null) {
        return Optional.empty();
    }
        try {
            Object value = session.getGlobalState(key);
            if (value != null) {
                return Optional.ofNullable(value);
            }
                } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // mock session
        }
        return Optional.empty();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asIntentMap(Object item) {
        if (item instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return Map.of("name", String.valueOf(item));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object raw) {
        if (!(raw instanceof Map<?, ?> m)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
