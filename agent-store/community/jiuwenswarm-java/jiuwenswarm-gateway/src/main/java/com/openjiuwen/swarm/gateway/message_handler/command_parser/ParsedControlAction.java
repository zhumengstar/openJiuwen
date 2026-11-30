/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.message_handler.command_parser;

/**
 * Outcome of parsing a control-message text into a structured action.
 *
 * <p>Mirrors Python's {@code ParsedControlAction} ({@code str, Enum}).
 *
 * @since 0.2.0
 */
public enum ParsedControlAction {
    NONE("none"),
    NEW_SESSION_OK("new_session_ok"),
    NEW_SESSION_BAD("new_session_bad"),
    MODE_OK("mode_ok"),
    MODE_BAD("mode_bad"),
    SWITCH_OK("switch_ok"),
    SWITCH_BAD("switch_bad"),
    SKILLS_OK("skills_ok"),
    BRANCH_OK("branch_ok"),
    REWIND_OK("rewind_ok"),
    REWIND_BAD("rewind_bad"),
    REWIND_CONFIRM("rewind_confirm"),
    REWIND_CANCEL("rewind_cancel"),
    REVIEW_OK("review_ok"),
    REVIEW_BAD("review_bad"),
    SECURITY_REVIEW_OK("security_review_ok"),
    SECURITY_REVIEW_BAD("security_review_bad"),
    JOIN_OK("join_ok"),
    JOIN_BAD("join_bad"),
    EXIT_OK("exit_ok"),
    EXIT_BAD("exit_bad");

    private final String value;

    ParsedControlAction(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
