/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller;

import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.ControllerExecutionException;
import com.openjiuwen.studio.dsl.controller.common.ControllerReasonCode;
import com.openjiuwen.studio.dsl.controller.common.Message;
import com.openjiuwen.studio.dsl.controller.common.MessageConverter;
import com.openjiuwen.studio.dsl.controller.common.MessageSubType;
import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.TaskExecution;
import com.openjiuwen.studio.dsl.controller.common.TaskSubType;
import com.openjiuwen.studio.dsl.controller.common.TaskType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowConstants;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.dispatch.TaskDispatcher;
import com.openjiuwen.studio.dsl.controller.dispatch.TaskExecutor;
import com.openjiuwen.studio.dsl.controller.handler.BaseHandler;
import com.openjiuwen.studio.dsl.controller.handler.ExtractParamsQuestioner;
import com.openjiuwen.studio.dsl.controller.planner.ControllerPlanner;
import com.openjiuwen.studio.dsl.controller.planner.TaskPlanner;
import com.openjiuwen.studio.dsl.controller.stream.StreamDataFactory;
import com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Controller mode — the core task-driven loop of the controller agent, mirroring the Python
 * {@code jiuwen/controller/agent/control_mode/control_mode.py:ControllerMode} and its
 * {@code _stream_task_loop} state machine:
 *
 * <pre>
 *   INIT (9000 START) → PLAN → Task/Message split
 *     ├─ non-Task → 7000 intermediate (+10000 if task end) → return
 *     ├─ AGENT_HANDOFF → 14000 handoff frame → return
 *     └─ DISPATCH (GENERAL dedup count) → EXECUTE
 *          └─ completion (WaitUserInput→terminate / Terminal→13000+all-completed / Continue)
 *             └─ interrupt (mark pending; ask sub types → terminate + question stream)
 *             └─ message (yield stream; action/terminate)
 *          → terminate → 7000 + 15000 → return
 *          → task end → 10000 → return
 *          → last message → next iteration
 *   max iterations → end workflow → ERROR(WORKFLOW_REACH_MAX_ITERATION) + 10000
 * </pre>
 *
 * @since 0.1.1
 */
public class ControllerMode {
    private final ContextManager contextManager;
    private final ControllerConfig planConfig;
    private final String taskId;
    private final int maxTaskIterations;
    private final ControllerPlanner taskPlanner;
    private final TaskDispatcher taskDispatcher;
    private final TaskExecutor taskExecutor;
    private final TaskQueueView taskQueue;

    private boolean terminate;
    private boolean taskEnd;

    /**
     * Python {@code ControllerMode(ControlModeConfig(**kwargs))} parity — the Java port wires
     * the planner/dispatcher/executor from the injected pieces.
     *
     * @param planConfig controller config
     * @param contextManager context manager
     * @param llm host LLM invoker (intent detection and missing-parameter extraction), may be null
     * @param workflowExecutor workflow executor (host-injected)
     * @since 0.1.1
     */
    public ControllerMode(ControllerConfig planConfig, ContextManager contextManager,
            IntentDetectionLlmDetector.ModelInvoker llm, ControllerWorkflowExecutor workflowExecutor) {
        this.planConfig = planConfig;
        this.contextManager = contextManager;
        this.taskId = planConfig == null ? "task" : planConfig.getTaskId();
        this.maxTaskIterations = planConfig == null ? 20 : planConfig.getMaxIterations();
        this.taskPlanner = new ControllerPlanner(planConfig, llm, contextManager, taskId,
                workflowExecutor);
        this.taskDispatcher = llm == null
                ? new TaskDispatcher(contextManager, workflowExecutor)
                : new TaskDispatcher(contextManager, workflowExecutor,
                        adaptParamExtractionInvoker(llm));
        this.taskExecutor = new TaskExecutor(contextManager);
        this.taskQueue = new TaskQueueView(taskPlanner);
        initGlobalVariables();
    }

