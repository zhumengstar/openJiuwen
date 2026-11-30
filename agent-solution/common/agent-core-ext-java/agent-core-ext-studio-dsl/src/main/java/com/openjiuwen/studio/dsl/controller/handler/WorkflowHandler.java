/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.handler;

import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.Message;
import com.openjiuwen.studio.dsl.controller.common.MessageConverter;
import com.openjiuwen.studio.dsl.controller.common.MessageType;
import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.TaskSubType;
import com.openjiuwen.studio.dsl.controller.common.TaskType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowConstants;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.context.NodeExecutionInfo;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.context.WorkflowStatus;
import com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.controller.workflow.WorkflowRun;
import com.openjiuwen.studio.dsl.multiagent.core.StreamCode;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Workflow handler of the controller, mirroring the Python
 * {@code jiuwen/controller/task_executor/handler/workflow_handler.py:WorkflowHandler} (the
 * heaviest handler: missing-param questions, global-variable merging, stream classification and
 * interrupt/resume bookkeeping).
 *
 * <p>Workflow execution is delegated to a host-injected {@link ControllerWorkflowExecutor}
 * ({@code WorkflowRun.astream} yields frames); this handler classifies the frames exactly like
 * the Python loop {@code _stream_handle_workflow_execute}: drop 7000 intermediates, detect the
 * end frame ({@code workflow_end} / FINISH), detect questioner/QA interrupts, accumulate
 * {@code final_answer} on message-end, then produce the completion message or the
 * QUESTIONER_ASK interrupt message plus the 11000 blocked frame.</p>
 *
 * <p>Frame shapes accepted: {@code StreamData} carriers (Python parity) or {@code Map} frames
 * shaped like the §3 engine's CustomSchema frames ({@code type} in
 * {@code partial_content}/{@code message_end}/{@code workflow_end}/{@code controller_interrupt},
 * with a {@code data} payload) — the minimal assembly synthesizes the latter.</p>
 *
 * @since 0.1.1
 */
public class WorkflowHandler extends BaseHandler {
    /**
     * Map-frame type of a questioner/QA interrupt signal raised by the executor (GraphInterrupt
     * passthrough in the minimal assembly). The oracle has no such frame type — interrupt
     * detection there rides {@code should_interrupt}/{@code node_type}; kept as the Java executor
     * contract (C-11 reuses it).
     */
    public static final String INTERRUPT_FRAME_TYPE = "controller_interrupt";

    private static final String ORIGIN_ANSWER = "origin_answer";
    private static final String ANSWER = "answer";
    private static final String WORKFLOW_END_TYPE = "end";
    private static final String REQUEST_VARIABLES = "_request";
    private static final String WORKFLOW_CHAT_HISTORY_KEY = "conversation_history";
    private static final String CONTROLLER_MODE_SWITCH = "CONTROLLER_MODE_SWITCH";
    private static final String CONTROLLER_MODE_JUMP = "CONTROLLER_MODE_JUMP";
    private static final String WORKFLOW_STATE = "workflow_state";
    private static final String WORKFLOW_STATE_RUN = "running";
    private static final String ENABLE_HISTORY = "enable_history";
    private static final String USER_FIELDS = "user_fields";
    private static final String ACTION_AFTER_COMPLETION = "action_after_completion";

    private final ControllerWorkflowExecutor workflowExecutor;
    private final String taskId;
    private ExtractParamsQuestioner extractParams;

    /**
     * Python {@code WorkflowHandler(context_manager)} parity.
     *
     * @param contextManager context manager
     * @param workflowExecutor workflow executor (host-injected; may be null — workflow tasks
     *        then fail with an error message)
     * @since 0.1.1
     */
    public WorkflowHandler(ContextManager contextManager, ControllerWorkflowExecutor workflowExecutor) {
        super(contextManager);
        this.workflowExecutor = workflowExecutor;
        this.taskId = contextManager == null || contextManager.getAgentConfig() == null
                ? "task" : contextManager.getAgentConfig().getTaskId();
    }

    /**
     * Set the missing-parameter questioner (LLM-backed; falls back to rule-based questions).
     *
     * @param extractParams questioner
     * @since 0.1.1
     */
    public void setExtractParams(ExtractParamsQuestioner extractParams) {
        this.extractParams = extractParams;
    }

