/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.control;

/**
 * Classification outcome of one response chunk (Python
 * {@code handle_agent_response}'s tuple return).
 *
 * @param action decided action
 * @param shouldBreak whether the control loop must stop after the current stream
 * @since 0.1.1
 */
public record ActionResult(ExecutionAction action, boolean shouldBreak) {

    /**
     * continueAction.
     *
     * @return CONTINUE without break
     * @since 0.1.1
     */
    public static ActionResult continueAction() {
        return new ActionResult(ExecutionAction.CONTINUE, false);
    }
}