    /**
     * Adapt the intent-detection {@code (messages) -> String} invoker to the
     * {@code (systemPrompt, userPrompt) -> String} surface the missing-parameter questioner
     * expects, so the same host LLM serves both (#440: the questioner was never wired, so
     * second-round answers to a CONTROLLER_ASK were dropped).
     *
     * @param llm intent-detection LLM invoker, must not be null (callers branch on null)
     * @return parameter-extraction invoker, never null
     */
    private static ExtractParamsQuestioner.ModelInvoker adaptParamExtractionInvoker(
            IntentDetectionLlmDetector.ModelInvoker llm) {
        return (systemPrompt, userPrompt) -> {
            List<BaseMessage> messages = new ArrayList<>(2);
            if (systemPrompt != null && !systemPrompt.isBlank()) {
                messages.add(new SystemMessage(systemPrompt));
            }
            messages.add(new UserMessage(userPrompt));
            return llm.invoke(messages);
        };
    }

    private void initGlobalVariables() {
        if (planConfig == null || planConfig.getGlobalVariables() == null
                || planConfig.getGlobalVariables().isEmpty()) {
            return;
        }
        if (contextManager.getGlobalVariables(
                WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, null) != null) {
            return;
        }
        Map<String, Object> globalVariables = new LinkedHashMap<>();
        for (Map<String, Object> variableItem : planConfig.getGlobalVariables()) {
            Object name = variableItem.get("name");
            if (name != null && !String.valueOf(name).isEmpty()) {
                globalVariables.put(String.valueOf(name), variableItem.get("default"));
            }
        }
        contextManager.setGlobalVariables(
                WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, globalVariables);
    }

    /**
     * Python {@code stream(**kwargs)} parity — creates the user input message and runs the task
     * loop; exceptions surface as an ERROR frame (Python parity) and set task end.
     *
     * @param query user query
     * @param runtimeData runtime data map (prompt_info, plugins, workflows, contexts,
     *        runtime_context, ...)
     * @return stream frame iterator
     * @since 0.1.1
     */
    @SuppressWarnings("java:S2221") // Python parity：运行时异常须转 ERROR 帧而非逃逸出流（见 catch 注释）
    public Iterator<Object> stream(String query, Map<String, Object> runtimeData) {
        // per-run state: terminate/taskEnd from a previous run must not leak into the next one
        // (Python parity: fresh state per stream call). Note the controller context (taskEnd /
        // start-workflow flags) is deliberately NOT reset here — planner-marked task end must
        // survive within a run; hosts that reuse this instance across requests (the demo bridge)
        // reset the member state themselves between requests.
        this.terminate = false;
        this.taskEnd = false;
        // W10: 每次 stream()（一轮用户输入）给一次全新的迭代预算。Python oracle 的
        // global_iteration_count 跨 run 累计、从不重置 — 复用同一 ControllerAgent 的多轮
        // 对话累计达到 maxIterations 后，后续每轮第一次迭代即误报"可能存在循环依赖"。
        // 每轮重置只影响预算，不影响 processed_workflow_names 的去重语义。
        contextManager.getControllerContext().setGlobalIterationCount(0);
        Map<String, Object> runtime = new LinkedHashMap<>();
        if (runtimeData != null) {
            runtime.putAll(runtimeData);
        }
        runtime.putIfAbsent("task_id", taskId);
        runtime.putIfAbsent("session", runtimeData == null ? null : runtimeData.get("session"));

        Message message = MessageConverter.createUserInputMessage(query, runtime);
        try {
            return streamTaskLoop(message);
        } catch (ControllerExecutionException e) {
            // oracle JiuWenBaseException 分支:code=e.error_code, message=e.message(自身文案)
            this.taskEnd = true;
            return List.<Object>of(StreamDataFactory.error(taskId, e.getCode(),
                    e.getMessage(), "控制器")).iterator();
        } catch (RuntimeException e) {
            // oracle else 分支:无 code 键,只有 message/node_name
            this.taskEnd = true;
            return List.<Object>of(StreamDataFactory.errorNoCode(taskId,
                    "task_id: " + taskId + "| 控制器流式执行失败: " + e.getMessage(),
                    "控制器")).iterator();
        }
    }