    /**
     * Python {@code process_stream_output} parity — post-processes a stream chunk into the
     * answer/state envelope.
     *
     * @param item stream chunk
     * @return result map
     * @throws IllegalStateException when {@code item} is not a {@link StreamData} or is an
     *         ERROR frame (oracle raises {@code PanelWorkflowRunException})
     * @since 0.1.1
     */
    public static Map<String, Object> processStreamOutput(Object item) {
        // oracle process_stream_output(workflow_handler.py:96-110):
        // 非 StreamData 或 ERROR 帧 → raise PanelWorkflowRunException;此处无调用方,语义对齐即可
        if (!(item instanceof StreamData data)
                || data.getCode() == StreamCode.ERROR.getValue()) {
            throw new IllegalStateException("Workflow stream output failed: " + item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(ANSWER, data.getData());
        result.put("code", data.getCode());
        result.put("msg", data.getMsg());
        result.put(WORKFLOW_STATE, WORKFLOW_STATE_RUN);
        return result;
    }

    /**
     * Python {@code handle} parity — sync handling of workflow tasks.
     *
     * @param task task
     * @param context context map
     * @return result message
     * @since 0.1.1
     */
    @Override
    public Message handle(Task task, Map<String, Object> context) {
        if (task.getTaskType() == TaskType.WORKFLOW_START) {
            return null; // Python _handle_workflow_start is a no-op pass
        }
        if (task.getTaskType() == TaskType.WORKFLOW_RESUME) {
            return null;
        }
        if (task.getTaskType() == TaskType.WORKFLOW_COMPLETION) {
            return null;
        }
        throw new IllegalArgumentException("不支持的任务类型: " + task.getTaskType());
    }

    /**
     * Python {@code astream_handle} parity — streaming dispatch by task type/sub type.
     *
     * @param task task
     * @return stream chunk iterator
     * @since 0.1.1
     */
    @Override
    public Iterator<Object> astreamHandle(Task task) {
        if (task.getTaskType() == TaskType.WORKFLOW_START) {
            if (task.getSubTaskType() == TaskSubType.STARTED_FROM_CONTROLLER) {
                return streamHandleWorkflowStartFromController(task);
            }
            if (task.getSubTaskType() == TaskSubType.STARTED_FROM_REACT) {
                return List.<Object>of().iterator(); // v1: React off
            }
            if (task.getSubTaskType() == TaskSubType.STARTED_FROM_PLAN_EXECUTE) {
                return List.<Object>of().iterator(); // v1: PlanExecute off
            }
            return List.<Object>of().iterator();
        }
        if (task.getTaskType() == TaskType.WORKFLOW_MESSAGE) {
            return handleWorkflowMessage(task);
        }
        if (task.getTaskType() == TaskType.WORKFLOW_RESUME) {
            return List.<Object>of().iterator(); // Python passes
        }
        String errorMsg = "不支持的任务类型: " + task.getTaskType();
        Map<String, Object> runtimeData = new LinkedHashMap<>();
        runtimeData.put("task_id", task.getId());
        runtimeData.put("error", errorMsg);
        Message error = new Message(MessageType.WORKFLOW_FAILED, errorMsg, runtimeData, null);
        return List.<Object>of(error).iterator();
    }

    /**
     * Python {@code _handle_workflow_message} parity — fixed-response message task (global
     * intent TEXT handler).
     *
     * @param task task
     * @return end message iterator
     * @since 0.1.1
     */
    public Iterator<Object> handleWorkflowMessage(Task task) {
        Object fixResponse = task.getInputData().get(WorkflowConstants.WORKFLOW_FIXED_RESPONSE);
        Object terminate = task.getInputData().get("termination");
        Object action = task.getInputData().get("action");
        Map<String, Object> extra = new LinkedHashMap<>();
        if (action != null) {
            extra.put("action", action);
        }
        Message end = MessageConverter.createEndMessageFromControllerMessage(
                fixResponse == null ? "" : String.valueOf(fixResponse),
                Boolean.TRUE.equals(terminate), extra);
        return List.<Object>of(end).iterator();
    }

    /**
     * Python {@code stream_handle_workflow_start_from_controller} parity — non-sequential
     * missing-param handling, then parameter preparation and stream execution.
     *
     * @param task task
     * @return stream chunk iterator
     * @since 0.1.1
     */
    public Iterator<Object> streamHandleWorkflowStartFromController(Task task) {
        WorkflowContext workflowContext = task.getWorkflowContext();
        if (workflowContext == null) {
            return List.<Object>of(createError("Workflow context missing for task " + task.getId(), task))
                    .iterator();
        }
        Map<String, Object> workflowReqParams = new LinkedHashMap<>();
        Object rawParams = task.getInputData().get(WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY);
        if (rawParams instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                workflowReqParams.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        if (workflowReqParams.isEmpty()) {
            Object global = getContextManager().getGlobalVariables(
                    WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, Map.of());
            if (global instanceof Map<?, ?> globalMap) {
                for (Map.Entry<?, ?> entry : globalMap.entrySet()) {
                    workflowReqParams.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
        }

        List<Object> frames = new ArrayList<>();
        if (!hasWorkflowSequence()) {
            if (handleNonSequentialWorkflow(workflowContext, workflowReqParams, frames)) {
                return frames.iterator(); // interrupted — question yielded
            }
        }
        workflowReqParams = prepareWorkflowParams(workflowReqParams, workflowContext);
        streamExecuteWorkflow(task, workflowContext, workflowReqParams, frames);
        return frames.iterator();
    }

    /**
     * Python {@code _has_workflow_sequence} parity.
     *
     * @return whether a valid workflow sequence exists
     * @since 0.1.1
     */
    public boolean hasWorkflowSequence() {
        return getContextManager().getGlobalVariables(
                WorkflowConstants.VALID_WORKFLOW_SEQUENCE_KEY, null) != null;
    }

    /**
     * Python {@code _handle_non_sequential_workflow} parity — missing-param question
     * (suppressed when resuming from INTERRUPTED), or global-variable update from extracted
     * fields.
     *
     * @param workflowContext workflow context
     * @param workflowReqParams request params (mutated on extracted fields)
     * @param frames output frame sink
     * @return whether the run was interrupted by a question
     * @since 0.1.1
     */
    public boolean handleNonSequentialWorkflow(WorkflowContext workflowContext,
            Map<String, Object> workflowReqParams, List<Object> frames) {
        boolean isResuming = workflowContext.getStatus() == WorkflowStatus.INTERRUPTED;
        ExtractParamsQuestioner.ExtractResult extract = handleMissingParams(workflowContext);

        String question = extract.question();
        if (question != null && !question.isEmpty() && isResuming) {
            question = null; // suppress missing-params question on resume
        }
        if (question != null && !question.isEmpty()) {
            getContextManager().addAssistantMessage(question, workflowContext.getWorkflowName(), null);
            frames.add(MessageConverter.createWorkflowInterruptFromControllerMessage(
                    workflowContext.getWorkflowName(), question, null));
            return true;
        }
        if (!extract.extractedKeyFields().isEmpty()) {
            updateGlobalVariables(workflowReqParams, extract.extractedKeyFields());
        }
        return false;
    }

    /**
     * Python {@code _update_global_variables} parity.
     *
     * @param workflowReqParams request params (mutated)
     * @param extractedFields extracted fields
     * @since 0.1.1
     */
    public void updateGlobalVariables(Map<String, Object> workflowReqParams,
            Map<String, Object> extractedFields) {
        Object raw = workflowReqParams.get("global_variables");
        Map<String, Object> globalVariables = raw instanceof Map<?, ?> map
                ? new LinkedHashMap<>((Map<String, Object>) map) : new LinkedHashMap<>();
        globalVariables.putAll(extractedFields);
        workflowReqParams.put("global_variables", globalVariables);
        getContextManager().setGlobalVariables(
                WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, workflowReqParams);
    }

    /**
     * Python {@code prepare_workflow_params} parity — merges global variables (controller &lt;
     * global &lt; request priority), filters the per-intent chat history and sets the
     * controller-mode switches.
     *
     * @param workflowReqParams request params (mutated)
     * @param workflowContext workflow context
     * @return the same (mutated) params map
     * @since 0.1.1
     */
    public Map<String, Object> prepareWorkflowParams(Map<String, Object> workflowReqParams,
            WorkflowContext workflowContext) {
        // defensive copy — the Python dict is mutated in place; incoming maps may be immutable
        Map<String, Object> params = new LinkedHashMap<>();
        if (workflowReqParams != null) {
            params.putAll(workflowReqParams);
        }
        prepareGlobalVariables(params);
        List<Map<String, Object>> rawHistory = getContextManager().getMessageByIntent(
                workflowContext.getWorkflowName());
        params.put(WORKFLOW_CHAT_HISTORY_KEY, filterWorkflowHistory(rawHistory));
        params.put(CONTROLLER_MODE_SWITCH, true);

        String previousIntent = getContextManager().getSecondLatestUserIntent().orElse(null);
        String currentIntent = workflowContext.getWorkflowName();
        boolean isJumped = previousIntent != null && !previousIntent.equals(currentIntent);
        params.put(CONTROLLER_MODE_JUMP, isJumped);
        return params;
    }

    /**
     * Python {@code _prepare_global_variables} parity — merge
     * {@code controller &lt; global &lt; request} (later wins), filter nulls, write back the
     * controller-global keys.
     *
     * @param workflowReqParams request params (mutated {@code global_variables})
     * @since 0.1.1
     */
    public void prepareGlobalVariables(Map<String, Object> workflowReqParams) {
        Map<String, Object> globalVariables = filterNone(
                asMap(workflowReqParams.get("global_variables")));
        Map<String, Object> rawControllerVars = new LinkedHashMap<>();
        Object raw = getContextManager().getGlobalVariables(
                WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, Map.of());
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                rawControllerVars.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        Map<String, Object> controllerVariables = filterNone(rawControllerVars);
        Map<String, Object> requestVariables = filterNone(
                asMap(getContextManager().getGlobalVariables(REQUEST_VARIABLES, Map.of())));

        Map<String, Object> merged = new LinkedHashMap<>(controllerVariables);
        merged.putAll(globalVariables);
        merged.putAll(requestVariables);

        Map<String, Object> updatedController = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : rawControllerVars.entrySet()) {
            updatedController.put(entry.getKey(), merged.getOrDefault(entry.getKey(), entry.getValue()));
        }
        getContextManager().setGlobalVariables(
                WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, updatedController);

        workflowReqParams.put("global_variables", merged);
    }

    /**
     * Python {@code _filter_workflow_history} parity — drops empty, system-hint and
     * function-call history entries.
     *
     * @param messages history maps
     * @return filtered history
     * @since 0.1.1
     */
    public static List<Map<String, Object>> filterWorkflowHistory(List<Map<String, Object>> messages) {
        List<Map<String, Object>> filtered = new ArrayList<>();
        if (messages == null) {
            return filtered;
        }
        for (Map<String, Object> item : messages) {
            Object content = item.get("content");
            if (content == null || String.valueOf(content).isEmpty()) {
                continue;
            }
            if (String.valueOf(content).contains("<system-hint>")) {
                continue;
            }
            Object functionCall = item.get("function_call");
            if (functionCall != null && !String.valueOf(functionCall).isEmpty()) {
                continue;
            }
            filtered.add(new LinkedHashMap<>(item));
        }
        return filtered;
    }

    /**
     * Python {@code _handle_missing_params} parity — required workflow parameters (excluding
     * {@code query}/{@code sys}) not yet present in global variables, resolved through the
     * {@link ExtractParamsQuestioner}.
     *
     * @param workflowContext workflow context
     * @return extraction result
     * @since 0.1.1
     */
    public ExtractParamsQuestioner.ExtractResult handleMissingParams(WorkflowContext workflowContext) {
        Map<String, Object> missingParameters = collectMissingParameters(workflowContext);
        if (missingParameters.isEmpty()) {
            return new ExtractParamsQuestioner.ExtractResult("", Map.of());
        }
        Object rawReqParams = getContextManager().getGlobalVariables(
                WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, Map.of());
        Map<String, Object> reqParams = rawReqParams instanceof Map<?, ?> map
                ? (Map<String, Object>) map : Map.of();
        Object rawGlobal = reqParams.get("global_variables");
        Map<String, Object> globalVariables = rawGlobal instanceof Map<?, ?> map
                ? (Map<String, Object>) map : Map.of();
        Map<String, Object> stillMissing = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : missingParameters.entrySet()) {
            if (globalVariables.get(entry.getKey()) == null) {
                stillMissing.put(entry.getKey(), entry.getValue());
            }
        }
        if (stillMissing.isEmpty()) {
            return new ExtractParamsQuestioner.ExtractResult("", Map.of());
        }
        if (extractParams == null) {
            return new ExtractParamsQuestioner.ExtractResult(
                    "请提供以下信息：" + String.join("、", stillMissing.keySet()) + "？", Map.of());
        }
        return extractParams.invoke(taskId, workflowContext.getWorkflowName(), stillMissing);
    }

    private static Map<String, Object> collectMissingParameters(WorkflowContext workflowContext) {
        Map<String, Object> properties = collectParameterProperties(workflowContext);
        Map<String, Object> missingParameters = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : properties.entrySet()) {
            String key = entry.getKey();
            if ("query".equals(key) || "sys".equals(key)) {
                continue;
            }
            if (entry.getValue() instanceof Map<?, ?> prop
                    && Boolean.TRUE.equals(prop.get("required"))) {
                missingParameters.put(key, prop.get("description") == null
                        ? "" : String.valueOf(prop.get("description")));
            }
        }
        return missingParameters;
    }

    private static Map<String, Object> collectParameterProperties(WorkflowContext workflowContext) {
        Map<String, Object> properties = new LinkedHashMap<>();
        Object params = workflowContext.getWorkflowParameters() == null ? null
                : workflowContext.getWorkflowParameters().get("parameters");
        if (!(params instanceof Map<?, ?> paramsMap)) {
            return properties;
        }
        Object props = paramsMap.get("properties");
        if (!(props instanceof Map<?, ?> propsMap)) {
            return properties;
        }
        for (Map.Entry<?, ?> entry : propsMap.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> valueMap) {
                properties.put(String.valueOf(entry.getKey()), copyStringMap(valueMap));
            }
        }
        return properties;
    }

    private static Map<String, Object> copyStringMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return copy;
    }

