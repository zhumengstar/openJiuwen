/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.core;

/**
 * Control-flow message type produced by {@link Member} when classifying the underlying agent's
 * stream chunks (Python {@code core/member.py:MemberMessageType}).
 *
 * @since 0.1.1
 */
public enum MemberMessageType {
    /**
     * * * Regular stream chunk — forwarded to the caller by the group's astream dispatch.
     */
    STREAM("stream"),

    /**
     * * * Handoff signal — the control agent transfers control to the extracted target agent.
     */
    HANDOFF("handoff"),

    /**
     * * * Interrupt signal — the control agent suspends the run and persists group state.
     */
    INTERRUPT("interrupt"),

    /**
     * * * Error signal — the group forwards the error payload downstream.
     */
    ERROR("error");

    private final String value;

    MemberMessageType(String value) {
        this.value = value;
    }

    /**
     * value.
     *
     * @return Python enum string value
     * @since 0.1.1
     */
    public String getValue() {
        return value;
    }
}
