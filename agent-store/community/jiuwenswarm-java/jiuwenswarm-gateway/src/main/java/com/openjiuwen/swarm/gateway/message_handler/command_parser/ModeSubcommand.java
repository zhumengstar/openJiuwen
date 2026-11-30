/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.message_handler.command_parser;

/**
 * Subcommands for the {@code /mode} slash command.
 *
 * <p>Mirrors Python's {@code ModeSubcommand} ({@code str, Enum}).
 *
 * @since 0.2.0
 */
public enum ModeSubcommand {
    AGENT("agent"),
    CODE("code"),
    TEAM("team"),
    AGENT_PLAN("agent.plan"),
    AGENT_FAST("agent.fast"),
    CODE_PLAN("code.plan"),
    CODE_NORMAL("code.normal"),
    CODE_TEAM("code.team"),
    TEAM_PLAN("team.plan"),
    TEAM_PLAN_NORMAL("team.plan.normal"),
    TEAM_PLAN_CODE("team.plan.code");

    private final String value;

    ModeSubcommand(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
