/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.planner;

import com.openjiuwen.studio.dsl.controller.common.Message;
import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.TaskSubType;
import com.openjiuwen.studio.dsl.controller.common.TaskType;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Task planner base class, mirroring the Python
 * {@code jiuwen/controller/task_planner/task_planner.py:TaskPlanner}.
 *
 * @since 0.1.1
 */
public abstract class TaskPlanner {
    private final ContextManager contextManager;
    private final ControllerConfig planConfig;
    private final String taskId;

    /**
     * Python {@code TaskPlanner(plan_config, llm, plugins, workflows, context_manager, task_id)}
     * parity.
     *
     * @param contextManager context manager
     * @param planConfig controller config
     * @param taskId task id
     * @since 0.1.1
     */
    protected TaskPlanner(ContextManager contextManager, ControllerConfig planConfig, String taskId) {
        this.contextManager = contextManager;
        this.planConfig = planConfig;
        this.taskId = taskId;
    }

    /**
     * Python {@code TaskPlanner.is_final_output} parity.
     *
     * @param message message
     * @return whether the message is a final output
     * @since 0.1.1
     */
    public static boolean isFinalOutput(Message message) {
        if (message.isWorkflowCompletion()) {
            return true;
        }
        if (message.isPluginParamMiss() || message.isPluginCallConfirm()) {
            return false;
        }
        return false;
    }

    /**
     * Python {@code TaskPlanner.create_task_for_message} parity.
     *
     * @param message message
     * @return created task or empty
     * @since 0.1.1
     */
    public static Optional<Task> createTaskForMessage(Message message) {
        if (message.isPluginParamMiss()) {
            Map<String, Object> inputData = new LinkedHashMap<>();
            inputData.put("plugin_name", message.getRuntimeData().get("plugin_name"));
            inputData.put("param_name", message.getRuntimeData().get("param_name"));
            inputData.put("param_desc", message.getRuntimeData().get("param_desc"));
            inputData.put("original_message", message);
            return Optional.of(new Task(TaskType.WORKFLOW_INTERRUPT, inputData, null, null, null, null, null,
                    TaskSubType.ASK_USER_FOR_PARAM, false));
        }
        if (message.isPluginCallConfirm()) {
            Map<String, Object> inputData = new LinkedHashMap<>();
            inputData.put("plugin_name", message.getRuntimeData().get("plugin_name"));
            inputData.put("function_name", message.getRuntimeData().get("function_name"));
            inputData.put("arguments", message.getRuntimeData().get("arguments"));
            inputData.put("original_message", message);
            return Optional.of(new Task(TaskType.WORKFLOW_INTERRUPT, inputData, null, null, null, null, null,
                    TaskSubType.ASK_USER_FOR_CONFIRM, false));
        }
        return Optional.empty();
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
     * planConfig.
     *
     * @return controller config
     * @since 0.1.1
     */
    public ControllerConfig getPlanConfig() {
        return planConfig;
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
     * Python {@code plan} abstract parity — sync planning entry.
     *
     * @param message input message
     * @return planned message, task or {@code null}
     * @since 0.1.1
     */
    public abstract Object plan(Message message);

    /**
     * Python {@code stream} abstract parity — returns the first planned item (the Python
     * generator yields one result and returns).
     *
     * @param message input message
     * @return planned message, task or {@code null}
     * @since 0.1.1
     */
    public abstract Object stream(Message message);

    /**
     * Python {@code reset} parity — resets planner state.
     *
     * @since 0.1.1
     */
    public void reset() {
        contextManager.resetControllerContext();
    }

    /**
     * Python {@code task_planner.task_queue} parity — the planner's task queue. Defaults to
     * empty; controller planners return their queue.
     *
     * @return task queue or empty
     * @since 0.1.1
     */
    public Optional<TaskQueue> getTaskQueue() {
        return Optional.empty();
    }
}
