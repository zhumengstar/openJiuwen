/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.context;

import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.ControllerExecutionException;
import com.openjiuwen.studio.dsl.controller.common.ControllerReasonCode;
import com.openjiuwen.studio.dsl.controller.common.WorkflowConstants;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Context manager of a controller agent, mirroring the Python
 * {@code jiuwen/controller/context_manager/context_manager.py:ContextManager}.
 *
 * <p>The Python port delegates chat history to {@code jiuwen.context.engine.ContextEngine}; this
 * slice has no such engine in agent-core-java, so history is kept in an in-memory message list
 * (Map entries shaped like Python's {@code ConversationMessage} — {@code role}, {@code content},
 * {@code intent}, {@code enable_history}, {@code function_call}, ...). Persistence is the host's
 * concern (FEAT-003 / state snapshots), same as the multiagent slice.</p>
 *
 * @since 0.1.1
 */
public class ContextManager {
    private final Map<String, WorkflowContext> workflowContexts = new LinkedHashMap<>();
    private final List<Map<String, Object>> messages = new ArrayList<>();
    private final ControllerContext controllerContext = new ControllerContext();
    private final GlobalVariableStore globalVariableStore;
    private final ControllerConfig agentConfig;
    private final List<String> latestIntentList = new ArrayList<>();
    private final List<String> globalIntents = new ArrayList<>();
    private final Map<String, Object> paramExtractionContexts = new LinkedHashMap<>();
    private final Map<String, Object> toolResults = new LinkedHashMap<>();
    private String resultMessage;

    /**
     * Python {@code ContextManager(agent_config)} parity — builds workflow contexts from the
     * config's workflows / start / global / end / default / intent workflows.
     *
     * @param agentConfig controller config, may be null
     * @param globalVariableStore global variable store, may be null (fresh in-memory store)
     * @since 0.1.1
     */
    public ContextManager(ControllerConfig agentConfig, GlobalVariableStore globalVariableStore) {
        this.agentConfig = agentConfig;
        this.globalVariableStore = globalVariableStore == null ? new GlobalVariableStore() : globalVariableStore;
        if (agentConfig != null) {
            initializeWorkflowContexts(agentConfig);
        }
    }

    /**
     * ContextManager without an explicit variable store.
     *
     * @param agentConfig controller config, may be null
     * @since 0.1.1
     */
    public ContextManager(ControllerConfig agentConfig) {
        this(agentConfig, null);
    }

    /**
     * Python {@code generate_unique_key} parity — {@code type.name.lower() + "_" + workflow_id}.
     *
     * @param workflowId workflow id
     * @param workflowType workflow type
     * @return unique key
     * @since 0.1.1
     */
    public static String generateUniqueKey(String workflowId, WorkflowType workflowType) {
        return workflowType.name().toLowerCase() + "_" + workflowId;
    }

    /**
     * Python {@code get_workflow_context_by_name_and_type} parity (workflow type defaults to
     * {@link WorkflowType#GENERAL}, mirroring the Python default argument).
     *
     * @param workflowName workflow name
     * @return matching context or empty
     * @since 0.1.1
     */
    public Optional<WorkflowContext> getWorkflowContextByNameAndType(String workflowName) {
        return getWorkflowContextByNameAndType(workflowName, WorkflowType.GENERAL);
    }