    /**
     * Python {@code _stream_execute_workflow} parity — resume frame, executor create/resume,
     * frame classification, interruption bookkeeping, final status message and cleanup.
     *
     * @param task task
     * @param workflowContext workflow context
     * @param workflowReqParams request params
     * @param frames output frame sink
     * @since 0.1.1
     */
    public void streamExecuteWorkflow(Task task, WorkflowContext workflowContext,
            Map<String, Object> workflowReqParams, List<Object> frames) {
        String query = task.getInputData().get("query") == null ? ""
                : String.valueOf(task.getInputData().get("query"));
        if (workflowContext.getStatus() == WorkflowStatus.INTERRUPTED
                && getContextManager().hasIntentInHistory(workflowContext.getWorkflowName())) {
            // oracle _generate_workflow_resume_message: intent_in_history && INTERRUPTED 才发 12000
            frames.add(resumeFrame(query, workflowContext));
        }
        Map<String, Object> workflowStatus = initializeWorkflowStatus();
        Map<String, Object> workflowInput = createWorkflowInput(task, workflowReqParams, workflowContext);
        NodeExecutionInfo currentNode = new NodeExecutionInfo();
        currentNode.setWorkflowId(workflowContext.getWorkflowId());
        currentNode.setWorkflowName(workflowContext.getWorkflowName());
        currentNode.setNodeId("");
        currentNode.setNodeName("");
        currentNode.setNodeType("");
        // oracle workflow_handler.py:956-963: 累积器 execution_id 初始为空串(仅 message-end 帧改写)
        currentNode.setExecutionId("");

        if (workflowExecutor == null) {
            frames.add(createError("No workflow executor wired for workflow " + workflowContext.getWorkflowName(),
                    task));
            return;
        }
        WorkflowRun run = workflowContext.getStatus() == WorkflowStatus.INTERRUPTED
                ? workflowExecutor.resumeRun(workflowContext, conversationIdOf(task), workflowContext.getState())
                : workflowExecutor.createRun(workflowContext, conversationIdOf(task));

        try {
            Iterator<Object> iterator = run.astream(workflowInput);
            while (iterator.hasNext()) {
                Object item = iterator.next();
                if (isIntermediateFrame(item)) {
                    continue; // drop 7000
                }
                classifyFrame(item, new ClassificationContext(workflowContext, workflowStatus, currentNode,
                        frames, run));
            }

            handleWorkflowInterruption(workflowContext, run, workflowStatus, currentNode);
            generateFinalStatusMessage(new FinalStatusContext(
                    workflowContext, workflowStatus, query, currentNode, frames));
        } finally {
            // C-8: oracle finally 无条件同步 _REQUEST(workflow_handler.py:1006 → _sync_request_variables :1907)
            syncRequestVariables(run);
            // oracle finally 兜底:questioner 中断检出后若异常阻止了循环内的
            // handleWorkflowInterruption,此处补偿置 INTERRUPTED+checkpoint(workflow_handler.py:1010-1014)。
            // 幂等:重复调用仅覆写同一 INTERRUPTED 状态与 checkpoint,不产帧、不计数(oracle 亦然)
            if (Boolean.TRUE.equals(workflowStatus.get("questioner_interrupted"))) {
                handleWorkflowInterruption(workflowContext, run, workflowStatus, currentNode);
            }
            boolean preserve = Boolean.TRUE.equals(workflowStatus.get("questioner_interrupted"));
            run.cleanup(preserve);
        }
    }

