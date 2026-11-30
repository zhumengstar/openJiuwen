/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.dispatch;

import com.openjiuwen.studio.dsl.controller.common.Message;
import com.openjiuwen.studio.dsl.controller.common.MessageType;
import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.TaskExecution;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.handler.BaseHandler;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Task executor of the controller, mirroring the Python
 * {@code jiuwen/controller/task_executor/task_executor.py:TaskExecutor} — validates execution
 * preconditions and streams the dispatched handler's output.
 *
 * @since 0.1.1
 */
public class TaskExecutor {
    private final ContextManager contextManager;

    /**
     * Python {@code TaskExecutor(workflows, llm, context_manager)} parity (workflows/llm are
     * resolved per-dispatch in this port).
     *
     * @param contextManager context manager
     * @since 0.1.1
     */
    public TaskExecutor(ContextManager contextManager) {
        this.contextManager = contextManager;
    }

    /**
     * Python {@code _create_error_message} parity.
     *
     * @param task task
     * @param errorMsg error message
     * @return WORKFLOW_INTERRUPT error message
     * @since 0.1.1
     */
    public static Message createErrorMessage(Task task, String errorMsg) {
        Map<String, Object> runtimeData = new LinkedHashMap<>();
        runtimeData.put("success", false);
        runtimeData.put("error", errorMsg);
        runtimeData.put("task_id", task.getId());
        runtimeData.put("workflow_id", task.workflowId().orElse(null));
        return new Message(MessageType.WORKFLOW_INTERRUPT,
                "任务执行失败: " + errorMsg, runtimeData, null);
    }

    /**
     * Python {@code execute} parity — sync execution collects stream results and returns the
     * last chunk.
     *
     * @param taskExecution task execution record
     * @return last stream chunk, error message or {@code null}
     * @since 0.1.1
     */
    public Object execute(TaskExecution<BaseHandler> taskExecution) {
        Task task = taskExecution.getTask();
        BaseHandler handler = taskExecution.getHandler();
        Optional<Message> validationResult = validateExecution(task, handler);
        if (validationResult.isPresent()) {
            return validationResult.get();
        }
        Iterator<Object> it = handler.astreamHandle(task);
        List<Object> results = new ArrayList<>();
        while (it.hasNext()) {
            results.add(it.next());
        }
        if (results.isEmpty()) {
            // ③-8 已知偏差:oracle 该分支用 MessageType.SYSTEM——但 oracle 枚举无此成员,
            // 实际 AttributeError 被吞返回 None(坏路径);Java 产 USER_INPUT 消息,两侧皆非
            // 正常路径且本模块无调用方,不对齐
            return new Message(MessageType.USER_INPUT, "任务执行未返回任何结果",
                    Map.of("success", true, "task_id", task.getId()), null);
        }
        return results.get(results.size() - 1);
    }

    /**
     * Python {@code stream_execute} parity — validates, then streams the handler's chunks;
     * exceptions propagate (Python re-raises after logging).
     *
     * @param taskExecution task execution record
     * @return chunk iterator
     * @since 0.1.1
     */
    public Iterator<Object> streamExecute(TaskExecution<BaseHandler> taskExecution) {
        Task task = taskExecution.getTask();
        BaseHandler handler = taskExecution.getHandler();
        Optional<Message> validationResult = validateExecution(task, handler);
        if (validationResult.isPresent()) {
            return List.<Object>of(validationResult.get()).iterator();
        }
        return handler.astreamHandle(task);
    }

    /**
     * Python {@code _validate_execution} parity.
     *
     * @param task task
     * @param handler handler
     * @return error message, or empty when validation passes
     * @since 0.1.1
     */
    public Optional<Message> validateExecution(Task task, BaseHandler handler) {
        if (handler == null) {
            String errorMsg = "No handler available for task: " + task.getId();
            return Optional.of(createErrorMessage(task, errorMsg));
        }
        return Optional.empty();
    }
}
