/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * delegate_task 输入契约测试——goal 只走 subGoal 位、userInput 恒空串。
 * 若 execute(goal, goal) 会让 ReActAgentMember 把同一文本以 [user input] 段重复一遍。
 */
class DaWorkflowRunnerDelegateTest {
    @Test
    void delegatePassesGoalViaSubGoalWithBlankUserInput() {
        List<String> seenUserInput = new ArrayList<>();
        List<String> seenSubGoal = new ArrayList<>();
        SubAgentExecutor probe = (userInput, subGoal) -> {
            seenUserInput.add(userInput);
            seenSubGoal.add(subGoal);
            return "ok";
        };

        String out = DaWorkflowRunner.delegateContract(probe, "调研 DA 架构");

        assertThat(out).isEqualTo("ok");
        assertThat(seenUserInput).as("userInput 位恒空串,不重复 goal").containsExactly("");
        assertThat(seenSubGoal).as("goal 全量走 subGoal 位").containsExactly("调研 DA 架构");
    }
}
