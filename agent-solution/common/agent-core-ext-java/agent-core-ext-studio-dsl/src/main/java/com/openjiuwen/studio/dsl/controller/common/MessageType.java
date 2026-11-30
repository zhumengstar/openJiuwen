/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

/**
 * Message types of the controller's internal messaging, mirroring the Python
 * {@code jiuwen/controller/common/message_type.py:MessageType} values.
 *
 * @since 0.1.1
 */
public enum MessageType {
    /**
     * User input message.
     */
    USER_INPUT("user_input"),

    /**
     * Workflow interrupt message.
     */
    WORKFLOW_INTERRUPT("workflow_interrupt"),

    /**
     * Workflow completion message.
     */
    WORKFLOW_COMPLETION("workflow_completion"),

    /**
     * Workflow failed message.
     */
    WORKFLOW_FAILED("workflow_failed"),

    /**
     * Workflow message.
     */
    WORKFLOW_MESSAGE("workflow_message"),

    /**
     * Plugin completion message.
     */
    PLUGIN_COMPLETION("plugin_completion"),

    /**
     * MCP completion message.
     */
    MCP_COMPLETION("mcp_completion");

    private final String value;

    MessageType(String value) {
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
     * Python {@code MessageType.from_string} parity.
     *
     * @param s string value
     * @return matching enum
     * @throws IllegalArgumentException when no match
     * @since 0.1.1
     */
    public static MessageType fromString(String s) {
        for (MessageType type : values()) {
            if (type.value.equals(s)) {
                return type;
            }
        }
        throw new IllegalArgumentException("Invalid message type: " + s);
    }
}
