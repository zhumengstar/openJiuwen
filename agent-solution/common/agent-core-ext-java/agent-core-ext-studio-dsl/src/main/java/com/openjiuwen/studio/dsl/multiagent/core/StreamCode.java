/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.core;

/**
 * Stream protocol codes consumed by the multi-agent control flow, mirroring the Python
 * {@code jiuwen/orchestration/flow/stream/base.py:StreamCode} values used by the
 * {@code jiuwen/multi_agent} module.
 *
 * <p>Only the five codes the control flow actually classifies are enumerated; all other codes
 * pass through unclassified as {@link MemberMessageType#STREAM} chunks.</p>
 *
 * @since 0.1.1
 */
public enum StreamCode {
    /**
     * * * -1 — error frame ({@code StreamCode.ERROR}).
     */
    ERROR(-1),

    /**
     * * * 7000 — controller intermediate message carrying the aggregated chat history
     * ({@code CONTROLLER_INTERMEDIATE_MESSAGE}).
     */
    CONTROLLER_INTERMEDIATE_MESSAGE(7000),

    /**
     * * * 10000 — controller finish message ending the task ({@code CONTROLLER_FINISH_MESSAGE}).
     */
    CONTROLLER_FINISH_MESSAGE(10000),

    /**
     * * * 14000 — controller agent handoff signal ({@code CONTROLLER_AGENT_HANDOFF_MESSAGE}).
     */
    CONTROLLER_AGENT_HANDOFF_MESSAGE(14000),

    /**
     * * * 15000 — controller agent interrupt signal ({@code CONTROLLER_AGENT_INTERRUPT_MESSAGE}).
     */
    CONTROLLER_AGENT_INTERRUPT_MESSAGE(15000);

    private final int value;

    StreamCode(int value) {
        this.value = value;
    }

    /**
     * value.
     *
     * @return int protocol value
     * @since 0.1.1
     */
    public int getValue() {
        return value;
    }
}
