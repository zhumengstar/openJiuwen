/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

/**
 * Task types dispatched by the controller, mirroring the Python
 * {@code jiuwen/controller/common/task_type.py:TaskType} values.
 *
 * @since 0.1.1
 */
public enum TaskType {
    /**
     * Start a workflow.
     */
    WORKFLOW_START("workflow_start"),

    /**
     * Interrupt a running workflow.
     */
    WORKFLOW_INTERRUPT("workflow_interrupt"),

    /**
     * Resume an interrupted workflow.
     */
    WORKFLOW_RESUME("workflow_resume"),

    /**
     * Mark a workflow completed.
     */
    WORKFLOW_COMPLETION("workflow_completion"),

    /**
     * Feed a message into a workflow.
     */
    WORKFLOW_MESSAGE("workflow_message"),

    /**
     * Start a plugin.
     */
    PLUGIN_START("plugin_start"),

    /**
     * Start an MCP tool.
     */
    MCP_START("mcp_start"),

    /**
     * Mark a plugin completed.
     */
    PLUGIN_COMPLETION("plugin_completion"),

    /**
     * Mark the whole task completed.
     */
    TASK_COMPLETION("task_completion"),

    /**
     * Plain chat.
     */
    CHAT("chat"),

    /**
     * Hand off to another agent.
     */
    AGENT_HANDOFF("agent_handoff");

    private final String value;

    TaskType(String value) {
        this.value = value;
    }

    /**
     * value.
     *
     * @return string value
     * @since 0.1.1
     */
    public String getValue() {
        return value;
    }

    /**
     * Python {@code TaskType.from_string} parity.
     *
     * @param s string value
     * @return matching enum
     * @throws IllegalArgumentException when no match
     * @since 0.1.1
     */
    public static TaskType fromString(String s) {
        for (TaskType type : values()) {
            if (type.value.equals(s)) {
                return type;
            }
        }
        throw new IllegalArgumentException("Invalid task type: " + s);
    }
}