    /**
     * Python {@code _stream_task_loop} parity — the full task-driven loop; collects the frame
     * sequence into an iterator (the Python async generator yields the same sequence).
     *
     * @param initialMessage initial user input message
     * @return frame iterator
     * @since 0.1.1
     */
    public Iterator<Object> streamTaskLoop(Message initialMessage) {
        List<Object> frames = new ArrayList<>();
        Message currentMessage = initialMessage;
        int iterations = contextManager.getControllerContext().getGlobalIterationCount();

        if (!contextManager.isStartWorkflowExecuted()) {
            frames.add(StreamDataFactory.taskStart(taskId));
        }
        while (iterations < maxTaskIterations) {
            Object plannerProduct = taskPlanner.stream(currentMessage);
            // C-3: addTask 后无条件进入 drainTaskQueue(oracle stream_plan_task 排空语义,
            // 含中断恢复与 task_should_end 提前返回;队列 completed-dedup 丢弃重请求任务时
            // 回退 planner 产出,匹配 oracle add_task-then-run)
            if (plannerProduct instanceof Task plannerTask) {
                taskQueue.addTask(plannerTask);
            }
            // C-3: oracle stream_plan_task — planner 产出后**无条件**排空 pending 队列:
            // planner 无任务(如 WORKFLOW_COMPLETION 后 shouldWaitForInterruptWorkflow)时,
            // 中断栈里的待恢复工作流由此弹出,而不是直接结束本轮。
            Optional<Task> drained = drainTaskQueue();
            Task finalTask;
            if (drained.isPresent()) {
                finalTask = drained.get();
            } else if (plannerProduct instanceof Task plannerTask) {
                // C-3 completed-dedup 兜底: addTask 对同 workflowId 已 COMPLETED 的任务
                // 直接丢弃(TaskQueue dedup)——排空为空时回退 planner 产出照常派发,
                // 匹配 oracle add_task append 后照常执行的语义(否则重请求只剩 7000 帧)。
                finalTask = plannerTask;
            } else {
                return finishNonTaskResult(plannerProduct, frames);
            }
            if (finalTask.getTaskType() == TaskType.AGENT_HANDOFF) {
                frames.addAll(handleHandoffTask(finalTask));
                return frames.iterator();
            }
            Optional<TaskExecution<BaseHandler>> handlerExecution = dispatch(finalTask, frames);
            if (handlerExecution.isEmpty()) {
                return frames.iterator();
            }
            TaskExecution<BaseHandler> execution = handlerExecution.get();
            if (countGeneralWorkflowIteration(execution)) {
                iterations++;
            }
            frames.addAll(processTaskExecution(execution, initialMessage));
            currentMessage = execution.getLastMessage();
            Optional<Iterator<Object>> terminal = finishTaskLoop(currentMessage, frames);
            if (terminal.isPresent()) {
                return terminal.get();
            }
        }
        // max iterations — run end workflow, then surface the max-iteration error
        frames.addAll(executeEndWorkflowAndReturnMaxIterationsError(currentMessage));
        return frames.iterator();
    }

    /**
     * Python {@code TaskPlanner.stream_plan_task} queue-drain parity ({@code task_planner.py:194-241}):
     * pop the pending tail; the {@code task_should_end && workflow_name_mismatch} task is still
     * executed (oracle yields it then returns); a restored workflow task gets its
     * query/workflow_req_params refreshed from the context manager; Controller mode drains
     * exactly one task per call (oracle breaks after the first yield).
     *
     * @return 排空得到的一个待执行任务;队列为空或取不出任务时返回 {@code Optional.empty()}
     */
    private Optional<Task> drainTaskQueue() {
        if (taskQueue.isPendingTaskEmpty()) {
            return Optional.empty();
        }
        Task next = taskQueue.getNextTask().orElse(null);
        if (next == null) {
            return Optional.empty();
        }
        boolean isWorkflowTask = next.isWorkflowTask();
        Optional<WorkflowContext> endWorkflowContext = contextManager.getEndWorkflowContexts();
        boolean workflowNameMismatch = endWorkflowContext.isEmpty() || !isWorkflowTask
                || !java.util.Objects.equals(workflowNameOf(next).orElse(null),
                        endWorkflowContext.get().getWorkflowName());
        if (!(isWorkflowTask && contextManager.isTaskEnd() && workflowNameMismatch)) {
            if (next.isRestored() && isWorkflowTask) {
                contextManager.addIntentToLatestUserMessage(workflowNameOf(next).orElse(null));
                next.getInputData().put(WorkflowConstants.QUERY, contextManager.getLatestUserContent());
                next.getInputData().put(WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY,
                        contextManager.getGlobalVariables(WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, null));
            }
        }
        return Optional.of(next);
    }

    private static Optional<String> workflowNameOf(Task task) {
        WorkflowContext workflowContext = task.getWorkflowContext();
        return workflowContext == null
                ? Optional.empty()
                : Optional.ofNullable(workflowContext.getWorkflowName());
    }