    /**
     * Python {@code get_workflow_context_by_name_and_type} parity.
     *
     * @param workflowName workflow name
     * @param workflowType workflow type
     * @return matching context or empty
     * @since 0.1.1
     */
    public Optional<WorkflowContext> getWorkflowContextByNameAndType(String workflowName, WorkflowType workflowType) {
        for (WorkflowContext context : workflowContexts.values()) {
            if (workflowName != null && workflowName.equals(context.getWorkflowName())
                    && workflowType == context.getType()) {
                return Optional.of(context);
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code get_workflow_context_by_config_name} parity.
     *
     * @param configName config name
     * @return matching context or empty
     * @since 0.1.1
     */
    public Optional<WorkflowContext> getWorkflowContextByConfigName(String configName) {
        for (WorkflowContext context : workflowContexts.values()) {
            if (configName != null && configName.equals(context.getConfigName())) {
                return Optional.of(context);
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code get_workflow_context_by_id} parity.
     *
     * @param workflowId workflow id
     * @param workflowType workflow type
     * @return matching context or {@code null}
     * @since 0.1.1
     */
    public WorkflowContext getWorkflowContextById(String workflowId, WorkflowType workflowType) {
        return workflowContexts.get(generateUniqueKey(workflowId, workflowType));
    }

    /**
     * Python {@code get_start_workflow_contexts} parity.
     *
     * @return start workflow context or empty
     * @since 0.1.1
     */
    public Optional<WorkflowContext> getStartWorkflowContexts() {
        for (WorkflowContext ctx : workflowContexts.values()) {
            if (ctx.getType() == WorkflowType.START) {
                return Optional.of(ctx);
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code get_default_workflow_contexts} parity.
     *
     * @return default workflow context or empty
     * @since 0.1.1
     */
    public Optional<WorkflowContext> getDefaultWorkflowContexts() {
        for (WorkflowContext ctx : workflowContexts.values()) {
            if (ctx.getType() == WorkflowType.DEFAULT) {
                return Optional.of(ctx);
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code get_normal_workflow_contexts} parity.
     *
     * @return all GENERAL workflow contexts
     * @since 0.1.1
     */
    public List<WorkflowContext> getNormalWorkflowContexts() {
        List<WorkflowContext> result = new ArrayList<>();
        for (WorkflowContext ctx : workflowContexts.values()) {
            if (ctx.getType() == WorkflowType.GENERAL) {
                result.add(ctx);
            }
        }
        return result;
    }

    /**
     * Python {@code get_end_workflow_contexts} parity.
     *
     * @return end workflow context or empty
     * @since 0.1.1
     */
    public Optional<WorkflowContext> getEndWorkflowContexts() {
        for (WorkflowContext ctx : workflowContexts.values()) {
            if (ctx.getType() == WorkflowType.END) {
                return Optional.of(ctx);
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code get_workflow_status} parity.
     *
     * @param workflowId workflow id
     * @param workflowType workflow type
     * @return workflow status or empty
     * @since 0.1.1
     */
    public Optional<WorkflowStatus> getWorkflowStatus(String workflowId, WorkflowType workflowType) {
        WorkflowContext context = workflowContexts.get(generateUniqueKey(workflowId, workflowType));
        return context == null ? Optional.empty() : Optional.ofNullable(context.getStatus());
    }

    /**
     * Python {@code update_workflow_status} parity — clears the runtime checkpoint unless the
     * status is INTERRUPTED.
     *
     * @param workflowId workflow id
     * @param workflowType workflow type
     * @param status new status
     * @param currentNodeInfo current node info, may be null
     * @since 0.1.1
     */
    public void updateWorkflowStatus(String workflowId, WorkflowType workflowType, WorkflowStatus status,
            NodeExecutionInfo currentNodeInfo) {
        WorkflowContext context = workflowContexts.get(generateUniqueKey(workflowId, workflowType));
        if (context != null) {
            context.setStatus(status);
            if (currentNodeInfo != null) {
                context.setCurrentNodeInfo(currentNodeInfo);
            }
        }
        if (status != WorkflowStatus.INTERRUPTED) {
            setWorkflowState(workflowId, workflowType, null);
        }
    }

    /**
     * Python {@code set_workflow_state} parity.
     *
     * @param workflowId workflow id
     * @param workflowType workflow type
     * @param workflowState workflow runtime checkpoint, may be null
     * @since 0.1.1
     */
    public void setWorkflowState(String workflowId, WorkflowType workflowType, Object workflowState) {
        WorkflowContext context = workflowContexts.get(generateUniqueKey(workflowId, workflowType));
        if (context != null) {
            context.setState(workflowState);
        }
    }

    /**
     * Python {@code get_interrupted_workflow_states} parity — unique key → snapshot map of each
     * INTERRUPTED workflow context.
     *
     * @return interrupted workflow state map
     * @since 0.1.1
     */
    public Map<String, Object> getInterruptedWorkflowStates() {
        Map<String, Object> interruptedStates = new LinkedHashMap<>();
        for (Map.Entry<String, WorkflowContext> entry : workflowContexts.entrySet()) {
            WorkflowContext context = entry.getValue();
            if (context.getStatus() == WorkflowStatus.INTERRUPTED) {
                Map<String, Object> snapshot = new LinkedHashMap<>();
                snapshot.put("state", context.getState());
                snapshot.put("type", context.getType() == null ? null : context.getType().getValue());
                snapshot.put("description", context.getDescription());
                snapshot.put("status", context.getStatus() == null ? null : context.getStatus().getValue());
                snapshot.put("parameters", context.getWorkflowParameters());
                snapshot.put("action_after_completion",
                        context.getActionAfterCompletion() == null
                                ? null : context.getActionAfterCompletion().getValue());
                snapshot.put("workflow_name", context.getWorkflowName());
                snapshot.put("config_name", context.getConfigName());
                snapshot.put("workflow_id", context.getWorkflowId());
                snapshot.put("current_node_info",
                        context.getCurrentNodeInfo() == null ? null : context.getCurrentNodeInfo().toDict());
                interruptedStates.put(entry.getKey(), snapshot);
            }
        }
        return interruptedStates;
    }

    /**
     * Python {@code load_workflow_contexts} parity — restores interrupted workflow contexts from
     * a state snapshot.
     *
     * @param workflowStates interrupted workflow state map (unique key → snapshot)
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public void loadWorkflowContexts(Map<String, Object> workflowStates) {
        if (workflowStates == null || workflowStates.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Object> entry : workflowStates.entrySet()) {
            String uniqueKey = entry.getKey();
            Object rawData = entry.getValue();
            if (!(rawData instanceof Map<?, ?> map)) {
                continue;
            }
            Map<String, Object> workflowData = (Map<String, Object>) map;
            String workflowId = str(workflowData.get("workflow_id")).orElse(null);
            Object workflowState = workflowData.get("state");
            Object typeValue = workflowData.get("type");
            String description = str(workflowData.get("description")).orElse(null);
            Object parameters = workflowData.get("parameters");
            String workflowName = str(workflowData.get("workflow_name")).orElse(null);
            String actionAfterCompletionValue = str(workflowData.get("action_after_completion")).orElse(null);
            String configName = str(workflowData.get("config_name")).orElse(null);

            WorkflowType workflowType = WorkflowType.GENERAL;
            if (typeValue instanceof Number number) {
                workflowType = WorkflowType.fromValue(number.intValue()).orElse(WorkflowType.GENERAL);
            }

            WorkflowContext context = getWorkflowContextById(workflowId, workflowType);
            if (context == null) {
                context = new WorkflowContext(
                        workflowId,
                        workflowName,
                        description,
                        WorkflowStatus.INTERRUPTED,
                        NodeExecutionInfo.fromDict(asMap(workflowData.get("current_node_info"))).orElse(null),
                        null,
                        asMap(parameters),
                        ActionAfterCompletionType.fromString(actionAfterCompletionValue).orElse(null),
                        workflowState,
                        workflowType,
                        configName,
                        null,
                        null);
                workflowContexts.put(uniqueKey, context);
            }
            context.setState(workflowState);
            context.setType(workflowType);
            context.setCurrentNodeInfo(NodeExecutionInfo.fromDict(
                    asMap(workflowData.get("current_node_info"))).orElse(null));
            context.setStatus(WorkflowStatus.INTERRUPTED);
        }
    }

    /**
     * Python {@code add_user_message} parity — append a user message map to history.
     *
     * @param content message content
     * @param intent optional intent
     * @param enableHistory whether the message enters chat history
     * @since 0.1.1
     */
    public void addUserMessage(String content, String intent, boolean enableHistory) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "user");
        msg.put("content", content);
        msg.put("enable_history", enableHistory);
        msg.put("agent_id", agentId());
        if (intent != null) {
            msg.put("intent", intent);
        }
        messages.add(msg);
    }

    /**
     * Python {@code add_assistant_message} parity.
     *
     * @param content message content
     * @param intent optional intent
     * @param functionCall optional function call map
     * @since 0.1.1
     */
    public void addAssistantMessage(String content, String intent, Object functionCall) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "assistant");
        msg.put("content", content);
        msg.put("agent_id", agentId());
        if (intent != null) {
            msg.put("intent", intent);
        }
        if (functionCall != null) {
            msg.put("function_call", functionCall);
        }
        messages.add(msg);
        if (intent != null) {
            setLatestIntent(intent);
        }
    }

    /**
     * Python {@code add_assistant_message_with_multi_function_call} parity.
     *
     * @param content message content
     * @param intentList intent list, may be null
     * @param functionCallList function call list, may be null
     * @since 0.1.1
     */
    public void addAssistantMessageWithMultiFunctionCall(String content, List<String> intentList,
            Object functionCallList) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "assistant");
        msg.put("content", content);
        msg.put("agent_id", agentId());
        if (functionCallList != null) {
            msg.put("function_call", functionCallList);
        }
        messages.add(msg);
        if (intentList != null && !intentList.isEmpty()) {
            setLatestIntentList(intentList);
        }
    }

    /**
     * Python {@code add_function_message} parity — role defaults to {@code "tool"}.
     *
     * @param name tool name
     * @param intent optional intent
     * @param content message content
     * @param toolCallId tool call id
     * @since 0.1.1
     */
    public void addFunctionMessage(String name, String intent, String content, String toolCallId) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "tool");
        msg.put("content", content);
        msg.put("name", name);
        msg.put("tool_call_id", toolCallId);
        msg.put("agent_id", agentId());
        messages.add(msg);
        if (intent != null) {
            setLatestIntent(intent);
        }
    }

    /**
     * Python {@code context_manager.add_*_message} parity: every history message carries
     * {@code agent_id = agent_config.metadata.id} (empty when the config is absent). The
     * multi-agent control loop filters/replaces history per {@code agent_id}, so untagged
     * entries are purged on every turn — the reason cross-turn history disappeared before.
     *
     * @return owning agent id, empty when unknown
     * @since 0.1.3
     */
    private String agentId() {
        if (agentConfig == null || agentConfig.getMetadata() == null
                || agentConfig.getMetadata().getId() == null) {
            return "";
        }
        return agentConfig.getMetadata().getId();
    }

    /**
     * Python {@code get_message_by_intent} parity — all history messages carrying the intent.
     * intent may be a List (user) or String (assistant) — member-match either way
     * (oracle {@code history.py:202}).
     *
     * @param intent intent filter
     * @return formatted message maps
     * @since 0.1.1
     */
    public List<Map<String, Object>> getMessageByIntent(String intent) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> msg : messages) {
            if (matchesIntent(msg.get("intent"), intent)) {
                result.add(new LinkedHashMap<>(msg));
            }
        }
        return result;
    }

