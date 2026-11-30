/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.message_handler.command_parser;

/**
 * Subcommands for the {@code /switch} slash command.
 *
 * <p>Mirrors Python's {@code SwitchSubcommand} ({@code str, Enum}).
 *
 * @since 0.2.0
 */
public enum SwitchSubcommand {
    PLAN("plan"),
    FAST("fast"),
    NORMAL("normal"),
    TEAM("team");

    private final String value;

    SwitchSubcommand(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
