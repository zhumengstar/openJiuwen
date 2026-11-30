/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.execution;

/**
 * Executes one loop-forest branch without coupling the suite to a concrete agent implementation.
 *
 * @since 2026-08
 */
@FunctionalInterface
public interface SubAgentExecutor {
    /**
     * Executes a branch.
     *
     * @param userInput original user input, or the sub-goal when unavailable
     * @param subGoal branch goal selected by the host model
     * @return branch result
     */
    String execute(String userInput, String subGoal);
}