    private static boolean matchesIntent(Object msgIntent, String intent) {
        if (msgIntent == null || intent == null) {
            return false;
        }
        // oracle ConversationHistory.get_messages: intent not in (message.intent or []) —
        // user 消息的 intent 恒为 List,assistant 为 String,两侧都要命中
        if (msgIntent instanceof List<?> list) {
            return list.contains(intent);
        }
        return intent.equals(String.valueOf(msgIntent));
    }

    /**
     * Python {@code set_latest_intent} parity.
     *
     * @param intent latest intent
     * @since 0.1.1
     */
    public void setLatestIntent(String intent) {
        if (latestIntentList.isEmpty()) {
            latestIntentList.add(intent);
        } else {
            latestIntentList.set(latestIntentList.size() - 1, intent);
        }
    }

    /**
     * Python {@code set_latest_intent_list} parity.
     *
     * @param intentList intent list
     * @since 0.1.1
     */
    public void setLatestIntentList(List<String> intentList) {
        latestIntentList.clear();
        if (intentList != null) {
            latestIntentList.addAll(intentList);
        }
    }

    /**
     * Python {@code add_global_intent} parity.
     *
     * @param globalIntent global intent name
     * @since 0.1.1
     */
    public void addGlobalIntent(String globalIntent) {
        globalIntents.add(globalIntent);
    }

