/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Message factory of the controller, mirroring the Python
 * {@code jiuwen/controller/utils/utils.py:MessageConverter} static creators
 * ({@code create_user_input_message} / {@code create_plugin_completion_message} /
 * {@code create_mcp_completion_message} / {@code create_end_message_from_controller_message} /
 * {@code create_workflow_completion_message} /
 * {@code create_workflow_interrupt_from_questioner_message} /
 * {@code create_workflow_interrupt_from_controller_message}).
 *
 * @since 0.1.1
 */
public final class MessageConverter {
    private MessageConverter() {
    }

    /**
     * Python {@code create_user_input_message} parity.
     *
     * @param query user query text
     * @param runtimeData runtime data (prompt_info, plugins, workflows, ...), may be null
     * @return USER_INPUT message
     * @since 0.1.1
     */
    public static Message createUserInputMessage(String query, Map<String, Object> runtimeData) {
        return new Message(MessageType.USER_INPUT, query, runtimeData, null);
    }

    /**
     * Python {@code create_plugin_completion_message} parity.
     *
     * @param pluginName plugin name
     * @param execRes execution result
     * @param runtimeData runtime data, may be null
     * @return PLUGIN_COMPLETION message
     * @since 0.1.1
     */
    public static Message createPluginCompletionMessage(String pluginName, Object execRes,
            Map<String, Object> runtimeData) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("plugin_name", pluginName);
        content.put("exec_res", execRes);
        return new Message(MessageType.PLUGIN_COMPLETION, content, runtimeData, null);
    }

    /**
     * Python {@code create_mcp_completion_message} parity.
     *
     * @param mcpName MCP server name
     * @param execRes execution result
     * @param runtimeData runtime data, may be null
     * @return MCP_COMPLETION message
     * @since 0.1.1
     */
    public static Message createMcpCompletionMessage(String mcpName, Object execRes,
            Map<String, Object> runtimeData) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("mcp_name", mcpName);
        content.put("exec_res", execRes);
        return new Message(MessageType.MCP_COMPLETION, content, runtimeData, null);
    }

    /**
     * Python {@code create_end_message_from_controller_message} parity — extra non-null kwargs
     * land in {@code content}.
     *
     * @param fixMessage fixed message text
     * @param terminate whether to terminate
     * @param extra extra content entries, null values skipped
     * @return WORKFLOW_MESSAGE end message
     * @since 0.1.1
     */
    public static Message createEndMessageFromControllerMessage(String fixMessage, boolean terminate,
            Map<String, Object> extra) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("message", fixMessage);
        content.put("terminate", terminate);
        if (extra != null) {
            for (Map.Entry<String, Object> entry : extra.entrySet()) {
                if (entry.getValue() != null) {
                    content.put(entry.getKey(), entry.getValue());
                }
            }
        }
        return new Message(MessageType.WORKFLOW_MESSAGE, content, null, null);
    }

    /**
     * Python {@code create_workflow_completion_message} parity.
     *
     * <p>Deviation: the Python oracle keys the workflow id as {@code "workflow_id："} (full-width
     * colon, an upstream typo); this port uses the correct {@code "workflow_id"} key.</p>
     *
     * @param workflowName workflow name
     * @param workflowId workflow id
     * @param workflowType workflow type value (int or string form, may be null)
     * @param execRes execution result
     * @param runtimeData runtime data, may be null
     * @return WORKFLOW_COMPLETION message
     * @since 0.1.1
     */
    public static Message createWorkflowCompletionMessage(String workflowName, String workflowId,
            Object workflowType, Object execRes, Map<String, Object> runtimeData) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("workflow_name", workflowName);
        content.put("workflow_id", workflowId);
        content.put("workflow_type", workflowType);
        content.put("exec_res", execRes);
        return new Message(MessageType.WORKFLOW_COMPLETION, content, runtimeData, null);
    }

    /**
     * Python {@code create_workflow_interrupt_from_questioner_message} parity.
     *
     * @param workflowName workflow name
     * @param execRes execution result
     * @param runtimeData runtime data, may be null
     * @return WORKFLOW_INTERRUPT message with {@link MessageSubType#QUESTIONER_ASK}
     * @since 0.1.1
     */
    public static Message createWorkflowInterruptFromQuestionerMessage(String workflowName, Object execRes,
            Map<String, Object> runtimeData) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("workflow_name", workflowName);
        content.put("exec_res", execRes);
        return new Message(MessageType.WORKFLOW_INTERRUPT, content, runtimeData, MessageSubType.QUESTIONER_ASK);
    }

    /**
     * Python {@code create_workflow_interrupt_from_controller_message} parity.
     *
     * @param workflowName workflow name
     * @param question question text
     * @param runtimeData runtime data, may be null
     * @return WORKFLOW_INTERRUPT message with {@link MessageSubType#CONTROLLER_ASK}
     * @since 0.1.1
     */
    public static Message createWorkflowInterruptFromControllerMessage(String workflowName, String question,
            Map<String, Object> runtimeData) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("workflow_name", workflowName);
        content.put("question", question);
        return new Message(MessageType.WORKFLOW_INTERRUPT, content, runtimeData, MessageSubType.CONTROLLER_ASK);
    }
}
