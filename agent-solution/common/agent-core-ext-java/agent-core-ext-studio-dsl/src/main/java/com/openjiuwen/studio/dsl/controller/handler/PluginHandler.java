/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.handler;

import com.openjiuwen.studio.dsl.controller.common.Message;
import com.openjiuwen.studio.dsl.controller.common.MessageType;
import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.TaskType;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Plugin handler of the controller, mirroring the Python
 * {@code jiuwen/controller/task_executor/handler/plugin_handler.py:PluginHandler}.
 *
 * <p>v1 deviation: actual plugin invocation needs the §3 tool registry / plugin infra, which is
 * host-wired. This handler delegates to an optional {@link PluginInvoker} (host/test injected)
 * and produces an error message when none is wired — the Python handler's {@code handle} /
 * {@code astream_handle} structure (PLUGIN_START dispatch) is kept.</p>
 *
 * @since 0.1.1
 */
public class PluginHandler extends BaseHandler {
    private final PluginInvoker pluginInvoker;

    /**
     * Python {@code PluginHandler(context_manager)} parity.
     *
     * @param contextManager context manager
     * @since 0.1.1
     */
    public PluginHandler(ContextManager contextManager) {
        this(contextManager, null);
    }

    /**
     * PluginHandler with a host-wired invoker.
     *
     * @param contextManager context manager
     * @param pluginInvoker plugin invoker, may be null
     * @since 0.1.1
     */
    public PluginHandler(ContextManager contextManager, PluginInvoker pluginInvoker) {
        super(contextManager);
        this.pluginInvoker = pluginInvoker;
    }

    /**
     * Python {@code handle} parity.
     *
     * @param task task
     * @param context context map
     * @return result message
     * @since 0.1.1
     */
    @Override
    public Message handle(Task task, Map<String, Object> context) {
        if (task.getTaskType() == TaskType.PLUGIN_START) {
            return errorMessage(task, "plugin sync execution not wired in v1");
        }
        throw new IllegalArgumentException("不支持的任务类型: " + task.getTaskType());
    }

    /**
     * Python {@code astream_handle} parity.
     *
     * @param task task
     * @return stream chunk iterator
     * @since 0.1.1
     */
    @Override
    public Iterator<Object> astreamHandle(Task task) {
        if (task.getTaskType() == TaskType.PLUGIN_START) {
            if (pluginInvoker != null) {
                return pluginInvoker.invoke(task);
            }
            return List.<Object>of(errorMessage(task, "plugin execution not wired (no PluginInvoker)"))
                    .iterator();
        }
        String errorMsg = "不支持的任务类型: " + task.getTaskType();
        return List.<Object>of(errorMessage(task, errorMsg)).iterator();
    }

    private Message errorMessage(Task task, String errorMsg) {
        Map<String, Object> runtimeData = new LinkedHashMap<>();
        runtimeData.put("success", false);
        runtimeData.put("error", errorMsg);
        runtimeData.put("task_id", task.getId());
        return new Message(MessageType.WORKFLOW_FAILED, errorMsg, runtimeData, null);
    }

    /**
     * Host/test plugin invoker: task → stream chunks (Python {@code plugin.ainvoke} parity).
     *
     * @since 0.1.1
     */
    public interface PluginInvoker {
        /**
         * invoke a plugin for a task.
         *
         * @param task plugin start task
         * @return stream chunks
         * @since 0.1.1
         */
        Iterator<Object> invoke(Task task);
    }
}