    private Iterator<Object> finishNonTaskResult(Object finalTaskOrMessage, List<Object> frames) {
        if (finalTaskOrMessage == null && contextManager.isTaskEnd()) {
            this.taskEnd = true;
            frames.add(StreamDataFactory.taskEnd(taskId));
            return frames.iterator();
        }
        frames.add(StreamDataFactory.intermediate(taskId, contextManager.getMessages()));
        return frames.iterator();
    }

    private Optional<TaskExecution<BaseHandler>> dispatch(Task finalTask, List<Object> frames) {
        Object dispatchResult = taskDispatcher.dispatch(finalTask);
        if (!(dispatchResult instanceof TaskExecution<?> taskExecution)) {
            frames.add(dispatchResult);
            return Optional.empty();
        }
        return Optional.of((TaskExecution<BaseHandler>) taskExecution);
    }

    private List<Object> processTaskExecution(TaskExecution<BaseHandler> handlerExecution,
            Message initialMessage) {
        handlerExecution.getTask().getInputData().put("conversation_id",
                conversationIdOf(initialMessage));
        return processTaskExecutionStreamingMessage(handlerExecution);
    }

    private Optional<Iterator<Object>> finishTaskLoop(Message currentMessage, List<Object> frames) {
        if (terminate) {
            frames.add(StreamDataFactory.intermediate(taskId, contextManager.getMessages()));
            frames.add(StreamDataFactory.interrupt(taskId));
            return Optional.of(frames.iterator());
        }
        if (taskEnd) {
            frames.add(StreamDataFactory.taskEnd(taskId));
            return Optional.of(frames.iterator());
        }
        if (currentMessage == null) {
            frames.add(StreamDataFactory.intermediate(taskId, contextManager.getMessages()));
            frames.add(StreamDataFactory.interrupt(taskId));
            return Optional.of(frames.iterator());
        }
        return Optional.empty();
    }

    private boolean countGeneralWorkflowIteration(TaskExecution<BaseHandler> taskExecution) {
        WorkflowContext wf = taskExecution.getTask().getWorkflowContext();
        if (wf == null || wf.getType() != WorkflowType.GENERAL) {
            return false;
        }
        java.util.Set<String> processedWorkflowNames =
                contextManager.getControllerContext().getProcessedWorkflowNames();
        if (processedWorkflowNames.contains(wf.getWorkflowName())) {
            return false;
        }
        contextManager.getControllerContext().setGlobalIterationCount(
                contextManager.getControllerContext().getGlobalIterationCount() + 1);
        processedWorkflowNames.add(wf.getWorkflowName());
        return true;
    }

    /**
     * Python {@code process_task_execution_streaming_message} parity — streams the dispatched
     * handler's chunks, classifying Message chunks through
     * {@link #handleControllerMessage}.
     *
     * @param taskExecution task execution record
     * @return output frames
     * @since 0.1.1
     */
    public List<Object> processTaskExecutionStreamingMessage(TaskExecution<BaseHandler> taskExecution) {
        List<Object> frames = new ArrayList<>();
        String taskExecutionId = taskExecution.getTask().getId();
        Object queryObj = taskExecution.getTask().getInputData().get("query");
        String query = queryObj == null ? "" : String.valueOf(queryObj);

        Iterator<Object> iterator = taskExecutor.streamExecute(taskExecution);
        while (iterator.hasNext()) {
            Object chunk = iterator.next();
            if (chunk instanceof Message message) {
                taskExecution.setLastMessage(message);
                frames.addAll(handleControllerMessage(message, taskExecutionId, query));
            } else {
                frames.add(chunk);
            }
        }
        return frames;
    }

    /**
     * Python {@code handle_controller_message} parity — routes completion / interrupt /
     * message messages to their handlers.
     *
     * @param message controller message
     * @param taskExecutionId executing task id
     * @param query user query
     * @return output frames
     * @since 0.1.1
     */
    public List<Object> handleControllerMessage(Message message, String taskExecutionId, String query) {
        if (message.isWorkflowCompletion()) {
            return handleWorkflowCompletion(message, taskExecutionId, query);
        }
        if (message.isWorkflowInterrupt()) {
            return handleWorkflowInterrupt(message, taskExecutionId);
        }
        if (message.isWorkflowMessage()) {
            return handleWorkflowMessage(message, taskExecutionId);
        }
        return List.of();
    }

