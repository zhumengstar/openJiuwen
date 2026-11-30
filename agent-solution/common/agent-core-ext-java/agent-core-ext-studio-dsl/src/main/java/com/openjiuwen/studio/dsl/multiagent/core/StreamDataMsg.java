/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.core;

/**
 * Stream data status labels, mirroring Python
 * {@code jiuwen/orchestration/flow/enum.py:StreamDataMsg}. Only {@link #FAIL} is produced by the
 * multi-agent runtime (error frames); the rest exist for payload parity.
 *
 * @since 0.1.1
 */
public enum StreamDataMsg {
    /**
     * * * "success".
     */
    SUCCESS("success"),

    /**
     * * * "fail" — label of every error frame produced by this module.
     */
    FAIL("fail"),

    /**
     * * * "message_end".
     */
    MESSAGE_END("message_end"),

    /**
     * * * "finish".
     */
    FINISH("finish");

    private final String value;

    StreamDataMsg(String value) {
        this.value = value;
    }

    /**
     * value.
     *
     * @return protocol string value
     * @since 0.1.1
     */
    public String getValue() {
        return value;
    }
}