    /**
     * Python {@code ConversationHistory.has_intent_in_history} parity ({@code history.py:344-356}).
     *
     * @param intent intent name
     * @return whether any history message's intent list contains it
     * @since 0.1.1
     */
    public boolean hasIntentInHistory(String intent) {
        if (intent == null) {
            return false;
        }
        for (Map<String, Object> msg : messages) {
            if (msg.get("intent") instanceof List<?> list && list.contains(intent)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Python {@code get_latest_k_chat_history} parity — last {@code k} <em>turns</em> (user-counted;
     * one turn = a user message plus every reply after it), history-disabled entries dropped, each
     * message normalized to the oracle chat-history dict shape (oracle {@code history.py
     * get_messages_by_turn} + {@code convert_messages_to_chat_history_dict}).
     *
     * @param k max turn count
     * @return chat history maps
     * @since 0.1.1
     */
    public List<Map<String, Object>> getLatestKChatHistory(int k) {
        if (messages.isEmpty() || k <= 0) {
            return new ArrayList<>();
        }
        int startIndex = 0;
        int userCount = 0;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("user".equals(messages.get(i).get("role"))) {
                userCount++;
                if (userCount == k) {
                    startIndex = i;
                    break;
                }
            }
        }
        // 起点恒为 user 消息(或 k 超过 user 总数时的全量),故无需 oracle _msgs_safe_truncat 的孤立 tool 清理
        List<Map<String, Object>> window = userCount < k
                ? new ArrayList<>(messages)
                : new ArrayList<>(messages.subList(startIndex, messages.size()));
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> msg : window) {
            if (historyEnabled(msg)) {
                result.add(toChatHistoryDict(msg));
            }
        }
        return result;
    }

    private static Map<String, Object> toChatHistoryDict(Map<String, Object> msg) {
        // oracle convert_messages_to_chat_history_dict(history.py:46-78)键集
        Map<String, Object> dict = new LinkedHashMap<>();
        dict.put("role", msg.get("role"));
        dict.put("content", msg.get("content"));
        if (msg.get("files") != null) {
            dict.put("files", msg.get("files"));
        }
        // oracle history.py:66 `if msg.agent_id:` — Python truthiness drops both None and "".
        // ContextManager.agentId() returns "" when the controller metadata carries no id, so a
        // plain null check would leak `'agent_id': ''` into the intent-workflow history repr
        // (the prompt then diverges from Python's controller corpus).
        Object agentId = msg.get("agent_id");
        if (agentId != null && !String.valueOf(agentId).isBlank()) {
            dict.put("agent_id", agentId);
        }
        if (msg.get("function_call") != null) {
            dict.put("function_call", msg.get("function_call"));
        }
        if (msg.get("name") != null) {
            dict.put("name", msg.get("name"));
        }
        if (msg.get("tool_call_id") != null) {
            dict.put("tool_call_id", msg.get("tool_call_id"));
        } else {
            // 兜底:无 tool_call_id 时仅 tool 角色补空串,其余角色不写该键
            if ("tool".equals(msg.get("role"))) {
                // oracle history.py:73-78:FUNCTION_ROLE("tool")无 tool_call_id 时补空串
                dict.put("tool_call_id", "");
            }
        }
        return dict;
    }

    private static boolean historyEnabled(Map<String, Object> msg) {
        Object enableHistory = msg.get("enable_history");
        return !Boolean.FALSE.equals(enableHistory)
                && !"false".equalsIgnoreCase(String.valueOf(enableHistory));
    }

    /**
     * Python {@code get_latest_intent} parity — last element of the intent list.
     *
     * @return latest intent or empty
     * @since 0.1.1
     */
    public Optional<String> getLatestIntent() {
        return latestIntentList.isEmpty()
                ? Optional.empty()
                : Optional.of(latestIntentList.get(latestIntentList.size() - 1));
    }

    /**
     * Python {@code get_second_latest_user_intent} parity — the intent of the previous user
     * message (the current user message's intent is set after this is read).
     *
     * @return second-to-latest user intent or empty
     * @since 0.1.1
     */
    public Optional<String> getSecondLatestUserIntent() {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (isSecondUserMessage(i)) {
                return latestIntentOf(messages.get(i));
            }
        }
        return Optional.empty();
    }

    private boolean isSecondUserMessage(int index) {
        int userCount = 0;
        for (int i = index; i >= 0; i--) {
            if ("user".equals(messages.get(i).get("role"))) {
                userCount++;
                if (userCount == 2) {
                    return true;
                }
            }
        }
        return false;
    }

    private Optional<String> latestIntentOf(Map<String, Object> msg) {
        Object intent = msg.get("intent");
        if (intent instanceof List<?> list) {
            return list.isEmpty() ? Optional.empty() : Optional.of(String.valueOf(list.get(list.size() - 1)));
        }
        return intent == null ? Optional.empty() : Optional.of(String.valueOf(intent));
    }

    /**
     * Python {@code set_result_message} parity.
     *
     * @param content result message content
     * @since 0.1.1
     */
    public void setResultMessage(String content) {
        this.resultMessage = content;
    }

    /**
     * Python {@code get_result_message} parity.
     *
     * @return result message content
     * @since 0.1.1
     */
    public String getResultMessage() {
        return resultMessage;
    }

