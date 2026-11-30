/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.control;

/**
 * Control agent action decided per response chunk (Python
 * {@code agent_group/enum.py:ExecutionAction}); {@link #FINISH} corresponds to the feature doc's
 * 「end」.
 *
 * @since 0.1.1
 */
public enum ExecutionAction {
    /**
     * * * Keep consuming the stream / continue the loop.
     */
    CONTINUE("continue"),

    /**
     * * * Transfer control to the extracted target agent in the next round.
     */
    HANDOFF("handoff"),

    /**
     * * * Suspend the run (interrupt stack) and break the loop.
     */
    INTERRUPT("interrupt"),

    /**
     * * * Task finished — break the loop (feature doc 「end」).
     */
    FINISH("finish"),

    /**
     * * * Failure — log, break the loop.
     */
    ERROR("error");

    private final String value;

    ExecutionAction(String value) {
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