    /**
     * Python {@code stream_execute_workflow_for_intent_detection} parity
     * ({@code workflow_handler.py:602-662}): stream the intent workflow, return the end frame's
     * user_fields; a direct {@code Message(WORKFLOW_INTERRUPT)} chunk marks the workflow
     * INTERRUPTED with its checkpoint preserved; execution failures are swallowed (empty result
     * triggers the caller's LLM fallback); cleanup always preserves state.
     *
     * @param workflowInput executor input ({@code query}/{@code workflow_req_params})
     * @param workflowContext intent workflow context
     * @param conversationId conversation id
     * @return end user_fields map, empty when no end frame / execution failed
     * @since 0.1.1
     */
    @SuppressWarnings("java:S2221") // oracle 兜底：运行时异常须吞掉返回空结果（见两处 catch 注释）
    public Map<String, Object> streamExecuteWorkflowForIntentDetection(Map<String, Object> workflowInput,
            WorkflowContext workflowContext, String conversationId) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (workflowExecutor == null) {
            return result;
        }
        WorkflowRun run;
        try {
            run = workflowContext.getStatus() == WorkflowStatus.INTERRUPTED
                    ? workflowExecutor.resumeRun(workflowContext, conversationId, workflowContext.getState())
                    : workflowExecutor.createRun(workflowContext, conversationId);
        } catch (RuntimeException e) { // NOSONAR: java:S2221 - oracle 兜底：实例创建失败吞掉返回空结果，由上层 LLM 回落
            // oracle: 实例创建失败同样吞掉,空结果由上层 LLM 回落
            return result;
        }
        Map<String, Object> workflowStatus = initializeWorkflowStatus();
        NodeExecutionInfo currentNode = new NodeExecutionInfo();
        currentNode.setWorkflowId(workflowContext.getWorkflowId());
        currentNode.setWorkflowName(workflowContext.getWorkflowName());
        // 节点派生字段同 oracle 累积器(workflow_handler.py:956-963):空串而非 null,
        // 该节点会经 handleWorkflowInterruption 落入 workflowContext,供 12000/13000 载荷读取
        currentNode.setNodeId("");
        currentNode.setNodeName("");
        currentNode.setNodeType("");
        currentNode.setExecutionId("");
        try {
            Iterator<Object> iterator = run.astream(workflowInput);
            while (iterator.hasNext()) {
                Object item = iterator.next();
                if (isIntermediateFrame(item)) {
                    continue;
                }
                if (item instanceof Message message && message.isWorkflowInterrupt()) {
                    workflowStatus.put("intention_detection_interrupted", true);
                }
                FrameView frame = FrameView.of(item);
                if (frame.isWorkflowEnd()
                        && !Boolean.TRUE.equals(workflowStatus.get("questioner_interrupted"))) {
                    workflowStatus.put("workflow_end", true);
                    result.putAll(asMap(frame.data().get(USER_FIELDS)));
                }
            }
            handleWorkflowInterruption(workflowContext, run, workflowStatus, currentNode);
        } catch (RuntimeException e) { // NOSONAR: java:S2221 - oracle 兜底：执行失败吞掉返回空结果，由上层 LLM 回落
            // oracle: 执行失败不抛出,返回空结果由上层 LLM 回落(workflow_handler.py:643-650)
            return new LinkedHashMap<>();
        } finally {
            run.cleanup(true); // oracle: 意图路径始终 preserve_state=True(:651-662)
        }
        return result;
    }

    /**
     * Python {@code initialize_workflow_status} parity.
     *
     * @return fresh status map
     * @since 0.1.1
     */
    public static Map<String, Object> initializeWorkflowStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("workflow_end", false);
        status.put("questioner_interrupted", false);
        status.put("intention_detection_interrupted", false);
        status.put("final_answer", new ArrayList<>());
        return status;
    }

    /**
     * Build the executor input envelope. <b>Deviation from oracle</b>
     * ({@code workflow_handler.py:233-235} returns {@code {inputs: query, params: ...}} with an
     * {@code InteractiveInput} on resume): the Java executor SPI
     * ({@code WorkflowGraphControllerWorkflowExecutor}) consumes
     * {@code {query, workflow_req_params}} with {@code inputs={raw_inputs}} on resume — a
     * contract-coupled adaptation, not Python parity; re-align here if the host executor ever
     * adopts the oracle envelope.
     *
     * @param task task
     * @param workflowReqParams request params
     * @param workflowContext workflow context
     * @return workflow input map
     * @since 0.1.1
     */
    public Map<String, Object> createWorkflowInput(Task task, Map<String, Object> workflowReqParams,
            WorkflowContext workflowContext) {
        Map<String, Object> workflowInput = new LinkedHashMap<>();
        Object query = task.getInputData().get("query");
        workflowInput.put(WorkflowConstants.QUERY, query == null ? "" : String.valueOf(query));
        workflowInput.put(WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, workflowReqParams);
        // No top-level history override: the graph executor lifts
        // workflow_req_params.conversation_history into the core ModelContext. That is the
        // Python workflow runtime history (prepare_workflow_params → get_message_by_intent →
        // _filter_workflow_history), i.e. intent-scoped, NOT the member's full chat history.
        if (workflowContext.getStatus() == WorkflowStatus.INTERRUPTED) {
            // resume: inject the user reply as raw_inputs (Python InteractiveInput parity)
            Map<String, Object> inputs = new LinkedHashMap<>();
            inputs.put("raw_inputs", query == null ? "" : String.valueOf(query));
            workflowInput.put("inputs", inputs);
        }
        return workflowInput;
    }

    /**
     * Python {@code _stream_handle_workflow_execute} frame classification parity.
     *
     * @param item frame
     * @param workflowContext workflow context
     * @param workflowStatus status map (mutated)
     * @param currentNode current node info (mutated)
     * @param frames output frame sink
     * @since 0.1.1
     */
    public void classifyFrame(Object item, WorkflowContext workflowContext,
            Map<String, Object> workflowStatus, NodeExecutionInfo currentNode, List<Object> frames) {
        classifyFrame(item, new ClassificationContext(workflowContext, workflowStatus, currentNode, frames,
                null));
    }

    /**
     * Python {@code _stream_handle_workflow_execute} frame classification parity, carrying the
     * workflow run so the end frame can mirror its user fields into the run's request variables
     * (C-8).
     *
     * @param item frame
     * @param context frame-classification context ({@code run} may be null — the instance
     *        request-variable sync is then skipped)
     * @since 0.1.1
     */
    public void classifyFrame(Object item, ClassificationContext context) {
        WorkflowContext workflowContext = context.workflowContext();
        Map<String, Object> workflowStatus = context.workflowStatus();
        NodeExecutionInfo currentNode = context.currentNode();
        List<Object> frames = context.frames();
        WorkflowRun run = context.run();
        // C-11: oracle _stream_handle_workflow_execute — astream 直接产出 Message(WORKFLOW_INTERRUPT)
        // (意图识别工作流中断场景)→ intention_detection_interrupted 置位,handleWorkflowInterruption
        // 依此把工作流置 INTERRUPTED 并保留 checkpoint(workflow_handler.py:1170-1179)
        if (item instanceof Message message && message.isWorkflowInterrupt()) {
            workflowStatus.put("intention_detection_interrupted", true);
        }
        FrameView frame = FrameView.of(item);
        Map<String, Object> data = frame.data();
        boolean questionerInterrupted = Boolean.TRUE.equals(workflowStatus.get("questioner_interrupted"));

        if (frame.isWorkflowEnd() && !questionerInterrupted) {
            workflowStatus.put("workflow_end", true);
            Map<String, Object> userFields = asMap(data.get(USER_FIELDS));
            updateOutputGlobalVariables(userFields, run);
            Object aac = userFields.get(ACTION_AFTER_COMPLETION);
            if (aac == null) {
                Object controllerVars = getContextManager().getGlobalVariables(
                        WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, Map.of());
                if (controllerVars instanceof Map<?, ?> cv) {
                    aac = cv.get(ACTION_AFTER_COMPLETION);
                }
            }
            if (aac != null) {
                ActionAfterCompletionType.fromString(String.valueOf(aac)).ifPresent(type -> {
                    if (type != workflowContext.getActionAfterCompletion()) {
                        workflowContext.setActionAfterCompletion(type);
                    }
                });
            }
        } else {
            // interrupt / questioner frames mark the interruption; ordinary message frames — no status change
            if (frame.isInterruptSignal()
                    || Boolean.TRUE.equals(data.get("should_interrupt"))
                    || frame.nodeType().filter("questioner"::equals).isPresent()
                    || (frame.nodeType().filter("qa"::equals).isPresent()
                        && !Boolean.FALSE.equals(data.get("need_reply")))) {
                workflowStatus.put("questioner_interrupted", true);
            }
        }

        if (frame.isMessageEnd()) {
            processMessageEndEvent(frame, workflowContext, currentNode, workflowStatus);
        }

        // 注意：enrichment 必须写回原始帧（frames.add(item) 加的是原对象），
        // FrameView.of 返回的 data 是深拷贝，写它永远到不了消费者。
        enrichFrame(item, workflowContext);
        frames.add(item);
    }

    /**
     * 帧分类上下文（Python {@code _stream_handle_workflow_execute} 的入参集合）：打包工作流上下文、
     * 状态累积器、节点累积器、输出帧收集器与运行实例，收敛 classifyFrame 的参数列表；累积器是共享
     * 可变对象，本记录只做参数打包，不复制也不持有独立状态。
     *
     * @param workflowContext 工作流上下文
     * @param workflowStatus 状态累积器（会被修改）
     * @param currentNode 当前节点信息累积器（会被修改）
     * @param frames 输出帧收集器
     * @param run 工作流运行实例，可为 null（为 null 时跳过实例请求变量同步）
     * @since 0.1.1
     */
    record ClassificationContext(WorkflowContext workflowContext, Map<String, Object> workflowStatus,
            NodeExecutionInfo currentNode, List<Object> frames, WorkflowRun run) {
    }

    @SuppressWarnings("unchecked")
    private static void enrichFrame(Object item, WorkflowContext workflowContext) {
        Object originalData = null;
        if (item instanceof Map<?, ?> m) {
            originalData = m.get("data");
        } else if (item instanceof StreamData streamData) {
            originalData = streamData.getData();
        } else {
            // 其它帧类型（结束帧/错误帧等）没有 data 槽位 — 保持 null，跳过 workflow 富化。
            originalData = null;
        }
        if (originalData instanceof Map<?, ?> dm) {
            Map<String, Object> mutable = (Map<String, Object>) dm;
            mutable.put("workflow_id", workflowContext.getWorkflowId());
            mutable.put("workflow_name", workflowContext.getWorkflowName());
        }
    }

    /**
     * Python {@code __process_message_end_event} parity — accumulate the final answer and add
     * the assistant message.
     *
     * @param frame frame
     * @param workflowContext workflow context
     * @param currentNode current node info (mutated)
     * @param workflowStatus status map (mutated)
     * @since 0.1.1
     */
    public void processMessageEndEvent(FrameView frame, WorkflowContext workflowContext,
            NodeExecutionInfo currentNode, Map<String, Object> workflowStatus) {
        Map<String, Object> data = frame.data();
        Object content = data.get(ORIGIN_ANSWER) != null ? data.get(ORIGIN_ANSWER) : data.get(ANSWER);
        if (content == null) {
            updateNodeExecutionInfo(frame, currentNode);
            return;
        }
        Object enableHistory = data.get(ENABLE_HISTORY);
        if (!Boolean.FALSE.equals(enableHistory)
                && !"false".equalsIgnoreCase(String.valueOf(enableHistory))) {
            getContextManager().addAssistantMessage(
                    String.valueOf(content), workflowContext.getWorkflowName(), null);
        }
        Object parentNodeId = data.get("parentNodeId");
        String nodeType = frame.nodeType().orElse(null);
        boolean hasParent = parentNodeId != null && !String.valueOf(parentNodeId).isEmpty();
        if (!hasParent || "questioner".equals(nodeType)) {
            Object raw = workflowStatus.get("final_answer");
            @SuppressWarnings("unchecked")
            List<Object> finalAnswer = raw instanceof List<?> list
                    ? (List<Object>) list : new ArrayList<>();
            finalAnswer.add(content);
            workflowStatus.put("final_answer", finalAnswer);
        }
        updateNodeExecutionInfo(frame, currentNode);
    }

    /**
     * Python {@code _update_node_execution_info} parity.
     *
     * @param frame frame
     * @param node node info (mutated)
     * @since 0.1.1
     */
    public void updateNodeExecutionInfo(FrameView frame, NodeExecutionInfo node) {
        if (frame.data() == null || node == null) {
            return;
        }
        Map<String, Object> data = frame.data();
        if (data.get("node_id") != null) {
            node.setNodeId(String.valueOf(data.get("node_id")));
        }
        if (data.get("node_name") != null) {
            node.setNodeName(String.valueOf(data.get("node_name")));
        }
        if (data.get("node_type") != null) {
            node.setNodeType(String.valueOf(data.get("node_type")));
        }
        if (frame.executionId() != null) {
            node.setExecutionId(frame.executionId());
        }
    }

    /**
     * Python {@code _handle_workflow_interruption} parity — mark the workflow INTERRUPTED and
     * stash the run checkpoint when interrupted.
     *
     * @param workflowContext workflow context (mutated)
     * @param run workflow run
     * @param workflowStatus status map
     * @param currentNode current node info
     * @since 0.1.1
     */
    public void handleWorkflowInterruption(WorkflowContext workflowContext, WorkflowRun run,
            Map<String, Object> workflowStatus, NodeExecutionInfo currentNode) {
        if (Boolean.TRUE.equals(workflowStatus.get("questioner_interrupted"))
                || Boolean.TRUE.equals(workflowStatus.get("intention_detection_interrupted"))) {
            getContextManager().updateWorkflowStatus(workflowContext.getWorkflowId(),
                    workflowContext.getType(), WorkflowStatus.INTERRUPTED, currentNode);
            getContextManager().setWorkflowState(workflowContext.getWorkflowId(),
                    workflowContext.getType(), run.getWorkflowState());
        }
    }

    /**
     * Python {@code _generate_final_status_message} parity — completion message or
     * questioner-interrupt message plus the 11000 blocked frame.
     *
     * @param context final-status context
     * @since 0.1.1
     */
    public void generateFinalStatusMessage(FinalStatusContext context) {
        WorkflowContext workflowContext = context.workflowContext();
        Map<String, Object> workflowStatus = context.workflowStatus();
        NodeExecutionInfo currentNode = context.currentNode();
        List<Object> frames = context.frames();
        boolean workflowEnd = Boolean.TRUE.equals(workflowStatus.get("workflow_end"));
        boolean questionerInterrupted = Boolean.TRUE.equals(workflowStatus.get("questioner_interrupted"));
        if (workflowEnd && !questionerInterrupted) {
            getContextManager().updateWorkflowStatus(workflowContext.getWorkflowId(),
                    workflowContext.getType(), WorkflowStatus.COMPLETED, currentNode);
            getContextManager().setWorkflowState(workflowContext.getWorkflowId(),
                    workflowContext.getType(), null);
            Object raw = workflowStatus.get("final_answer");
            StringBuilder answer = new StringBuilder();
            if (raw instanceof List<?> list) {
                for (Object item : list) {
                    answer.append(item);
                }
            }
            frames.add(MessageConverter.createWorkflowCompletionMessage(
                    workflowContext.getWorkflowName(), workflowContext.getWorkflowId(),
                    workflowContext.getType() == null ? null
                            : workflowContext.getType().getValue(),
                    Map.of("answer", answer.toString()), null));
        }
        if (questionerInterrupted) {
            frames.add(MessageConverter.createWorkflowInterruptFromQuestionerMessage(
                    workflowContext.getWorkflowName(), Map.of(), null));
            if (currentNode != null) {
                frames.add(blockedFrame(context.query(), workflowContext.getWorkflowName(), currentNode));
            }
        }
    }

    /**
     * Final-status generation inputs (Python {@code _generate_final_status_message} arguments).
     *
     * @param workflowContext workflow context
     * @param workflowStatus status map
     * @param query user query
     * @param currentNode current node info, may be null
     * @param frames output frame sink
     * @since 0.1.1
     */
    public record FinalStatusContext(WorkflowContext workflowContext, Map<String, Object> workflowStatus,
            String query, NodeExecutionInfo currentNode, List<Object> frames) {
    }

    /**
     * Python {@code _generate_workflow_resume_message} parity — the 12000 resume frame.
     *
     * @param query user query
     * @param workflowContext workflow context
     * @return resume frame
     * @since 0.1.1
     */
    public StreamData resumeFrame(String query, WorkflowContext workflowContext) {
        // oracle _generate_workflow_resume_message: current_intent = workflow_context.workflow_name
        // 作为 create_workflow_jump_debug_data 第二参数(intent_id/intent_name)
        Map<String, Object> data = createWorkflowJumpDebugData(query,
                workflowContext.getWorkflowName(), workflowContext.getCurrentNodeInfo());
        return new StreamData(12000, "workflow_resume_message", data, taskId);
    }

    /**
     * Python {@code create_workflow_jump_debug_data} parity — 11000/12000/13000 frame payload.
     *
     * @param query user query
     * @param intentName intent name, mirrored onto both {@code intent_id} and {@code intent_name}
     * @param resumeNode current node info, may be null
     * @return debug data map
     * @since 0.1.1
     */
    public static Map<String, Object> createWorkflowJumpDebugData(String query, String intentName,
            NodeExecutionInfo resumeNode) {
        // oracle create_workflow_jump_debug_data(workflow_handler.py:244-268):
        // current_node None → 六字段空串;time 毫秒时间戳;intent_id/intent_name 同源
        NodeExecutionInfo node = resumeNode == null ? emptyNodeInfo() : resumeNode;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("node_id", node.getNodeId());
        data.put("node_name", node.getNodeName());
        data.put("node_type", node.getNodeType());
        data.put("workflow_name", node.getWorkflowName());
        data.put("workflow_id", node.getWorkflowId());
        data.put("query", query);
        data.put("intent_id", intentName);
        data.put("intent_name", intentName);
        data.put("time", System.currentTimeMillis());
        data.put("execution_id", node.getExecutionId());
        return data;
    }

    /**
     * oracle {@code current_node is None} 分支的六字段空串节点。
     *
     * @return node info with every field set to the empty string
     * @since 0.1.1
     */
    private static NodeExecutionInfo emptyNodeInfo() {
        NodeExecutionInfo node = new NodeExecutionInfo();
        node.setNodeId("");
        node.setNodeName("");
        node.setNodeType("");
        node.setWorkflowId("");
        node.setWorkflowName("");
        node.setExecutionId("");
        return node;
    }

    private StreamData blockedFrame(String query, String intentName, NodeExecutionInfo currentNode) {
        return new StreamData(11000, "workflow_blocked_message",
                createWorkflowJumpDebugData(query, intentName, currentNode), taskId);
    }

    /**
     * Python {@code _update_output_global_variables} parity ({@code workflow_handler.py:1436}) —
     * overlay the end node's user fields onto the controller global variables, then fan the
     * updated keys out to the cross-workflow shared stores and the run's request variables.
     *
     * @param endUserFields end frame {@code user_fields}
     * @param run workflow run, may be null
     * @since 0.1.1
     */
    private void updateOutputGlobalVariables(Map<String, Object> endUserFields, WorkflowRun run) {
        if (endUserFields == null || endUserFields.isEmpty()) {
            return;
        }
        Object raw = getContextManager().getGlobalVariables(
                WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, Map.of());
        if (!(raw instanceof Map<?, ?> map)) {
            return;
        }
        Map<String, Object> controllerVars = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            controllerVars.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        boolean updated = false;
        List<String> updatedKeys = new ArrayList<>();
        for (Map.Entry<String, Object> entry : endUserFields.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isEmpty()
                    && controllerVars.containsKey(entry.getKey())) {
                controllerVars.put(entry.getKey(), entry.getValue());
                updated = true;
                updatedKeys.add(entry.getKey());
            }
        }
        if (updated) {
            getContextManager().setGlobalVariables(
                    WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, controllerVars);
            // C-8: oracle _sync_end_fields_to_shared_stores — 同步进 workflow_req_params.global_variables
            // 与 REQUEST_VARIABLES,后续工作流 prepare 时不再被旧值覆盖(workflow_handler.py:1465-1504)
            syncEndFieldsToSharedStores(controllerVars, updatedKeys);
        }
        // C-8: oracle 在流循环内独立调用 _update_output_global_variables_for_request(:1259)——
        // 不受 controller 同名 key 命中与否约束,实例无 request_variables 时自身 no-op
        updateOutputGlobalVariablesForRequest(endUserFields, run);
    }

    /**
     * Python {@code _sync_end_fields_to_shared_stores} parity
     * ({@code workflow_handler.py:1465-1504}) — publish the end-updated keys into
     * {@code workflow_req_params.global_variables} and {@code REQUEST_VARIABLES}; both stores are
     * read by the next workflow's {@code _prepare_global_variables} (request &gt; global &gt;
     * controller), so a stale copy there would undo the end output.
     *
     * @param controllerVars updated controller global variables
     * @param updatedKeys keys the end frame updated
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    private void syncEndFieldsToSharedStores(Map<String, Object> controllerVars, List<String> updatedKeys) {
        if (updatedKeys.isEmpty()) {
            return;
        }
        Object rawReqParams = getContextManager().getGlobalVariables(
                WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, null);
        if (rawReqParams instanceof Map<?, ?> reqParamsRaw) {
            // 防御性拷贝:Python 原地 mutate dict,Java 侧存储值可能不可变(同 prepareWorkflowParams)
            Map<String, Object> reqParams = new LinkedHashMap<>((Map<String, Object>) reqParamsRaw);
            Object gv = reqParams.get("global_variables");
            Map<String, Object> globalVariables = gv instanceof Map<?, ?> gvRaw
                    ? new LinkedHashMap<>((Map<String, Object>) gvRaw) : new LinkedHashMap<>();
            reqParams.put("global_variables", globalVariables);
            for (String key : updatedKeys) {
                if (controllerVars.containsKey(key)) {
                    globalVariables.put(key, controllerVars.get(key));
                }
            }
            getContextManager().setGlobalVariables(
                    WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, reqParams);
        }
        Object rawRequestVars = getContextManager().getGlobalVariables(REQUEST_VARIABLES, null);
        Map<String, Object> requestVariables = rawRequestVars instanceof Map<?, ?> rvRaw
                ? new LinkedHashMap<>((Map<String, Object>) rvRaw) : new LinkedHashMap<>();
        for (String key : updatedKeys) {
            if (controllerVars.containsKey(key)) {
                requestVariables.put(key, controllerVars.get(key));
            }
        }
        getContextManager().setGlobalVariables(REQUEST_VARIABLES, requestVariables);
    }

    /**
     * Python {@code _update_output_global_variables_for_request} parity
     * ({@code workflow_handler.py:1506-1538}) — mirror the end outputs into the workflow
     * instance's {@code request_variables}; no-op when the run's runtime context does not carry
     * them (e.g. the graph executor's immutable empty context).
     *
     * @param endUserFields end frame {@code user_fields}
     * @param run workflow run, may be null
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    private void updateOutputGlobalVariablesForRequest(Map<String, Object> endUserFields, WorkflowRun run) {
        if (run == null) {
            return;
        }
        Map<String, Object> runtimeContext = run.getRuntimeContext();
        if (runtimeContext == null || !runtimeContext.containsKey(REQUEST_VARIABLES)
                || !(runtimeContext.get(REQUEST_VARIABLES) instanceof Map<?, ?> rvRaw)) {
            return;
        }
        Map<String, Object> requestVariables = (Map<String, Object>) rvRaw;
        boolean updated = false;
        for (Map.Entry<String, Object> entry : endUserFields.entrySet()) {
            if (entry.getKey() != null && requestVariables.containsKey(entry.getKey())) {
                requestVariables.put(entry.getKey(), entry.getValue());
                updated = true;
            }
        }
        if (updated) {
            runtimeContext.put(REQUEST_VARIABLES, requestVariables);
        }
    }

    /**
     * Python {@code _sync_request_variables} parity ({@code workflow_handler.py:1907-1935}) — on
     * stream finish, overlay the workflow instance's {@code request_variables} onto the
     * controller globals and publish REQUEST_VARIABLES; no-op when the instance context carries
     * none.
     *
     * @param run workflow run, may be null
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    private void syncRequestVariables(WorkflowRun run) {
        if (run == null) {
            return;
        }
        Map<String, Object> runtimeContext = run.getRuntimeContext();
        if (runtimeContext == null
                || !(runtimeContext.get(REQUEST_VARIABLES) instanceof Map<?, ?> rvRaw)) {
            return;
        }
        Map<String, Object> requestVariables = (Map<String, Object>) rvRaw;
        Object rawController = getContextManager().getGlobalVariables(
                WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, null);
        Map<String, Object> controllerVars = rawController instanceof Map<?, ?> cvRaw
                ? new LinkedHashMap<>((Map<String, Object>) cvRaw) : new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : controllerVars.entrySet()) {
            if (requestVariables.containsKey(entry.getKey())) {
                entry.setValue(requestVariables.get(entry.getKey()));
            }
        }
        getContextManager().setGlobalVariables(
                WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, controllerVars);
        getContextManager().setGlobalVariables(REQUEST_VARIABLES, requestVariables);
    }

    private boolean isIntermediateFrame(Object item) {
        FrameView frame = FrameView.of(item);
        return frame.code() == 7000;
    }

    private Message createError(String message, Task task) {
        Map<String, Object> runtimeData = new LinkedHashMap<>();
        runtimeData.put("success", false);
        runtimeData.put("error", message);
        runtimeData.put("task_id", task.getId());
        runtimeData.put("workflow_id", task.workflowId().orElse(null));
        return new Message(MessageType.WORKFLOW_FAILED, message, runtimeData, null);
    }

    private static String conversationIdOf(Task task) {
        Object id = task.getInputData().get("conversation_id");
        return id == null ? "" : String.valueOf(id);
    }

    private static Map<String, Object> filterNone(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (source == null) {
            return result;
        }
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            if (entry.getValue() != null) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Collections.emptyMap();
    }

    /**
     * Normalized view of a stream frame — either a {@code StreamData} carrier or a §3-engine
     * CustomSchema map ({@code type} key + {@code data} payload).
     *
     * @since 0.1.1
     */
    public static final class FrameView {
        private final String type;
        private final int code;
        private final Map<String, Object> data;
        private final String executionId;
        private final String msg;

        private FrameView(String type, int code, Map<String, Object> data, String executionId, String msg) {
            this.type = type;
            this.code = code;
            this.data = data;
            this.executionId = executionId;
            this.msg = msg;
        }

        /**
         * Build a frame view from any accepted frame shape.
         *
         * @param item frame
         * @return normalized view
         * @since 0.1.1
         */
        @SuppressWarnings("unchecked")
        public static FrameView of(Object item) {
            if (item instanceof StreamData streamData) {
                Map<String, Object> data = new LinkedHashMap<>();
                if (streamData.getData() instanceof Map<?, ?> map) {
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        data.put(String.valueOf(entry.getKey()), entry.getValue());
                    }
                }
                return new FrameView(null, streamData.getCode(), data,
                        streamData.getExecutionId(), streamData.getMsg());
            }
            if (item instanceof Map<?, ?> map) {
                Map<String, Object> m = (Map<String, Object>) map;
                Object type = m.get("type");
                Map<String, Object> dataMap = new LinkedHashMap<>();
                if (m.get("data") instanceof Map<?, ?> dm) {
                    for (Map.Entry<?, ?> entry : dm.entrySet()) {
                        dataMap.put(String.valueOf(entry.getKey()), entry.getValue());
                    }
                }
                Object code = m.get("code");
                int codeValue = code instanceof Number number ? number.intValue()
                        : ("workflow_end".equals(type) ? 0
                        : ("message_end".equals(type) ? 5000 : 1000));
                return new FrameView(type == null ? null : String.valueOf(type), codeValue,
                        dataMap,
                        m.get("execution_id") == null ? null : String.valueOf(m.get("execution_id")),
                        m.get("msg") == null ? null : String.valueOf(m.get("msg")));
            }
            return new FrameView(null, 1000, new LinkedHashMap<>(), null, null);
        }

        /**
         * type.
         *
         * @return map-frame type or {@code null}
         * @since 0.1.1
         */
        public String type() {
            return type;
        }

        /**
         * code.
         *
         * @return protocol code
         * @since 0.1.1
         */
        public int code() {
            return code;
        }

        /**
         * data.
         *
         * @return payload map, never null
         * @since 0.1.1
         */
        public Map<String, Object> data() {
            return data;
        }

        /**
         * executionId.
         *
         * @return execution id, may be null
         * @since 0.1.1
         */
        public String executionId() {
            return executionId;
        }

        /**
         * msg.
         *
         * @return msg label, may be null
         * @since 0.1.1
         */
        public String msg() {
            return msg;
        }

        /**
         * Whether this is a workflow end frame (map {@code workflow_end} / code 0 with end node).
         *
         * @return true for end frames
         * @since 0.1.1
         */
        public boolean isWorkflowEnd() {
            return "workflow_end".equals(type)
                    || (code == 0 && WORKFLOW_END_TYPE.equals(nodeType().orElse(null)));
        }

        /**
         * Whether this is the executor's questioner-interrupt signal frame.
         *
         * @return true for interrupt signals
         * @since 0.1.1
         */
        public boolean isInterruptSignal() {
            return INTERRUPT_FRAME_TYPE.equals(type);
        }

        /**
         * Whether this is a message-end frame.
         *
         * @return true for message-end frames
         * @since 0.1.1
         */
        public boolean isMessageEnd() {
            return "message_end".equals(type) || "message_end".equals(msg);
        }

        /**
         * nodeType from the payload.
         *
         * @return node type or empty
         * @since 0.1.1
         */
        public Optional<String> nodeType() {
            Object nodeType = data.get("node_type");
            return nodeType == null ? Optional.empty() : Optional.of(String.valueOf(nodeType));
        }
    }
}