    /**
     * Python {@code _handle_workflow_completion} parity — task completion bookkeeping plus the
     * action_after_completion tri-state (WaitUserInput → terminate; Terminal → 13000 +
     * terminate all; Continue → loop on).
     *
     * @param message completion message
     * @param taskExecutionId executing task id
     * @param query user query
     * @return output frames
     * @since 0.1.1
     */
    public List<Object> handleWorkflowCompletion(Message message, String taskExecutionId, String query) {
        List<Object> frames = new ArrayList<>();
        Object content = message.getContent();
        if (!(content instanceof Map<?, ?> contentMap)) {
            return frames;
        }
        Object workflowName = contentMap.get("workflow_name");
        Object workflowTypeValue = contentMap.get("workflow_type");
        String workflowNameStr = workflowName == null ? null : String.valueOf(workflowName);
        WorkflowType workflowType = toWorkflowType(workflowTypeValue);
        Optional<WorkflowContext> workflowContext = workflowNameStr == null
                ? Optional.empty()
                : contextManager.getWorkflowContextByNameAndType(workflowNameStr, workflowType);

        java.util.Set<String> processedWorkflowNames =
                contextManager.getControllerContext().getProcessedWorkflowNames();
        if (workflowType == WorkflowType.GENERAL && workflowNameStr != null
                && processedWorkflowNames.contains(workflowNameStr)) {
            processedWorkflowNames.remove(workflowNameStr);
        }

        taskQueue.markTaskCompleted(taskExecutionId);

        if (workflowContext.isPresent()
                && workflowContext.get().getActionAfterCompletion() == ActionAfterCompletionType.WAITING_USER_INPUT) {
            this.terminate = true;
        }
        if (workflowContext.isPresent()
                && workflowContext.get().getActionAfterCompletion() == ActionAfterCompletionType.TERMINATE) {
            terminateAllWorkflows();
            frames.add(StreamDataFactory.taskTerminated(taskId, query,
                    workflowContext.get().getCurrentNodeInfo(),
                    workflowContext.get().getWorkflowName()));
        }

        checkSpecialWorkflowCompletion(workflowNameStr, taskExecutionId);
        return frames;
    }

    /**
     * Python {@code _handle_workflow_interrupt} parity — mark pending; user-interaction sub
     * types set terminate and surface the controller question stream.
     *
     * @param message interrupt message
     * @param taskExecutionId executing task id
     * @return output frames
     * @since 0.1.1
     */
    public List<Object> handleWorkflowInterrupt(Message message, String taskExecutionId) {
        List<Object> frames = new ArrayList<>();
        taskQueue.markTaskPending(taskExecutionId);

        MessageSubType subType = message.getSubType();
        if (subType == MessageSubType.PLUGIN_CALL_CONFIRM
                || subType == MessageSubType.PLUGIN_PARAM_MISS
                || subType == MessageSubType.QUESTIONER_ASK
                || subType == MessageSubType.CONTROLLER_ASK) {
            this.terminate = true;
            if (subType == MessageSubType.CONTROLLER_ASK) {
                Object question = message.getContent() instanceof Map<?, ?> map
                        ? map.get("question") : null;
                if (question != null) {
                    frames.addAll(StreamDataFactory.questionStream(String.valueOf(question), taskId));
                }
            }
        }
        return frames;
    }

    /**
     * Python {@code _handle_workflow_message} parity — yield the message stream, then follow
     * the Continue / terminate / else-terminate action.
     *
     * @param message workflow message
     * @param taskExecutionId executing task id
     * @return output frames
     * @since 0.1.1
     */
    public List<Object> handleWorkflowMessage(Message message, String taskExecutionId) {
        List<Object> frames = new ArrayList<>();
        Object content = message.getContent();
        if (content instanceof Map<?, ?> map) {
            Object text = map.get("message");
            if (text != null) {
                frames.addAll(StreamDataFactory.messageStream(String.valueOf(text), taskId));
            }
            Object action = map.get("action");
            if (action instanceof String actionStr
                    && ActionAfterCompletionType.CONTINUE.getValue().equals(actionStr)) {
                return frames;
            }
            if (Boolean.TRUE.equals(map.get("terminate"))) {
                terminateAllWorkflows();
            } else {
                this.terminate = true;
            }
        }
        return frames;
    }