    /**
     * Python {@code get_latest_assistant_message} parity.
     *
     * @return latest assistant message map or empty
     * @since 0.1.1
     */
    public Optional<Map<String, Object>> getLatestAssistantMessage() {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("assistant".equals(messages.get(i).get("role"))) {
                return Optional.of(new LinkedHashMap<>(messages.get(i)));
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code get_latest_user_message} parity — the latest user message, i.e. this turn's
     * query, <em>regardless</em> of its {@code enable_history} flag.
     *
     * <p>{@code enable_history} only controls whether a message enters the subsequent chat history
     * (see {@link #getLatestKChatHistory(int)}); skipping an {@code enable_history=false} current
     * query here would make intent detection miss the query (103104 {@code No valid query}) or
     * reuse the previous turn's query (oracle {@code context_manager.py:457-468}, upstream fix
     * 52b7efcea removing the stale {@code ENABLE_INTENT_WORKFLOW} gate — triage D-14 复核修正).</p>
     *
     * @return latest user message map or empty
     * @since 0.1.1
     */
    public Optional<Map<String, Object>> getLatestUserMessage() {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Map<String, Object> msg = messages.get(i);
            if ("user".equals(msg.get("role"))) {
                return Optional.of(new LinkedHashMap<>(msg));
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code is_first_user_message} parity.
     *
     * @return whether the history has exactly one user message
     * @since 0.1.1
     */
    public boolean isFirstUserMessage() {
        int count = 0;
        for (Map<String, Object> msg : messages) {
            if ("user".equals(msg.get("role"))) {
                count++;
            }
        }
        return count == 1;
    }

    /**
     * Python {@code get_latest_user_content} parity.
     *
     * @return latest user message content
     * @throws ControllerExecutionException when no user message exists (Python raises
     *         CONTROLLER_INTENT_DETECTION_ERROR, 103104)
     * @since 0.1.1
     */
    public String getLatestUserContent() {
        Optional<Map<String, Object>> latest = getLatestUserMessage();
        if (latest.isEmpty()) {
            throw new ControllerExecutionException(ControllerReasonCode.CONTROLLER_INTENT_DETECTION_ERROR,
                    ControllerReasonCode.CONTROLLER_INTENT_DETECTION_ERROR
                            .format("No valid query for this conversation"));
        }
        Object content = latest.get().get("content");
        return content == null ? "" : String.valueOf(content);
    }

    /**
     * Python {@code get_latest_assistant_content} parity.
     *
     * @return latest assistant content or empty
     * @since 0.1.1
     */
    public Optional<String> getLatestAssistantContent() {
        Optional<Map<String, Object>> latest = getLatestAssistantMessage();
        if (latest.isEmpty()) {
            return Optional.empty();
        }
        Object content = latest.get().get("content");
        return content == null ? Optional.empty() : Optional.of(String.valueOf(content));
    }

    /**
     * Python {@code add_intent_to_latest_user_message} parity.
     *
     * @param intent intent to append
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public void addIntentToLatestUserMessage(String intent) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Map<String, Object> msg = messages.get(i);
            if (!"user".equals(msg.get("role"))) {
                continue;
            }
            Object existing = msg.get("intent");
            if (existing instanceof List<?> list) {
                appendToIntentList(msg, intent, list);
            } else if (existing == null) {
                putSingleIntent(msg, intent);
            } else {
                List<Object> newList = new ArrayList<>();
                newList.add(existing);
                newList.add(intent);
                msg.put("intent", newList);
            }
            return;
        }
    }

    private void appendToIntentList(Map<String, Object> msg, String intent, List<?> list) {
        if (list.contains(intent)) {
            return;
        }
        List<Object> newList = new ArrayList<>(list);
        newList.add(intent);
        msg.put("intent", newList);
    }

    private void putSingleIntent(Map<String, Object> msg, String intent) {
        List<Object> newList = new ArrayList<>();
        newList.add(intent);
        msg.put("intent", newList);
    }

    /**
     * Python {@code set_global_variables} parity — keyed under {@code controller_global_variables}.
     *
     * @param key variable key
     * @param variable variable value
     * @since 0.1.1
     */
    public void setGlobalVariables(String key, Object variable) {
        globalVariableStore.set(key, variable);
    }

    /**
     * Python {@code get_global_variables} parity.
     *
     * @param key variable key
     * @param defaultValue default when missing
     * @return variable value or default
     * @since 0.1.1
     */
    public Object getGlobalVariables(String key, Object defaultValue) {
        return globalVariableStore.get(key, defaultValue);
    }

    /**
     * Python {@code load_controller_global_variables} parity.
     *
     * @param variables controller global variables from a state snapshot, may be null
     * @since 0.1.1
     */
    public void loadControllerGlobalVariables(Map<String, Object> variables) {
        if (variables != null) {
            // Python parity: set_global_variables(CONTROLLER_GLOBAL_VARIABLES_KEY, value)
            globalVariableStore.set(WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, variables);
        }
    }

    /**
     * All controller global variables.
     *
     * @return snapshot map
     * @since 0.1.1
     */
    public Map<String, Object> getControllerGlobalVariables() {
        return globalVariableStore.snapshot();
    }

    /**
     * controllerContext.
     *
     * @return controller context
     * @since 0.1.1
     */
    public ControllerContext getControllerContext() {
        return controllerContext;
    }

    /**
     * Python {@code is_start_workflow_executed} parity.
     *
     * @return whether the start workflow ran
     * @since 0.1.1
     */
    public boolean isStartWorkflowExecuted() {
        return controllerContext.isStartWorkflowExecuted();
    }

    /**
     * Python {@code is_end_workflow_executed} parity.
     *
     * @return whether the end workflow ran
     * @since 0.1.1
     */
    public boolean isEndWorkflowExecuted() {
        return controllerContext.isEndWorkflowExecuted();
    }

    /**
     * Python {@code is_end_workflow_completed} parity.
     *
     * @return whether the end workflow completed
     * @since 0.1.1
     */
    public boolean isEndWorkflowCompleted() {
        return controllerContext.isEndWorkflowCompleted();
    }

    /**
     * Python {@code is_start_workflow_completed} parity.
     *
     * @return whether the start workflow completed
     * @since 0.1.1
     */
    public boolean isStartWorkflowCompleted() {
        return controllerContext.isStartWorkflowCompleted();
    }

    /**
     * Python {@code is_task_end} parity.
     *
     * @return whether the whole task ended
     * @since 0.1.1
     */
    public boolean isTaskEnd() {
        return controllerContext.isTaskEnd();
    }

    /**
     * Python {@code mark_task_end} parity.
     *
     * @since 0.1.1
     */
    public void markTaskEnd() {
        controllerContext.setTaskEnd(true);
    }

    /**
     * Python {@code mark_all_workflow_completed} parity — sets current_workflow_index to 1000
     * (magic value carried over from the oracle).
     *
     * @since 0.1.1
     */
    public void markAllWorkflowCompleted() {
        controllerContext.setCurrentWorkflowIndex(1000);
        controllerContext.setStartWorkflowCompleted(true);
    }

    /**
     * Python {@code mark_start_workflow_executed} parity.
     *
     * @since 0.1.1
     */
    public void markStartWorkflowExecuted() {
        controllerContext.setStartWorkflowExecuted(true);
    }

    /**
     * Python {@code mark_start_workflow_completed} parity.
     *
     * @since 0.1.1
     */
    public void markStartWorkflowCompleted() {
        controllerContext.setStartWorkflowCompleted(true);
    }

    /**
     * Python {@code mark_end_workflow_executed} parity.
     *
     * @since 0.1.1
     */
    public void markEndWorkflowExecuted() {
        controllerContext.setEndWorkflowExecuted(true);
    }

    /**
     * Python {@code mark_end_workflow_completed} parity.
     *
     * @since 0.1.1
     */
    public void markEndWorkflowCompleted() {
        controllerContext.setEndWorkflowCompleted(true);
    }

    /**
     * Python {@code is_general_workflow_completed} parity.
     *
     * @param workflowId workflow id
     * @return whether the GENERAL workflow completed
     * @since 0.1.1
     */
    public boolean isGeneralWorkflowCompleted(String workflowId) {
        WorkflowContext context = getWorkflowContextById(workflowId, WorkflowType.GENERAL);
        return context != null && context.getStatus() == WorkflowStatus.COMPLETED;
    }

    /**
     * Python {@code is_general_workflow_running} parity — status != PENDING.
     *
     * @param workflowId workflow id
     * @return whether the GENERAL workflow started
     * @since 0.1.1
     */
    public boolean isGeneralWorkflowRunning(String workflowId) {
        WorkflowContext context = getWorkflowContextById(workflowId, WorkflowType.GENERAL);
        return context != null && context.getStatus() != WorkflowStatus.PENDING;
    }

    /**
     * Python {@code get_workflow_index} parity.
     *
     * @return current workflow index
     * @since 0.1.1
     */
    public int getWorkflowIndex() {
        return controllerContext.getCurrentWorkflowIndex();
    }

    /**
     * Python {@code update_workflow_index} parity.
     *
     * @param index new workflow index
     * @since 0.1.1
     */
    public void updateWorkflowIndex(int index) {
        controllerContext.setCurrentWorkflowIndex(index);
    }

    /**
     * Python {@code reset_controller_context} parity.
     *
     * @since 0.1.1
     */
    public void resetControllerContext() {
        ControllerContext fresh = new ControllerContext();
        controllerContext.setCurrentWorkflowIndex(fresh.getCurrentWorkflowIndex());
        controllerContext.setStartWorkflowExecuted(fresh.isStartWorkflowExecuted());
        controllerContext.setStartWorkflowCompleted(fresh.isStartWorkflowCompleted());
        controllerContext.setEndWorkflowExecuted(fresh.isEndWorkflowExecuted());
        controllerContext.setEndWorkflowCompleted(fresh.isEndWorkflowCompleted());
        controllerContext.setGlobalIterationCount(fresh.getGlobalIterationCount());
        controllerContext.setProcessedWorkflowNames(fresh.getProcessedWorkflowNames());
        controllerContext.setTaskEnd(fresh.isTaskEnd());
    }

    /**
     * agentConfig.
     *
     * @return controller config
     * @since 0.1.1
     */
    public ControllerConfig getAgentConfig() {
        return agentConfig;
    }

    /**
     * Python {@code load_controller_context(state)} parity — restores the controller context
     * flags from a controller state snapshot; {@code null} is a no-op — oracle
     * {@code load_controller_context(None)} does nothing.
     *
     * @param state controller state, may be null (no-op)
     * @since 0.1.1
     */
    public void loadControllerContext(com.openjiuwen.studio.dsl.controller.state.ControllerState state) {
        if (state != null) {
            controllerContext.setCurrentWorkflowIndex(state.getCurrentWorkflowIndex());
            controllerContext.setStartWorkflowExecuted(state.isStartWorkflowExecuted());
            controllerContext.setStartWorkflowCompleted(state.isStartWorkflowCompleted());
            controllerContext.setEndWorkflowExecuted(state.isEndWorkflowExecuted());
            controllerContext.setEndWorkflowCompleted(state.isEndWorkflowCompleted());
            controllerContext.setGlobalIterationCount(state.getGlobalIterationCount());
            controllerContext.setProcessedWorkflowNames(state.getProcessedWorkflowNames());
            controllerContext.setTaskEnd(state.isTaskEnd());
        }
    }

    /**
     * Python {@code load_state} parity — restores workflow contexts, controller context and
     * (Controller mode) the controller global variables from an agent state snapshot.
     *
     * @param agentState agent state snapshot, may be null
     * @since 0.1.1
     */
    public void loadState(com.openjiuwen.studio.dsl.controller.state.AgentState agentState) {
        if (agentState == null) {
            return;
        }
        loadWorkflowContexts(agentState.getWorkflowStates());
        loadControllerContext(agentState.getControllerState());
        loadControllerGlobalVariables(agentState.getControllerGlobalVariables());
    }

    /**
     * Python {@code get_controller_state(task_id)} parity — a
     * {@link com.openjiuwen.studio.dsl.controller.state.ControllerState} snapshot
     * of the controller context.
     *
     * @param taskId task id
     * @return controller state snapshot
     * @since 0.1.1
     */
    public com.openjiuwen.studio.dsl.controller.state.ControllerState getControllerState(String taskId) {
        com.openjiuwen.studio.dsl.controller.state.ControllerState state =
                new com.openjiuwen.studio.dsl.controller.state.ControllerState();
        state.setCurrentWorkflowIndex(controllerContext.getCurrentWorkflowIndex());
        state.setStartWorkflowExecuted(controllerContext.isStartWorkflowExecuted());
        state.setStartWorkflowCompleted(controllerContext.isStartWorkflowCompleted());
        state.setEndWorkflowExecuted(controllerContext.isEndWorkflowExecuted());
        state.setEndWorkflowCompleted(controllerContext.isEndWorkflowCompleted());
        state.setGlobalIterationCount(controllerContext.getGlobalIterationCount());
        state.setProcessedWorkflowNames(controllerContext.getProcessedWorkflowNames());
        state.setTaskEnd(controllerContext.isTaskEnd());
        state.setTaskId(taskId);
        return state;
    }

    /**
     * workflowContexts (live map).
     *
     * @return workflow context map keyed by unique key
     * @since 0.1.1
     */
    public Map<String, WorkflowContext> getWorkflowContexts() {
        return workflowContexts;
    }

    /**
     * All history messages (live list).
     *
     * @return message maps
     * @since 0.1.1
     */
    public List<Map<String, Object>> getMessages() {
        return messages;
    }

    /**
     * Python {@code get_param_extraction_context} parity — short-term memory of the parameter
     * extraction state, keyed {@code task_id_workflow_name}.
     *
     * @param taskId task id
     * @param workflowName workflow name
     * @return extraction state map or {@code null}
     * @since 0.1.1
     */
    public Object getParamExtractionContext(String taskId, String workflowName) {
        String key = taskId + "_" + workflowName;
        return paramExtractionContexts.get(key);
    }

    /**
     * Python {@code set_param_extraction_context} parity.
     *
     * @param taskId task id
     * @param workflowName workflow name
     * @param taskState extraction state map
     * @since 0.1.1
     */
    public void setParamExtractionContext(String taskId, String workflowName, Object taskState) {
        String key = taskId + "_" + workflowName;
        paramExtractionContexts.put(key, taskState);
    }

    /**
     * Python {@code get_tool_results} parity.
     *
     * @param taskId task id
     * @param workflowName workflow name
     * @return tool results or {@code null}
     * @since 0.1.1
     */
    public Object getToolResults(String taskId, String workflowName) {
        String key = taskId + "_" + workflowName;
        return toolResults.get(key);
    }

    /**
     * Python {@code add_tool_results} parity.
     *
     * @param taskId task id
     * @param workflowName workflow name
     * @param taskState tool results state
     * @since 0.1.1
     */
    public void addToolResults(String taskId, String workflowName, Object taskState) {
        String key = taskId + "_" + workflowName;
        toolResults.put(key, taskState);
    }

    /**
     * Python {@code clear_all} parity.
     *
     * @since 0.1.1
     */
    public void clearAll() {
        messages.clear();
        workflowContexts.clear();
        resetControllerContext();
        globalVariableStore.clear();
        latestIntentList.clear();
        globalIntents.clear();
        resultMessage = null;
        paramExtractionContexts.clear();
        toolResults.clear();
    }

    private void initializeWorkflowContexts(ControllerConfig config) {
        // Python _initialize_workflow_contexts: workflows→GENERAL, start→START,
        // global_workflows→GLOBAL, end→END, default→DEFAULT, intent_workflows→INTENT
        // 挂载期注入的子流 IR 加载器随每个上下文下发（运行时图装配用，见 IrWorkflowGraphAssembler）
        Function<String, Map<String, Object>> childIrLoader = config.getChildIrLoader();
        for (Object workflowConfig : config.getWorkflows()) {
            if (workflowConfig instanceof WorkflowConfig wf) {
                createWorkflowContextFromConfig(wf, WorkflowType.GENERAL, childIrLoader);
            }
        }
        if (config.getStartWorkflow() instanceof WorkflowConfig start) {
            createWorkflowContextFromConfig(start, WorkflowType.START, childIrLoader);
        }
        for (Object workflowConfig : config.getGlobalWorkflows()) {
            if (workflowConfig instanceof WorkflowConfig wf) {
                createWorkflowContextFromConfig(wf, WorkflowType.GLOBAL, childIrLoader);
            }
        }
        if (config.getEndWorkflow() instanceof WorkflowConfig end) {
            createWorkflowContextFromConfig(end, WorkflowType.END, childIrLoader);
        }
        if (config.getDefaultWorkflow() instanceof WorkflowConfig def) {
            createWorkflowContextFromConfig(def, WorkflowType.DEFAULT, childIrLoader);
        }
        for (Object workflowConfig : config.getIntentWorkflows()) {
            if (workflowConfig instanceof WorkflowConfig wf) {
                createWorkflowContextFromConfig(wf, WorkflowType.INTENT, childIrLoader);
            }
        }
    }

    private void createWorkflowContextFromConfig(WorkflowConfig workflowConfig, WorkflowType workflowType,
                                                 Function<String, Map<String, Object>> childIrLoader) {
        String configName = workflowConfig.getConfigName();
        Map<String, Object> workflowIr = workflowConfig.getWorkflowIr();
        ActionAfterCompletionType actionAfterCompletion = workflowConfig.getActionAfterCompletion();
        String workflowId = workflowIr == null ? null : str(workflowIr.get("workflowId")).orElse(null);
        String workflowName = workflowIr == null ? null : str(workflowIr.get("workflowName")).orElse(null);
        String description = workflowConfig.getConfigDescription() != null
                ? workflowConfig.getConfigDescription()
                : (workflowIr == null ? null : str(workflowIr.get("description")).orElse(null));
        // C-1: oracle _create_workflow_context_from_config → WorkspaceUtils.get_workflow_params
        // (start 节点 systemFields/userFields 派生),不再把整份 IR 塞进 workflow_parameters
        Map<String, Object> workflowParams = deriveWorkflowParameters(workflowIr);
        workflowParams.put("arguments", workflowConfig.getArguments());

        String uniqueKey = generateUniqueKey(workflowId, workflowType);
        WorkflowContext context = new WorkflowContext(
                workflowId,
                workflowName,
                description,
                WorkflowStatus.PENDING,
                null,
                workflowIr,
                workflowParams,
                actionAfterCompletion,
                null,
                workflowType,
                configName,
                workflowConfig.getIntentName(),
                workflowConfig.getIntentDescription());
        context.setChildIrLoader(childIrLoader);
        workflowContexts.put(uniqueKey, context);
    }

    /**
     * Python {@code WorkspaceUtils.get_workflow_params} parity — derive
     * {@code {name, description, parameters:{type, properties}}} from the start node's
     * {@code configs.systemFields/userFields} ({@code utils.py:420-469}).
     *
     * <p>Deviation: oracle raises {@code WorkflowParseException} when the IR has no
     * {@code jiuwen.start} component or its {@code inputs} is empty; this port tolerates it
     * and yields empty properties (synthetic unit-test IRs are pervasive) — javadoc-recorded
     * rather than registered in the README.</p>
     *
     * @param workflowIr workflow IR map, may be null
     * @return derived workflow parameters ({@code name/description/parameters}, plus the
     *         caller-appended {@code arguments})
     * @since 0.1.1
     */
    public static Map<String, Object> deriveWorkflowParameters(Map<String, Object> workflowIr) {
        Map<String, Object> properties = new LinkedHashMap<>();
        Map<String, Object> startNode = findStartNode(workflowIr);
        if (!startNode.isEmpty() && startNode.get("inputs") instanceof Map<?, ?> inputs
                && !inputs.isEmpty()) {
            Map<String, Object> configs = asMap(startNode.get("configs"));
            // systemFields: raw type(不归一),skip id==sys(utils.py:448-457)
            Object sysInputs = asMap(configs.get("systemFields")).get("inputs");
            if (sysInputs instanceof List<?> systemFields) {
                putSystemFieldProperties(properties, systemFields);
            }
            Object userInputList = asMap(configs.get("userFields")).get("inputs");
            if (userInputList instanceof List<?> userFields) {
                properties.putAll(transformFieldsToDict(userFields));
            }
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("type", "object");
        parameters.put("properties", properties);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", workflowIr == null ? null : str(workflowIr.get("workflowName")).orElse(null));
        params.put("description",
                (workflowIr == null ? "" : str(workflowIr.get("description")).orElse(""))
                        + WorkflowConstants.WORKFLOW_PROMPT);
        params.put("parameters", parameters);
        return params;
    }

    /**
     * systemFields 写入属性表 — raw type(不归一),跳过 id 为空或 {@code "sys"} 的字段
     * ({@code utils.py:448-457})。
     *
     * @param properties 输出属性表(id → {description, type, required}),保序
     * @param systemFields start 节点 {@code configs.systemFields.inputs}
     */
    private static void putSystemFieldProperties(Map<String, Object> properties, List<?> systemFields) {
        for (Object field : systemFields) {
            if (!(field instanceof Map<?, ?> f)) {
                continue;
            }
            Object id = f.get("id");
            if (id == null || "sys".equals(String.valueOf(id))) {
                continue;
            }
            Map<String, Object> base = new LinkedHashMap<>();
            base.put("description", f.get("description") == null ? "" : f.get("description"));
            base.put("type", f.get("type") == null ? "" : f.get("type"));
            base.put("required", Boolean.TRUE.equals(f.get("required")));
            properties.put(String.valueOf(id), base);
        }
    }

    /**
     * 定位 {@code jiuwen.start} 组件(oracle 取 start 节点的方式)。
     *
     * @param workflowIr workflow IR map, may be null
     * @return start 节点 map;未找到时返回空 map(不返回 {@code null})
     */
    private static Map<String, Object> findStartNode(Map<String, Object> workflowIr) {
        if (workflowIr == null || !(workflowIr.get("components") instanceof List<?> components)) {
            return Collections.emptyMap();
        }
        for (Object component : components) {
            if (component instanceof Map<?, ?> node
                    && "jiuwen.start".equals(node.get("type"))) {
                return asMap(node);
            }
        }
        return Collections.emptyMap();
    }

    /**
     * Python {@code WorkspaceUtils.transform_fields_to_dict} parity — id 为键,
     * {@code String/Number/Boolean → 小写},object 的 {@code schema} 递归为 {@code properties}
     * ({@code utils.py:472-505})。
     *
     * @param fields field maps
     * @return id → {description, type, required[, properties]}
     */
    private static Map<String, Object> transformFieldsToDict(List<?> fields) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Object field : fields) {
            if (!(field instanceof Map<?, ?> f) || f.get("id") == null) {
                continue;
            }
            Map<String, Object> base = new LinkedHashMap<>();
            base.put("description", f.get("description") == null ? "" : f.get("description"));
            base.put("type", normalizeFieldType(f.get("type") == null ? "" : String.valueOf(f.get("type"))));
            base.put("required", Boolean.TRUE.equals(f.get("required")));
            if ("object".equals(base.get("type")) && f.get("schema") instanceof List<?> schema) {
                base.put("properties", transformFieldsToDict(schema));
            }
            result.put(String.valueOf(f.get("id")), base);
        }
        return result;
    }

    private static String normalizeFieldType(String type) {
        return switch (type) {
            case "String" -> "string";
            case "Number" -> "number";
            case "Boolean" -> "boolean";
            default -> type.toLowerCase(Locale.ROOT);
        };
    }

    private static Optional<String> str(Object value) {
        return value == null ? Optional.empty() : Optional.of(String.valueOf(value));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Collections.emptyMap();
    }
}
