/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.dispatch;

import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.TaskExecution;
import com.openjiuwen.studio.dsl.controller.common.TaskType;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.handler.BaseHandler;
import com.openjiuwen.studio.dsl.controller.handler.ExtractParamsQuestioner;
import com.openjiuwen.studio.dsl.controller.handler.InterruptHandler;
import com.openjiuwen.studio.dsl.controller.handler.McpHandler;
import com.openjiuwen.studio.dsl.controller.handler.PluginHandler;
import com.openjiuwen.studio.dsl.controller.handler.WorkflowHandler;
import com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Task dispatcher of the controller, mirroring the Python
 * {@code jiuwen/controller/task_dispatcher/task_dispatcher.py:TaskDispatcher} — resolves the
 * handler for a task type and produces a {@link TaskExecution} record.
 *
 * @since 0.1.1
 */
public class TaskDispatcher {
    private final ContextManager contextManager;
    private final Map<TaskType, BaseHandler> handlers = new LinkedHashMap<>();
    private final Map<TaskType, Integer> handlerStats = new LinkedHashMap<>();
    private int dispatchCount;

    /**
     * Python {@code TaskDispatcher(context_manager)} parity — without a workflow executor,
     * workflow tasks fail at execution time with a clear error.
     *
     * @param contextManager context manager
     * @since 0.1.1
     */
    public TaskDispatcher(ContextManager contextManager) {
        this(contextManager, null);
    }

    /**
     * TaskDispatcher with a host-wired workflow executor.
     *
     * @param contextManager context manager
     * @param workflowExecutor workflow executor, may be null
     * @since 0.1.1
     */
    public TaskDispatcher(ContextManager contextManager,
            com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor workflowExecutor) {
        this(contextManager, workflowExecutor, null);
    }

    /**
     * TaskDispatcher with a host-wired workflow executor and the parameter-extraction LLM.
     * Wiring the questioner is what lets the second-round answer to a missing-param
     * CONTROLLER_ASK reach {@code ExtractParamsQuestioner.invoke} — without it the handler
     * re-asks the same rule question every round (#440).
     *
     * @param contextManager context manager
     * @param workflowExecutor workflow executor, may be null
     * @param paramExtractionLlm LLM invoker for {@link ExtractParamsQuestioner}, may be null
     *        (rule-based questions only)
     * @since 0.1.3
     */
    public TaskDispatcher(ContextManager contextManager,
            com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor workflowExecutor,
            ExtractParamsQuestioner.ModelInvoker paramExtractionLlm) {
        this.contextManager = contextManager;
        initializeHandlers(workflowExecutor, paramExtractionLlm);
    }

    /**
     * Python {@code register_handler} parity.
     *
     * @param taskType task type
     * @param handler handler
     * @since 0.1.1
     */
    public void registerHandler(TaskType taskType, BaseHandler handler) {
        handlers.put(taskType, handler);
        handlerStats.put(taskType, 0);
    }

    /**
     * Python {@code get_handler_for_task} parity.
     *
     * @param task task
     * @return handler or {@code null}
     * @since 0.1.1
     */
    public BaseHandler getHandlerForTask(Task task) {
        return handlers.get(task.getTaskType());
    }

    /**
     * Python {@code dispatch} parity — returns a {@link TaskExecution} or an error string when
     * no handler is registered.
     *
     * @param task task
     * @return task execution record or error string
     * @since 0.1.1
     */
    public Object dispatch(Task task) {
        dispatchCount++;
        BaseHandler handler = getHandlerForTask(task);
        if (handler == null) {
            return "No handler found for task type: " + task.getTaskType();
        }
        handlerStats.put(task.getTaskType(), handlerStats.getOrDefault(task.getTaskType(), 0) + 1);
        return new TaskExecution<>(task, handler);
    }

    /**
     * Python {@code get_stats} parity.
     *
     * @return dispatch statistics
     * @since 0.1.1
     */
    public Map<String, Object> getStats() {
        Map<String, Object> handlerTypeStats = new LinkedHashMap<>();
        // D-20 已知偏差:oracle str(task_type).split(".")[0] 在 Python 枚举上恒得 "TaskType"
        // (所有类型归并一键);Java 枚举 toString() 无点号,按任务类型分组更有信息量 —
        // 不复刻 Python 怪癖,如需逐键对齐另行裁决
        for (Map.Entry<TaskType, Integer> entry : handlerStats.entrySet()) {
            String handlerType = String.valueOf(entry.getKey()).split("\\.")[0];
            Object existing = handlerTypeStats.get(handlerType);
            int base = existing instanceof Integer count ? count : 0;
            handlerTypeStats.put(handlerType, base + entry.getValue());
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("total_dispatched", dispatchCount);
        stats.put("by_task_type", new LinkedHashMap<>(handlerStats));
        stats.put("by_handler_type", handlerTypeStats);
        return stats;
    }

    private void initializeHandlers(ControllerWorkflowExecutor workflowExecutor,
            ExtractParamsQuestioner.ModelInvoker paramExtractionLlm) {
        WorkflowHandler workflowHandler = new WorkflowHandler(contextManager, workflowExecutor);
        if (paramExtractionLlm != null) {
            workflowHandler.setExtractParams(
                    new ExtractParamsQuestioner(paramExtractionLlm, contextManager));
        }
        PluginHandler pluginHandler = new PluginHandler(contextManager);
        McpHandler mcpHandler = new McpHandler(contextManager);
        InterruptHandler interruptHandler = new InterruptHandler(contextManager);
        registerHandler(TaskType.WORKFLOW_START, workflowHandler);
        registerHandler(TaskType.WORKFLOW_RESUME, workflowHandler);
        registerHandler(TaskType.WORKFLOW_COMPLETION, workflowHandler);
        registerHandler(TaskType.WORKFLOW_MESSAGE, workflowHandler);
        registerHandler(TaskType.WORKFLOW_INTERRUPT, interruptHandler);
        registerHandler(TaskType.PLUGIN_START, pluginHandler);
        registerHandler(TaskType.MCP_START, mcpHandler);
    }
}