    /**
     * Python {@code _check_special_workflow_completion} parity — end-workflow completion ends
     * the whole task.
     *
     * @param workflowName completed workflow name
     * @param taskExecutionId executing task id
     * @since 0.1.1
     */
    public void checkSpecialWorkflowCompletion(String workflowName, String taskExecutionId) {
        Optional<WorkflowContext> endWorkflowContext = contextManager.getEndWorkflowContexts();
        if (contextManager.isEndWorkflowCompleted()
                || (endWorkflowContext.isPresent() && workflowName != null
                        && workflowName.equals(endWorkflowContext.get().getWorkflowName()))) {
            this.taskEnd = true;
            contextManager.markEndWorkflowCompleted();
        }
    }

    /**
     * Python {@code _terminate_all_workflows} parity.
     *
     * @since 0.1.1
     */
    public void terminateAllWorkflows() {
        contextManager.markAllWorkflowCompleted();
        taskQueue.markAllTasksCompleted();
        contextManager.markTaskEnd();
    }

    /**
     * Python {@code _handle_handoff_task} parity — 14000 handoff frame by sub task type.
     *
     * @param task handoff task
     * @return handoff frames
     * @since 0.1.1
     */
    public List<Object> handleHandoffTask(Task task) {
        if (task.getSubTaskType() == TaskSubType.HANDOFF_TO_CHILD) {
            return List.of(StreamDataFactory.handoff(task,
                    StreamDataFactory.HandoffType.AGENT_HANDOFF_TO_CHILD, taskId));
        }
        return List.of(StreamDataFactory.handoff(task,
                StreamDataFactory.HandoffType.AGENT_HANDOFF_TO_FATHER, taskId));
    }

    /**
     * Python {@code _execute_end_workflow_and_return_max_iterations_error} parity — run the end
     * workflow once, then surface the WORKFLOW_REACH_MAX_ITERATION error + 10000 finish.
     *
     * @param currentMessage current message
     * @return output frames
     * @since 0.1.1
     */
    public List<Object> executeEndWorkflowAndReturnMaxIterationsError(Message currentMessage) {
        List<Object> frames = new ArrayList<>();
        Optional<WorkflowContext> endWorkflowContext = contextManager.getEndWorkflowContexts();
        Object finalMessageContent = null;

        if (endWorkflowContext.isPresent()) {
            try {
                Optional<Task> endTaskOpt = taskPlanner.getRuleModule()
                        .createWorkflowStartTask(
                                currentMessage, endWorkflowContext.get().getWorkflowId(), WorkflowType.END);
                if (endTaskOpt.isPresent()) {
                    TaskExecution<BaseHandler> endTaskExecution =
                            (TaskExecution<BaseHandler>) taskDispatcher.dispatch(endTaskOpt.get());
                    frames.addAll(processTaskExecutionStreamingMessage(endTaskExecution));
                    Message finalMessage = endTaskExecution.getLastMessage();
                    finalMessageContent = finalMessage == null ? null : finalMessage.getContent();
                }
            } catch (IllegalArgumentException | IllegalStateException e) {
                // Python logs and continues to the error frames
            }
        }
        frames.add(StreamDataFactory.maxIterationError(taskId,
                "任务处理超出最大迭代次数，可能存在循环依赖", finalMessageContent,
                ControllerReasonCode.WORKFLOW_REACH_MAX_ITERATION.getCode()));
        frames.add(StreamDataFactory.maxIterationFinish(taskId,
                "任务处理超出最大迭代次数，可能存在循环依赖", finalMessageContent));
        this.taskEnd = true;
        return frames;
    }

    /**
     * Python {@code get_interrupted_workflow_state} parity.
     *
     * @return interrupted workflow state map
     * @since 0.1.1
     */
    public Map<String, Object> getInterruptedWorkflowState() {
        return contextManager.getInterruptedWorkflowStates();
    }

    /**
     * Python {@code get_task_end} parity.
     *
     * @return whether the task ended
     * @since 0.1.1
     */
    public boolean getTaskEnd() {
        return taskEnd;
    }

    /**
     * taskEnd.
     *
     * @return task end flag
     * @since 0.1.1
     */
    public boolean isTaskEnd() {
        return taskEnd;
    }

    /**
     * terminate.
     *
     * @return terminate flag
     * @since 0.1.1
     */
    public boolean isTerminate() {
        return terminate;
    }

