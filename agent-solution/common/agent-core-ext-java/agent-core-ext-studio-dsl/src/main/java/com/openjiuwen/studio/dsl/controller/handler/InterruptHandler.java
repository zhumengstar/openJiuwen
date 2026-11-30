/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.handler;

import com.openjiuwen.studio.dsl.controller.common.Message;
import com.openjiuwen.studio.dsl.controller.common.MessageSubType;
import com.openjiuwen.studio.dsl.controller.common.MessageType;
import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.TaskSubType;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Handler for {@code WORKFLOW_INTERRUPT} tasks (plugin_param_miss / plugin_call_confirm rules).
 *
 * <p>The Python oracle does not register a handler for this task type either (its dispatch
 * returns a bare error string), but this port surfaces the error string as a frame directly to
 * the client — a silent no-op from the user's perspective. This handler converts the interrupt
 * task back into a {@code WORKFLOW_INTERRUPT} message, so
 * {@code ControllerMode.handleWorkflowInterrupt} terminates the run and the controller streams
 * the interrupt to the client (W7 fix).</p>
 *
 * @since 0.1.1
 */
public class InterruptHandler extends BaseHandler {
    /**
     * Python {@code BaseHandler(context_manager)} parity.
     *
     * @param contextManager context manager
     * @since 0.1.1
     */
    public InterruptHandler(ContextManager contextManager) {
        super(contextManager);
    }

    /**
     * Sync handling — same conversion as the stream path.
     *
     * @param task task
     * @param context context map
     * @return interrupt message
     * @since 0.1.1
     */
    @Override
    public Message handle(Task task, Map<String, Object> context) {
        return createInterruptMessage(task);
    }

    /**
     * Stream handling — single interrupt message.
     *
     * @param task task
     * @return interrupt message iterator
     * @since 0.1.1
     */
    @Override
    public Iterator<Object> astreamHandle(Task task) {
        return List.<Object>of(createInterruptMessage(task)).iterator();
    }

    private static Message createInterruptMessage(Task task) {
        Map<String, Object> inputData = task.getInputData();
        MessageSubType subType = task.getSubTaskType() == TaskSubType.ASK_USER_FOR_PARAM
                ? MessageSubType.PLUGIN_PARAM_MISS
                : MessageSubType.PLUGIN_CALL_CONFIRM;
        Map<String, Object> runtimeData = new LinkedHashMap<>();
        runtimeData.put("task_id", task.getId());
        copyIfPresent(runtimeData, inputData, "plugin_name");
        copyIfPresent(runtimeData, inputData, "missing_params");
        copyIfPresent(runtimeData, inputData, "plugin_params");
        copyIfPresent(runtimeData, inputData, "workflow_id");
        Object message = inputData.get("message");
        return new Message(MessageType.WORKFLOW_INTERRUPT,
                message == null ? "需要用户补充信息" : message, runtimeData, subType);
    }

    private static void copyIfPresent(Map<String, Object> target, Map<String, Object> source, String key) {
        Object value = source.get(key);
        if (value != null) {
            target.put(key, value);
        }
    }
}
