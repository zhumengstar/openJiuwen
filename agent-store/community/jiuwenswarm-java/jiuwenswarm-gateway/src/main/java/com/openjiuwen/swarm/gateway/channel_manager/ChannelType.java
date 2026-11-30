/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager;

/**
 * Inbound channel identifiers.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.base.ChannelType} enum ({@code str, Enum}).
 *
 * @since 0.2.0
 */
public enum ChannelType {
    ACP("acp"),
    WEB("web"),
    FEISHU("feishu"),
    XIAOYI("xiaoyi"),
    DINGTALK("dingtalk"),
    TELEGRAM("telegram"),
    DISCORD("discord"),
    WHATSAPP("whatsapp"),
    WECOM("wecom"),
    WECHAT("wechat"),
    /** Terminal/CLI channel. Python member name is {@code CLI} but value is {@code "tui"}. */
    CLI("tui");

    private final String value;

    ChannelType(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static ChannelType fromValue(String raw) {
        for (ChannelType t : values()) {
            if (t.value.equals(raw)) {
                return t;
            }
        }
        throw new IllegalArgumentException("unknown ChannelType: " + raw);
    }
}
