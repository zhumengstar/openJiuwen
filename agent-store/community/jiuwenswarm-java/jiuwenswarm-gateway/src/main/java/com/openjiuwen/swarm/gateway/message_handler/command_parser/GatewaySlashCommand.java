/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.message_handler.command_parser;

/**
 * Slash-command identifiers recognized by the gateway control parser.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.message_handler.command_parser.slash_command.GatewaySlashCommand}
 * ({@code str, Enum}).
 *
 * @since 0.2.0
 */
public enum GatewaySlashCommand {
    NEW_SESSION("/new_session"),
    MODE("/mode"),
    SWITCH("/switch"),
    SKILLS("/skills"),
    SKILLS_LIST("/skills list"),
    BRANCH("/branch"),
    REWIND("/rewind"),
    REVIEW("/review"),
    SECURITY_REVIEW("/security-review"),
    JOIN("/join"),
    EXIT("/exit");

    private final String value;

    GatewaySlashCommand(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
