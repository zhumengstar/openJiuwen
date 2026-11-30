/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.planner;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.studio.dsl.controller.common.ControllerExecutionException;
import com.openjiuwen.studio.dsl.controller.common.ControllerReasonCode;
import com.openjiuwen.studio.dsl.controller.common.HandlerType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowConstants;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.GlobalIntentConfig;
import com.openjiuwen.studio.dsl.controller.config.AgentMetadata;
import com.openjiuwen.studio.dsl.controller.config.IntentIdentificationConfig;
import com.openjiuwen.studio.dsl.controller.config.IntentIdentificationMethod;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.handler.WorkflowHandler;
import com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Intent detection module of the controller planner, mirroring the Python
 * {@code jiuwen/controller/task_planner/planning_modules/intention_detect_module.py:IntentionDetectModule}.
 *
 * <p>Builds the category mapping tables from the controller config
 * ({@code category_N → global intent name / child agent id / workflow name}, exactly like the
 * oracle's {@code _build_intent_mappings_and_list}) and classifies the latest user query with an
 * LLM ({@link IntentDetectionLlmDetector.ModelInvoker}). The LLM prompt is hardcoded in Chinese,
 * matching the Python {@code intent_detection_template}; the oracle's {@code 分类N} parsing is
 * kept verbatim (regex {@code 分类(\d+)} + bare-number prefixing).</p>
 *
 * <p>v1 deviations (javadoc at each site): multi-layer detection off, memory lookups return
 * empty, PE-agent routing returns {@code null} — interfaces retained.</p>
 *
 * @since 0.1.1
 */
public class IntentionDetectModule {
    /**
     * Python {@code DEFAULT_INTENT} — "意图不明".
     */
    public static final String DEFAULT_INTENT = "意图不明";

    /**
     * Python default intent-detection template ({@code jiuwen/prompt/template/default/
     * ei_intent_detection.pr}, system block). The reference controller renders this file via
     * {@code TemplateManager}; the mock-recorded dryrun corpus was captured from it, so the
     * Java prompt must stay byte-identical (dryrun case66/100 L2 selection).
     */
    private static final String DEFAULT_SYSTEM_PROMPT =
            "你是一个意图分类助手，擅长判断用户的输入属于哪个分类。"
            + "当用户输入没有明确意图或者你无法判断用户输入意图时请选择 {default_class}。"
            + "\n以下是给定的意图分类列表：\n{category_info}"
            + "\n{example_content}"
            + "\n请根据上述要求判断用户输入意图分类，输出要求如下："
            + "\n直接以JSON格式输出分类ID，不进行任何解释。JSON格式如下："
            + "\n {\"result\": int}";

    /**
     * User block of the same template: the agent's {@code sysPromptTemplate} followed by the
     * chat history and the current input.
     */
    private static final String DEFAULT_USER_PROMPT =
            "{user_prompt}"
            + "\n用户与助手的对话历史：\n{chat_history}"
            + "\n当前输入：\n{input}";
    private static final Pattern CLASS_N = Pattern.compile("分类(\\d+)");

    /** 恢复轮结构化输入判据（JSON 解析）。 */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** oracle IntentionDetectConstants.ROLE_MAP(controller/common/constants.py:54)。 */
    private static final Map<String, String> ROLE_MAP = Map.of("user", "用户", "assistant", "助手", "system", "系统");

    /** oracle _get_config_info 固定的 intent_config.chat_history_max_turn(intention_detect_module.py:89)。 */
    private static final int INTENT_CHAT_HISTORY_MAX_TURN = 10;

    private final ControllerConfig planConfig;
    private final ContextManager contextManager;
    private final IntentDetectionLlmDetector.ModelInvoker llm;
    private final ControllerWorkflowExecutor workflowExecutor;

    private final Map<String, String> category2IntentFunctionMap = new LinkedHashMap<>();
    private final Map<String, String> intentFunction2CategoryMap = new LinkedHashMap<>();
    private final Map<String, String> category2GlobalIntentMap = new LinkedHashMap<>();
    private final Map<String, String> globalIntent2CategoryMap = new LinkedHashMap<>();
    private final Map<String, String> intentIdToFunctionMap = new LinkedHashMap<>();
    private final Map<String, String> category2AgentNameMap = new LinkedHashMap<>();
    private final Map<String, String> agentName2CategoryMap = new LinkedHashMap<>();
    private final Map<String, String> category2ChildIdMap = new LinkedHashMap<>();
    private final Map<String, String> intentIdToChildCategoryMap = new LinkedHashMap<>();

    /**
     * Python {@code IntentionDetectModule(plan_config, llm, context_manager)} parity — the
     * workflow executor carries the Python side {@code workflow_handler} dependency for the
     * coarse-grained WORKFLOW method ({@code _get_workflow_handler}).
     *
     * @param planConfig controller config
     * @param llm LLM invoker, may be null (intent detection then fails at classify time)
     * @param contextManager context manager
     * @param workflowExecutor workflow executor for the intent workflow, may be null
     *        (coarse-grained WORKFLOW method then yields empty output → LLM fallback)
     * @since 0.1.1
     */
    public IntentionDetectModule(ControllerConfig planConfig,
            IntentDetectionLlmDetector.ModelInvoker llm, ContextManager contextManager,
            ControllerWorkflowExecutor workflowExecutor) {
        this.planConfig = planConfig;
        this.llm = llm;
        this.contextManager = contextManager;
        this.workflowExecutor = workflowExecutor;
    }

    /**
     * Python {@code invoke} parity — resolves the intent function for the latest user input and
     * records it as the latest intent (skipping the invalid sentinel values).
     *
     * <p>Sequence: specified intent ({@code LATEST} → history/latest_intent; else name/description
     * match) → coarse-grained identification when {@code intent_identification} is configured
     * (WORKFLOW / API method, invalid result falls back to the fine-grained LLM) → LLM
     * classification. Multi-layer detection and PE routing are off in v1 (deviation #4).</p>
     *
     * @param activeWorkflows active workflow ids, may be null/empty (falls back to all GENERAL)
     * @param taskId task id
     * @param globalOnly only global intents participate
     * @param latestIntent intent of the tail pending (interrupt) task — reused as the detected
     *        intent when no intent was specified, the Java equivalent of Python's
     *        {@code inputs.intent=LATEST} resume contract
     * @return intent function (workflow name / global intent name / category)
     * @throws ControllerExecutionException when neither an intent identification config nor an
     *         LLM is available (WORKFLOW_INTENT_DETECTION_OUTPUT_ERROR)
     * @since 0.1.1
     */
    public String invoke(List<String> activeWorkflows, String taskId, boolean globalOnly, String latestIntent) {
        String intentFunction = null;

        Object specified = contextManager.getGlobalVariables(WorkflowConstants.INTENT, null);
        String specifiedIntent = specified == null ? null : String.valueOf(specified);
        if ("LATEST".equals(specifiedIntent)) {
            intentFunction = handleLatestIntent().orElse(null);
            if (latestIntent != null) {
                intentFunction = latestIntent;
            }
        } else if (specifiedIntent != null) {
            intentFunction = handleSpecifiedIntent(specifiedIntent, activeWorkflows).orElse(null);
        } else {
            // 恢复轮语义（Java 侧等价实现）：Python 平台在恢复轮带 inputs.intent=LATEST
            // （workflow_req_params.intent → INTENT 全局变量 → 上面的 LATEST 分支，再以
            // task_queue.get_latest_intent() 覆盖）；Java 的 A2A/serve 适配没有该参数通道。
            // 这里以"结构化输入"作为恢复轮判据：JSON 对象/数组是业务工作流的表单回填
            // （questioner 回复），沿用 pending 工作流的意图；自然语言输入仍走正常识别，
            // 允许用户切换业务（与 oracle 不带 LATEST 的行为一致）。
            // A2A/群组恢复轮由 ResumingGroupHandlerAdapter 注入 workflow_req_params.intent=
            // LATEST（含自然语言 questioner 回复），走上面的 LATEST 分支。
            intentFunction = isStructuredResumeInput() ? latestIntent : null;
        }

        if (intentFunction == null) {
            if (planConfig != null && planConfig.getIntentIdentification() != null) {
                // oracle invoke: intent_identification 非空 → 粗粒度识别(:401-411)
                intentFunction = detectIntentWithCoarseGrainedMethod(activeWorkflows, globalOnly);
            } else if (llm != null) {
                intentFunction = detectIntentWithLlm(activeWorkflows, globalOnly);
            } else {
                throw new ControllerExecutionException(ControllerReasonCode.WORKFLOW_INTENT_DETECTION_OUTPUT_ERROR,
                        ControllerReasonCode.WORKFLOW_INTENT_DETECTION_OUTPUT_ERROR.errmsg()
                                .replace("{error_msg}", "Intention detection workflow and LLM not configured"));
            }
        }

        if (!isInvalidIntent(intentFunction)) {
            contextManager.setLatestIntent(intentFunction);
        }
        return intentFunction;
    }

    /**
     * Java 侧"恢复轮"判据（Python {@code inputs.intent=LATEST} 的等价推断）：最新用户输入是
     * JSON 对象/数组 —— 业务工作流的表单回填（questioner 回复），不是新的自然语言意图。
     *
     * @return true when the latest user input is a JSON object/array
     * @since 2026-10-27
     */
    private boolean isStructuredResumeInput() {
        Optional<Map<String, Object>> latest = contextManager.getLatestUserMessage();
        if (latest.isEmpty()) {
            return false;
        }
        Object content = latest.get().get("content");
        if (content == null) {
            return false;
        }
        String text = String.valueOf(content).trim();
        boolean shaped = (text.startsWith("{") && text.endsWith("}"))
                || (text.startsWith("[") && text.endsWith("]"));
        if (!shaped) {
            return false;
        }
        try {
            MAPPER.readTree(text);
            return true;
        } catch (JsonProcessingException e) {
            return false;
        }
    }

    /**
     * Python {@code _handle_latest_intent} parity — reuse the previous user message's intent
     * from history; invalid sentinels fall back to empty.
     *
     * @return previous intent or empty
     * @since 0.1.1
     */
    public Optional<String> handleLatestIntent() {
        String historyIntent = contextManager.getSecondLatestUserIntent().orElse(null);
        if (historyIntent != null && !isInvalidIntent(historyIntent)) {
            return Optional.of(historyIntent);
        }
        return Optional.empty();
    }

    private static boolean isInvalidIntent(String intent) {
        return intent == null || "分类1".equals(intent) || "分类0".equals(intent) || DEFAULT_INTENT.equals(intent);
    }

    /**
     * Python {@code _handle_specified_intent} parity — unique name/description match wins,
     * ambiguous or missing matches clear the specified intent and return empty.
     *
     * @param specifiedIntent specified intent
     * @param activeWorkflows active workflow ids
     * @return matched route key (workflow name / global intent / child category) or empty
     * @since 0.1.1
     */
    public Optional<String> handleSpecifiedIntent(String specifiedIntent, List<String> activeWorkflows) {
        List<Map<String, Object>> intents = buildIntentMappingsAndList(activeWorkflows, false);
        List<Map<String, Object>> matchedIntents = new ArrayList<>();
        for (Map<String, Object> intent : intents) {
            Object name = intent.get("name");
            Object description = intent.get("description");
            // oracle: specified_intent == name or specified_intent in description
            // (Python `in` 为子串测试 ⇒ 描述包含 specifiedIntent;不含反向包含)
            if (specifiedIntent.equals(String.valueOf(name))
                    || (description != null && String.valueOf(description).contains(specifiedIntent))) {
                matchedIntents.add(intent);
            }
        }

        if (matchedIntents.size() == 1) {
            Map<String, Object> matched = matchedIntents.get(0);
            return Optional.ofNullable(resolveRouteKey(String.valueOf(matched.get("id"))));
        }
        if (matchedIntents.size() > 1) {
            contextManager.setGlobalVariables(WorkflowConstants.INTENT, null);
            return Optional.empty();
        }
        contextManager.setGlobalVariables(WorkflowConstants.INTENT, null);
        return Optional.empty();
    }

    /**
     * Python {@code _resolve_route_key} parity — AGENT intents map to the unique category,
     * workflow/global intents keep their name.
     *
     * @param intentId intent id
     * @return route key or {@code null}
     * @since 0.1.1
     */
    public String resolveRouteKey(String intentId) {
        if (intentIdToChildCategoryMap.containsKey(intentId)) {
            return intentIdToChildCategoryMap.get(intentId);
        }
        return intentIdToFunctionMap.get(intentId);
    }

    /**
     * Python {@code _detect_intent_with_llm} parity — builds the prompt from category info,
     * chat history and the latest user content, invokes the LLM and post-processes the
     * {@code 分类N} output.
     *
     * @param activeWorkflows active workflow ids
     * @param globalOnly only global intents participate
     * @return detected intent function
     * @since 0.1.1
     */
    public String detectIntentWithLlm(List<String> activeWorkflows, boolean globalOnly) {
        // W12: planConfig 可为 null（ControllerAgent(null, executor, llm) 场景）—
        // buildIntentMappingsAndList 已有守卫，这里同样不允许直接解引用
        List<Map<String, Object>> chatHistory =
                contextManager.getLatestKChatHistory(planConfig == null ? 0 : planConfig.getChatHistoryMaxTurn());
        String categoryInfo = getFunctionCategoryInfo(activeWorkflows, globalOnly);
        String query = contextManager.getLatestUserContent();

        Map<String, String> templateInput = new LinkedHashMap<>();
        templateInput.put("user_prompt", planConfig == null ? null : planConfig.getUserPrompt());
        templateInput.put("category_info", categoryInfo);
        templateInput.put("chat_history", formatChatHistory(chatHistory));
        templateInput.put("input", query);
        templateInput.put("example_content", "");
        templateInput.put("default_class", defaultClass());

        List<BaseMessage> messages = new ArrayList<>();
        messages.add(new SystemMessage(replacePlaceholders(DEFAULT_SYSTEM_PROMPT, templateInput)));
        messages.add(new UserMessage(replacePlaceholders(DEFAULT_USER_PROMPT, templateInput)));

        String llmOutput = llm.invoke(messages);
        String intentClass = intentDetectionPostProcess(llmOutput);
        String intentFunction = intentClass;

        // Python parity: map 分类N back to the global intent name / workflow name, or keep the
        // category for child agents (unique per child, so same-name children stay distinct).
        String globalIntent = category2GlobalIntentMap.get(intentClass);
        if (globalIntent != null) {
            intentFunction = globalIntent;
        } else {
            String workflowIntent = category2IntentFunctionMap.get(intentClass);
            if (workflowIntent != null) {
                intentFunction = workflowIntent;
            } else if (category2ChildIdMap.containsKey(intentClass)) {
                intentFunction = intentClass;
            } else {
                intentFunction = intentClass;
            }
        }
        return intentFunction;
    }

    /**
     * Python {@code intent_detection_post_process} parity — parses {@code {"class": ...}} out of
     * the LLM output, prefixes bare numbers with {@code 分类}, falls back to the default class.
     *
     * @param result LLM output
     * @return normalized {@code 分类N} class
     * @since 0.1.1
     */
    public String intentDetectionPostProcess(String result) {
        String raw = result == null ? "" : result.trim();
        Map<String, Object> parsed = parseJsonObject(raw);
        Object cls = parsed.get("class");
        if (cls == null) {
            cls = parsed.get("result");
        }
        if (cls == null || String.valueOf(cls).isBlank()) {
            return defaultClass();
        }
        String intentClass = String.valueOf(cls).replace("\n", "")
                .replace(" ", "").replace("'", "").replace("\"", "");
        Matcher matcher = CLASS_N.matcher(intentClass);
        if (matcher.find()) {
            return intentClass;
        }
        if (intentClass.matches("\\d+")) {
            return "分类" + intentClass;
        }
        if (!intentClass.contains("分类")) {
            return defaultClass();
        }
        return intentClass;
    }

    /**
     * Python {@code _get_config_info} parity — default class is {@code 分类1} unless the
     * category list contains {@code 分类0}. The controller module does not build a category list
     * config, so the default is always {@code 分类1} here.
     *
     * @return default class
     * @since 0.1.1
     */
    private String defaultClass() {
        return "分类1";
    }

    private String formatChatHistory(List<Map<String, Object>> chatHistory) {
        if (chatHistory == null || chatHistory.isEmpty()) {
            return "";
        }
        // oracle create_intention_detect_llm_input: chat_history[-intent_config.chat_history_max_turn:]
        int from = Math.max(0, chatHistory.size() - INTENT_CHAT_HISTORY_MAX_TURN);
        List<String> lines = new ArrayList<>();
        for (int i = from; i < chatHistory.size(); i++) {
            Map<String, Object> turn = chatHistory.get(i);
            String role = ROLE_MAP.getOrDefault(String.valueOf(turn.get("role")), "助手");
            lines.add(role + "：" + turn.get("content"));
        }
        return String.join("\n", lines);
    }

    /**
     * Python {@code get_function_category_info} parity — the {@code 分类N: 描述} lines fed to the
     * LLM, built from the mapping tables; empty lists fall back to {@code 分类1: 闲聊}
     * (oracle {@code get_function_category_info}).
     *
     * @param activeWorkflows active workflow ids
     * @param globalOnly only global intents participate
     * @return category info text
     * @since 0.1.1
     */
    public String getFunctionCategoryInfo(List<String> activeWorkflows, boolean globalOnly) {
        // oracle get_function_category_info: f"分类{id}: {description}";空列表回落 "分类1: 闲聊"
        List<Map<String, Object>> intents = buildIntentMappingsAndList(activeWorkflows, globalOnly);
        if (intents.isEmpty()) {
            return "分类1: 闲聊";
        }
        List<String> lines = new ArrayList<>();
        for (Map<String, Object> intent : intents) {
            lines.add("分类" + intent.get("id") + ": " + intent.get("description"));
        }
        return String.join("\n", lines);
    }

    /**
     * Python {@code _build_intent_mappings_and_list} parity — resets and rebuilds the mapping
     * tables from global intents / workflows / child agents, returning the intent list.
     *
     * @param activeWorkflows active workflow ids, may be null/empty
     * @param globalOnly only global intents participate
     * @return intent list maps
     * @since 0.1.1
     */
    public List<Map<String, Object>> buildIntentMappingsAndList(List<String> activeWorkflows, boolean globalOnly) {
        category2IntentFunctionMap.clear();
        intentFunction2CategoryMap.clear();
        category2GlobalIntentMap.clear();
        globalIntent2CategoryMap.clear();
        intentIdToFunctionMap.clear();
        category2AgentNameMap.clear();
        agentName2CategoryMap.clear();
        category2ChildIdMap.clear();
        intentIdToChildCategoryMap.clear();

        List<Map<String, Object>> intents = new ArrayList<>();
        intents.add(intentEntry("1", DEFAULT_INTENT, DEFAULT_INTENT));
        intentIdToFunctionMap.put("1", DEFAULT_INTENT);

        int categoryIndex = 2;
        if (planConfig != null && planConfig.getGlobalIntents() != null
                && !planConfig.getGlobalIntents().isEmpty()) {
            categoryIndex = processGlobalIntents(intents, categoryIndex);
        }
        if (!globalOnly) {
            categoryIndex = processWorkflows(intents, categoryIndex, activeWorkflows);
            if (planConfig != null && planConfig.getChildAgentsMetadata() != null
                    && !planConfig.getChildAgentsMetadata().isEmpty()) {
                processChildAgents(intents, categoryIndex);
            }
        }
        return intents;
    }

    private int processGlobalIntents(List<Map<String, Object>> intents, int categoryIndex) {
        int nextIndex = categoryIndex;
        for (GlobalIntentConfig globalIntent : planConfig.getGlobalIntents()) {
            if (globalIntent.getDescription() == null || globalIntent.getName() == null) {
                continue;
            }
            if ("其他".equals(globalIntent.getName())) {
                continue;
            }
            Optional<String> categoryValue = resolveGlobalIntentCategoryValue(globalIntent);
            if (categoryValue.isEmpty()) {
                continue;
            }
            String intentId = String.valueOf(nextIndex);
            intents.add(intentEntry(intentId, globalIntent.getName(), categoryValue.get()));
            String categoryId = "分类" + nextIndex;
            category2GlobalIntentMap.put(categoryId, globalIntent.getName());
            globalIntent2CategoryMap.put(globalIntent.getName(), categoryId);
            intentIdToFunctionMap.put(intentId, globalIntent.getName());
            nextIndex++;
        }
        return nextIndex;
    }

    private Optional<String> resolveGlobalIntentCategoryValue(GlobalIntentConfig globalIntent) {
        if (globalIntent.getHandlerType() == HandlerType.WORKFLOW
                && globalIntent.getHandler() instanceof Map<?, ?> handlerMap) {
            Object name = handlerMap.get("name");
            String workflowConfigName = name == null ? null : String.valueOf(name);
            Optional<WorkflowContext> workflowContext =
                    contextManager.getWorkflowContextByConfigName(workflowConfigName);
            if (workflowContext.isEmpty()) {
                return Optional.empty();
            }
            return Optional.ofNullable(workflowContext.get().getDescription());
        }
        return Optional.ofNullable(globalIntent.getDescription());
    }

    private int processWorkflows(List<Map<String, Object>> intents, int categoryIndex,
            List<String> activeWorkflows) {
        List<WorkflowContext> workflowsToProcess = new ArrayList<>();
        if (activeWorkflows != null && !activeWorkflows.isEmpty()) {
            for (String workflowId : activeWorkflows) {
                WorkflowContext workflowContext =
                        contextManager.getWorkflowContextById(workflowId, WorkflowType.GENERAL);
                if (workflowContext != null) {
                    workflowsToProcess.add(workflowContext);
                }
            }
        } else {
            workflowsToProcess = contextManager.getNormalWorkflowContexts();
        }

        int nextIndex = categoryIndex;
        for (WorkflowContext workflowContext : workflowsToProcess) {
            String workflowDescription = workflowContext.getDescription();
            String workflowName = workflowContext.getWorkflowName();
            String workflowConfigName = workflowContext.getConfigName();
            // Python truthiness: an empty intent_name / intent_description falls back to the
            // workflow config name / description (Studio exports blank intent descriptions).
            boolean hasIntentName = workflowContext.getIntentName() != null
                    && !workflowContext.getIntentName().isBlank();
            boolean hasIntentDescription = workflowContext.getIntentDescription() != null
                    && !workflowContext.getIntentDescription().isBlank();
            String workflowIntentName = hasIntentName
                    ? workflowContext.getIntentName() : workflowConfigName;
            String workflowIntentDescription = hasIntentDescription
                    ? workflowContext.getIntentDescription() : workflowDescription;

            String intentId = String.valueOf(nextIndex);
            intents.add(intentEntry(intentId, workflowIntentName, workflowIntentDescription));
            String categoryId = "分类" + nextIndex;
            category2IntentFunctionMap.put(categoryId, workflowName);
            intentFunction2CategoryMap.put(workflowName, categoryId);
            intentIdToFunctionMap.put(intentId, workflowName);
            nextIndex++;
        }
        return nextIndex;
    }

    private void processChildAgents(List<Map<String, Object>> intents, int categoryIndex) {
        int nextIndex = categoryIndex;
        for (AgentMetadata childAgent : planConfig.getChildAgentsMetadata()) {
            if (childAgent.getDescription() == null || childAgent.getName() == null) {
                continue;
            }
            // Python truthiness: blank intent fields fall back to the agent name / description.
            String agentIntentName = childAgent.getIntentName() != null
                    && !childAgent.getIntentName().isBlank()
                    ? childAgent.getIntentName() : childAgent.getName();
            String agentIntentDescription = childAgent.getIntentDescription() != null
                    && !childAgent.getIntentDescription().isBlank()
                    ? childAgent.getIntentDescription() : childAgent.getDescription();

            String intentId = String.valueOf(nextIndex);
            intents.add(intentEntry(intentId, agentIntentName, agentIntentDescription));
            String categoryId = "分类" + nextIndex;
            category2AgentNameMap.put(categoryId, childAgent.getName());
            agentName2CategoryMap.put(childAgent.getName(), categoryId);
            category2ChildIdMap.put(categoryId, childAgent.getId());
            intentIdToChildCategoryMap.put(intentId, categoryId);
            intentIdToFunctionMap.put(intentId, childAgent.getName());
            nextIndex++;
        }
    }

    private static Map<String, Object> intentEntry(String id, String name, String description) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", id);
        entry.put("name", name);
        entry.put("description", description);
        Map<String, Object> handler = new LinkedHashMap<>();
        handler.put("type", "WORKFLOW");
        entry.put("handler", handler);
        entry.put("enable", true);
        return entry;
    }

    /**
     * category2ChildIdMap (live).
     *
     * @return category → child agent id
     * @since 0.1.1
     */
    public Map<String, String> getCategory2ChildIdMap() {
        return category2ChildIdMap;
    }

    /**
     * globalIntent2CategoryMap (live).
     *
     * @return global intent name → category
     * @since 0.1.1
     */
    public Map<String, String> getGlobalIntent2CategoryMap() {
        return globalIntent2CategoryMap;
    }

    /**
     * intentFunction2CategoryMap (live).
     *
     * @return intent function name → category
     * @since 0.1.1
     */
    public Map<String, String> getIntentFunction2CategoryMap() {
        return intentFunction2CategoryMap;
    }

    private static String replacePlaceholders(String template, Map<String, String> input) {
        String result = template;
        for (Map.Entry<String, String> entry : input.entrySet()) {
            result = result.replace("{" + entry.getKey() + "}",
                    entry.getValue() == null ? "" : entry.getValue());
        }
        return result;
    }

    private static Map<String, Object> parseJsonObject(String raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return result;
        }
        String trimmed = raw.trim();
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return result;
        }
        String inner = trimmed.substring(start + 1, end);
        for (String part : splitTopLevel(inner)) {
            int colon = part.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = stripQuotes(part.substring(0, colon).trim());
            Object value = parseValue(part.substring(colon + 1).trim());
            result.put(key, value);
        }
        return result;
    }

    private static List<String> splitTopLevel(String s) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        StringBuilder current = new StringBuilder();
        boolean inString = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' && (i == 0 || s.charAt(i - 1) != '\\')) {
                inString = !inString;
            }
            if (!inString && (c == '{' || c == '[')) {
                depth++;
            } else if (!inString && (c == '}' || c == ']')) {
                depth--;
            } else if (!inString && c == ',' && depth == 0) {
                parts.add(current.toString());
                current.setLength(0);
                continue;
            } else {
                current.append(c);
                continue;
            }
            current.append(c);
        }
        if (current.length() > 0) {
            parts.add(current.toString());
        }
        return parts;
    }

    private static Object parseValue(String value) {
        String v = value.trim();
        if (v.startsWith("{") && v.endsWith("}")) {
            Map<String, Object> nested = new LinkedHashMap<>();
            for (String part : splitTopLevel(v.substring(1, v.length() - 1))) {
                int colon = part.indexOf(':');
                if (colon > 0) {
                    nested.put(stripQuotes(part.substring(0, colon).trim()),
                            parseValue(part.substring(colon + 1)));
                }
            }
            return nested;
        }
        return stripQuotes(v);
    }

    private static String stripQuotes(String s) {
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    /**
     * Python {@code _detect_intent_with_coarse_grained_method} parity
     * ({@code intention_detect_module.py:641-700}): WORKFLOW → execute the configured intent
     * workflow; API → oracle is {@code pass} (returns null); invalid/empty result falls back to
     * fine-grained LLM over the mapped candidate workflows.
     *
     * @param activeWorkflows active workflow ids
     * @param globalOnly only global intents participate
     * @return detected intent function, may be null (caller treats as not-found)
     * @throws ControllerExecutionException when the coarse result is invalid and no LLM is
     *         configured for the fallback (WORKFLOW_INTENT_DETECTION_OUTPUT_ERROR)
     * @since 0.1.1
     */
    public String detectIntentWithCoarseGrainedMethod(List<String> activeWorkflows, boolean globalOnly) {
        // W12 同源守卫:本方法为 public,planConfig/intentIdentification 可缺省
        // (ControllerAgent(null, executor, llm) 场景),不得直接解引用
        if (planConfig == null || planConfig.getIntentIdentification() == null) {
            throw new IllegalStateException(
                    "planConfig.intent_identification is required for coarse-grained intent detection");
        }
        IntentIdentificationConfig intentConfig = planConfig.getIntentIdentification();
        String intentFunction = null;
        Object candidateIntents = null;
        if (intentConfig.getMethod() == IntentIdentificationMethod.WORKFLOW) {
            IntentWorkflowResult result = detectIntentWithWorkflowMethod(
                    contextManager.getLatestUserContent(), activeWorkflows, globalOnly, intentConfig);
            intentFunction = result.intentFunction();
            candidateIntents = result.candidateIntents();
        } else {
            // 兜底:非 WORKFLOW 的其余 method 分支——API 为 oracle pass 语义，未知 method 同样不处理，
            // 统一留空交由下方细粒度识别回落
            if (intentConfig.getMethod() == IntentIdentificationMethod.API) {
                intentFunction = detectIntentWithApiMethod().orElse(null); // oracle: pass → null(:180-183)
            }
        }
        if (needFineGrainedDetection(intentFunction)) {
            if (llm == null) {
                throw new ControllerExecutionException(
                        ControllerReasonCode.WORKFLOW_INTENT_DETECTION_OUTPUT_ERROR,
                        ControllerReasonCode.WORKFLOW_INTENT_DETECTION_OUTPUT_ERROR.errmsg()
                                .replace("{error_msg}", "Intention detect workflow recognition failed"));
            }
            List<Map<String, Object>> filtered = filterValidCandidateIntents(candidateIntents);
            List<String> candidateWorkflows = convertCandidatesToActiveWorkflows(filtered);
            // oracle: 候选转换为空(无候选或全部未命中)时回落全量 active_workflows(:698-713)
            intentFunction = detectIntentWithLlm(
                    candidateWorkflows.isEmpty() ? activeWorkflows : candidateWorkflows, globalOnly);
        }
        return intentFunction;
    }

    /**
     * Python {@code _detect_intent_with_workflow_method} parity
     * ({@code intention_detect_module.py:850-896}): resolve the intent workflow context by
     * config id, prepare the input envelope, stream-execute and parse the output tuple.
     *
     * @param query 最新用户输入内容
     * @param activeWorkflows 活跃 workflow id 列表
     * @param globalOnly 是否仅全局意图参与
     * @param intentConfig 意图识别配置（intent_identification，提供意图工作流 config id）
     * @return 工作流输出解析结果（intent_function + candidate_intents）
     */
    private IntentWorkflowResult detectIntentWithWorkflowMethod(String query, List<String> activeWorkflows,
            boolean globalOnly, IntentIdentificationConfig intentConfig) {
        Optional<WorkflowContext> intentWorkflowContext =
                contextManager.getWorkflowContextByConfigName(intentConfig.getId());
        if (intentWorkflowContext.isEmpty()) {
            // oracle _execute_intent_workflow: ValueError("Intent workflow context not found") → 向上抛
            throw new IllegalStateException(
                    "Intent workflow context not found for id: " + intentConfig.getId());
        }
        Map<String, Object> workflowInput = prepareIntentWorkflowInput(
                query, activeWorkflows, globalOnly, intentWorkflowContext.get());
        String conversationId = String.valueOf(contextManager.getGlobalVariables(
                WorkflowConstants.CONVERSATION_ID, ""));
        WorkflowHandler handler = new WorkflowHandler(contextManager, workflowExecutor);
        Map<String, Object> output = handler.streamExecuteWorkflowForIntentDetection(
                workflowInput, intentWorkflowContext.get(), conversationId);
        return parseWorkflowOutput(output);
    }

    /**
     * Python {@code _prepare_workflow_input} parity ({@code intention_detect_module.py:1043-1075}):
     * prepare_workflow_params + intents/messages into global_variables. Envelope keys follow the
     * Java executor contract ({@code query}/{@code workflow_req_params}, D-18 registered deviation).
     *
     * @param query 最新用户输入内容
     * @param activeWorkflows 活跃 workflow id 列表
     * @param globalOnly 是否仅全局意图参与
     * @param intentWorkflowContext 意图工作流上下文
     * @return 意图工作流入参信封（query + workflow_req_params）
     */
    private Map<String, Object> prepareIntentWorkflowInput(String query, List<String> activeWorkflows,
            boolean globalOnly, WorkflowContext intentWorkflowContext) {
        List<Map<String, Object>> messages = contextManager.getLatestKChatHistory(
                planConfig == null ? 0 : planConfig.getChatHistoryMaxTurn());
        List<Map<String, Object>> intents = buildIntentMappingsAndList(activeWorkflows, globalOnly);
        WorkflowHandler handler = new WorkflowHandler(contextManager, null);
        Map<String, Object> contextReqParams = asMutableMap(contextManager.getGlobalVariables(
                WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, Map.of()));
        Map<String, Object> params = handler.prepareWorkflowParams(contextReqParams, intentWorkflowContext);
        Map<String, Object> globalVariables = asMutableMap(params.get("global_variables"));
        globalVariables.put("intents", intents);
        globalVariables.put("messages", messages);
        params.put("global_variables", globalVariables);
        Map<String, Object> workflowInput = new LinkedHashMap<>();
        workflowInput.put(WorkflowConstants.QUERY, query == null ? "" : query);
        workflowInput.put(WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, params);
        return workflowInput;
    }

    private static Map<String, Object> asMutableMap(Object raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                result.put(String.valueOf(e.getKey()), e.getValue());
            }
        }
        return result;
    }

    /**
     * Python {@code _parse_workflow_output} parity ({@code :1193-1252}): intent_id →
     * {@link #resolveRouteKey(String)}; empty output → (null, null).
     *
     * @param workflowOutput 意图工作流输出（intent_id / candidate_intents）
     * @return 路由键与候选意图元组；输出为空时返回 (null, null)
     */
    private IntentWorkflowResult parseWorkflowOutput(Map<String, Object> workflowOutput) {
        if (workflowOutput == null || workflowOutput.isEmpty()) {
            return new IntentWorkflowResult(null, null);
        }
        Object intentId = workflowOutput.get("intent_id");
        Object candidateIntents = workflowOutput.get("candidate_intents");
        String intentFunction = null;
        if (intentId != null) {
            intentFunction = resolveRouteKey(String.valueOf(intentId));
        }
        return new IntentWorkflowResult(intentFunction, candidateIntents);
    }

    /** (intent_function, candidate_intents) — oracle tuple return. */
    private record IntentWorkflowResult(String intentFunction, Object candidateIntents) {
    }

    /**
     * Python {@code _need_fine_grained_detection} parity: empty/None → true (:191-212).
     *
     * @param intentFunction 粗粒度识别得到的意图函数
     * @return true 表示结果为空/未命中，需要细粒度识别
     */
    private static boolean needFineGrainedDetection(String intentFunction) {
        return intentFunction == null || intentFunction.isEmpty();
    }

    /**
     * Python {@code _detect_intent_with_api_method} parity — oracle is {@code pass} (:180-183).
     *
     * @return 恒为 {@link Optional#empty()}（oracle pass 语义，结果交由细粒度识别回落）
     */
    private static Optional<String> detectIntentWithApiMethod() {
        return Optional.empty();
    }

    /**
     * Python {@code _filter_valid_candidate_intents} parity (:918-968).
     *
     * @param candidateIntents 工作流方法输出中的候选意图（可为 null 或非列表）
     * @return 过滤后的候选（intent_id 命中映射，附带 workflow_name 与 score）
     */
    private List<Map<String, Object>> filterValidCandidateIntents(Object candidateIntents) {
        List<Map<String, Object>> filtered = new ArrayList<>();
        if (!(candidateIntents instanceof List<?> candidates)) {
            return filtered;
        }
        for (Object candidate : candidates) {
            if (!(candidate instanceof Map<?, ?> c) || c.get("intent_id") == null) {
                continue;
            }
            String intentId = String.valueOf(c.get("intent_id"));
            String workflowName = intentIdToFunctionMap.get(intentId);
            if (workflowName == null) {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("intent_id", intentId);
            entry.put("workflow_name", workflowName);
            entry.put("score", c.get("score") == null ? 0 : c.get("score"));
            filtered.add(entry);
        }
        return filtered;
    }

    /**
     * Python {@code _convert_candidates_to_active_workflows} parity (:970-1040).
     *
     * @param filteredCandidates 过滤后的候选意图列表
     * @return 候选工作流命中的 workflow id 列表（未命中工作流上下文的不计入）
     */
    private List<String> convertCandidatesToActiveWorkflows(List<Map<String, Object>> filteredCandidates) {
        List<String> activeWorkflows = new ArrayList<>();
        for (Map<String, Object> candidate : filteredCandidates) {
            String workflowName = String.valueOf(candidate.get("workflow_name"));
            Optional<WorkflowContext> context =
                    contextManager.getWorkflowContextByNameAndType(workflowName);
            if (context.isPresent() && context.get().getWorkflowId() != null) {
                activeWorkflows.add(context.get().getWorkflowId());
            }
        }
        return activeWorkflows;
    }
}