    /**
     * taskPlanner.
     *
     * @return task planner
     * @since 0.1.1
     */
    public TaskPlanner getTaskPlanner() {
        return taskPlanner;
    }

    /**
     * taskId.
     *
     * @return task id
     * @since 0.1.1
     */
    public String getTaskId() {
        return taskId;
    }

    /**
     * contextManager.
     *
     * @return context manager
     * @since 0.1.1
     */
    public ContextManager getContextManager() {
        return contextManager;
    }

    /**
     * Python {@code update_controller_global_variables} parity ({@code agent.py:243-275}) —
     * back-fill the controller global variables into the request's
     * {@code workflow_req_params.global_variables} for keys that are missing/None/empty
     * (in-place on the request map, exactly like the oracle).
     *
     * @param runtimeData dispatch runtime data carrying {@code runtime_context}
     * @since 0.1.1
     */
    public void updateInputGlobalVariables(Map<String, Object> runtimeData) {
        if (!(runtimeData.get("runtime_context") instanceof Map<?, ?> rc)) {
            return;
        }
        if (!(rc.get("agent_workflow_context") instanceof Map<?, ?> awc)) {
            return;
        }
        if (!(awc.get(WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY) instanceof Map<?, ?> rp)) {
            return;
        }
        if (!(rp.get("global_variables") instanceof Map<?, ?> gv)) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> globalVariables = (Map<String, Object>) gv;
        if (!(contextManager.getGlobalVariables(
                WorkflowConstants.CONTROLLER_GLOBAL_VARIABLES_KEY, null) instanceof Map<?, ?> cv)) {
            return;
        }
        for (Map.Entry<?, ?> entry : cv.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object existing = globalVariables.get(key);
            if (!globalVariables.containsKey(key) || existing == null || "".equals(existing)) {
                globalVariables.put(key, entry.getValue());
            }
        }
    }

    private static String conversationIdOf(Message message) {
        Object runtimeContext = message.getRuntimeData().get("runtime_context");
        if (runtimeContext instanceof Map<?, ?> map) {
            Object conversationId = map.get("conversation_id");
            return conversationId == null ? "" : String.valueOf(conversationId);
        }
        return "";
    }

    /**
     * Resolve a workflow type from either a Number (oracle int value) or a String
     * ({@code String.valueOf(...)} producers) — W5: the completion message producer writes
     * {@code "3"}, the original consumer only accepted {@code Number}, silently dropping
     * INTENT/DEFAULT/START/END types to GENERAL (action_after_completion lost).
     *
     * @param workflowTypeValue raw workflow_type value
     * @return resolved workflow type, GENERAL when missing/unparseable
     * @since 0.1.1
     */
    private static WorkflowType toWorkflowType(Object workflowTypeValue) {
        if (workflowTypeValue instanceof Number number) {
            return WorkflowType.fromValue(number.intValue()).orElse(WorkflowType.GENERAL);
        }
        if (workflowTypeValue != null) {
            try {
                return WorkflowType.fromValue(Integer.parseInt(String.valueOf(workflowTypeValue).trim()))
                        .orElse(WorkflowType.GENERAL);
            } catch (NumberFormatException ignored) {
                // not numeric — fall through to GENERAL
            }
        }
        return WorkflowType.GENERAL;
    }

    /**
     * Task queue view over the planner's queue (Python
     * {@code self.task_planner.task_queue} parity).
     *
     * @since 0.1.1
     */
    private static final class TaskQueueView {
        private final ControllerPlanner planner;

        private TaskQueueView(ControllerPlanner planner) {
            this.planner = planner;
        }

        private void addTask(Task task) {
            planner.getTaskQueue().orElseThrow().addTask(task);
        }

        private Optional<Task> getNextTask() {
            return planner.getTaskQueue().orElseThrow().getNextTask();
        }

        private boolean isPendingTaskEmpty() {
            return planner.getTaskQueue().orElseThrow().isPendingTaskEmpty();
        }

        private void markTaskCompleted(String taskId) {
            planner.getTaskQueue().orElseThrow().markTaskCompleted(taskId);
        }

        private void markTaskPending(String taskId) {
            planner.getTaskQueue().orElseThrow().markTaskPending(taskId);
        }

        private void markAllTasksCompleted() {
            planner.getTaskQueue().orElseThrow().markAllTasksCompleted();
        }
    }
}
