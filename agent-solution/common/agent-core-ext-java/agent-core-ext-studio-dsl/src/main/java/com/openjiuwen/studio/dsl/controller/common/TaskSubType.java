/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

/**
 * Task sub types of the controller, mirroring the Python
 * {@code jiuwen/controller/common/task_type.py:TaskSubType} values.
 *
 * @since 0.1.1
 */
public enum TaskSubType {
    /**
     * No sub type.
     */
    NONE("none"),

    /**
     * Ask the user for a parameter.
     */
    ASK_USER_FOR_PARAM("ask_user_for_param"),

    /**
     * Ask the user for confirmation.
     */
    ASK_USER_FOR_CONFIRM("ask_user_for_confirm"),

    /**
     * Revise a plugin parameter.
     */
    PLUGIN_PARAM_REVISE("plugin_param_revise"),

    /**
     * Respond to a message.
     */
    MESSAGE_RESPONSE("message_response"),

    /**
     * Started from a ReAct agent.
     */
    STARTED_FROM_REACT("started_from_react"),

    /**
     * Started from a controller agent.
     */
    STARTED_FROM_CONTROLLER("started_from_controller"),

    /**
     * Started from a PlanExecute agent.
     */
    STARTED_FROM_PLAN_EXECUTE("started_from_plan_execute"),

    /**
     * Hand off to a child agent.
     */
    HANDOFF_TO_CHILD("handoff_to_child"),

    /**
     * Hand off to the parent agent.
     */
    HANDOFF_TO_FATHER("handoff_to_father");

    private final String value;

    TaskSubType(String value) {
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
     * Python {@code TaskSubType.from_string} parity — returns {@link #NONE} when unmatched.
     *
     * @param s string value
     * @return matching enum or {@link #NONE}
     * @since 0.1.1
     */
    public static TaskSubType fromString(String s) {
        for (TaskSubType type : values()) {
            if (type.value.equals(s)) {
                return type;
            }
        }
        return NONE;
    }
}
