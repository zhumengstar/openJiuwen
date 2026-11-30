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
 * MCP handler of the controller, mirroring the Python
 * {@code jiuwen/controller/task_executor/handler/mcp_handler.py:McpHandler}.
 *
 * <p>v1 deviation: actual MCP invocation needs the §3 MCP client infra, which is host-wired.
 * This handler delegates to an optional {@link McpInvoker} and produces an error message when
 * none is wired — the Python handler's {@code handle} / {@code astream_handle} structure
 * (MCP_START dispatch) is kept.</p>
 *
 * @since 0.1.1
 */
public class McpHandler extends BaseHandler {
    private final McpInvoker mcpInvoker;

    /**
     * Python {@code McpHandler(context_manager)} parity.
     *
     * @param contextManager context manager
     * @since 0.1.1
     */
    public McpHandler(ContextManager contextManager) {
        this(contextManager, null);
    }

    /**
     * McpHandler with a host-wired invoker.
     *
     * @param contextManager context manager
     * @param mcpInvoker MCP invoker, may be null
     * @since 0.1.1
     */
    public McpHandler(ContextManager contextManager, McpInvoker mcpInvoker) {
        super(contextManager);
        this.mcpInvoker = mcpInvoker;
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
        if (task.getTaskType() == TaskType.MCP_START) {
            return errorMessage(task, "mcp sync execution not wired in v1");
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
        if (task.getTaskType() == TaskType.MCP_START) {
            if (mcpInvoker != null) {
                return mcpInvoker.invoke(task);
            }
            return List.<Object>of(errorMessage(task, "mcp execution not wired (no McpInvoker)"))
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
     * Host/test MCP invoker: task → stream chunks (Python {@code mcp.ainvoke} parity).
     *
     * @since 0.1.1
     */
    public interface McpInvoker {
        /**
         * invoke an MCP tool for a task.
         *
         * @param task mcp start task
         * @return stream chunks
         * @since 0.1.1
         */
        Iterator<Object> invoke(Task task);
    }
}
