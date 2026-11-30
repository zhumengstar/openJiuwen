/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;

/**
 * A member executor that can record its run into a {@link MemberActivity} (tool calls, model replies), typically by
 * invoking its agent inside {@link MemberActivityRail#observe}. Plain {@link SubAgentExecutor}s still work with an
 * observed scheduler; only their start and end are recorded.
 *
 * @since 0.1.3
 */
public interface ActivityAwareExecutor extends SubAgentExecutor {
    /**
     * Executes the member and records into the given activity.
     *
     * @param userInput original user input
     * @param subGoal member goal (instruction, upstream outputs, delivered messages)
     * @param activity record of this run (null: not observed)
     * @return member output
     */
    String execute(String userInput, String subGoal, MemberActivity activity);

    @Override
    default String execute(final String userInput, final String subGoal) {
        return execute(userInput, subGoal, null);
    }
}
