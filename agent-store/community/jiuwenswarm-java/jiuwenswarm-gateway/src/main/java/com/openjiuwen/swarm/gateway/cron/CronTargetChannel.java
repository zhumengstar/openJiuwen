/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.cron;

/**
 * Target channel identifiers for cron jobs.
 *
 * <p>Mirrors Python's {@code CronTargetChannel(str, Enum)} from {@code jiuwenclaw.gateway.cron.models}.
 *
 * @since 0.2.0
 */
public enum CronTargetChannel {
    WEB("web"),
    TUI("tui"),
    FEISHU("feishu"),
    WHATSAPP("whatsapp"),
    WECOM("wecom"),
    XIAOYI("xiaoyi"),
    WECHAT("wechat");

    private final String value;

    CronTargetChannel(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static CronTargetChannel fromValue(String raw) {
        for (CronTargetChannel t : values()) {
            if (t.value.equals(raw)) {
                return t;
            }
        }
        throw new IllegalArgumentException("unknown CronTargetChannel: " + raw);
    }
}
