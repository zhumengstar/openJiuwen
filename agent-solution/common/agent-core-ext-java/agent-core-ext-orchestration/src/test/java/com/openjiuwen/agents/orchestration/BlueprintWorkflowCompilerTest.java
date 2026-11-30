/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.core.workflow.Workflow;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * D 编译器契约测试——pipeline/single 编译 + dag/parallel 拒绝 + 绑定缺口 fail-fast。
 */
class BlueprintWorkflowCompilerTest {
    private static final SubAgentExecutor ECHO = (userInput, subGoal) -> "done:" + subGoal;

    @Test
    void pipelineCompilesToWorkflowWithSequentialChain() {
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: hitl-pipeline
                  type: pipeline
                  members:
                    - {id: analyst, instruction: 分析}
                    - {id: reviewer, instruction: 审校}
                  steps:
                    - {id: s1, member: analyst}
                    - {id: s2, member: reviewer}
                """);

        Workflow wf = BlueprintWorkflowCompiler.compile(spec,
                Map.of("analyst", ECHO, "reviewer", ECHO));

        assertThat(wf).isNotNull();
        assertThat(wf.getCard().getId()).isEqualTo("hitl-pipeline");
    }

    @Test
    void singleCompilesToSingleToolWorkflow() {
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: solo
                  type: single
                  members: [{id: only, instruction: 直跑}]
                """);

        Workflow wf = BlueprintWorkflowCompiler.compile(spec, Map.of("only", ECHO));

        assertThat(wf).isNotNull();
        assertThat(wf.getCard().getId()).isEqualTo("solo");
    }

    @Test
    void dagTypeRejectedWithBackendGuidance() {
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: dag-not-here
                  type: dag
                  members: [{id: a, instruction: i}, {id: b, instruction: j}]
                  steps:
                    - {id: s1, member: a}
                    - {id: s2, member: b, depends_on: [s1]}
                """);

        assertThatThrownBy(() -> BlueprintWorkflowCompiler.compile(spec,
                Map.of("a", ECHO, "b", ECHO)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not supported by WorkflowAgent backend")
                .hasMessageContaining("use BlueprintScheduler");
    }

    @Test
    void parallelTypeRejected() {
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: fan
                  type: parallel
                  members: [{id: a, instruction: i}, {id: b, instruction: j}]
                """);

        assertThatThrownBy(() -> BlueprintWorkflowCompiler.compile(spec,
                Map.of("a", ECHO, "b", ECHO)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not supported");
    }

    @Test
    void missingBindingFailsFast() {
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: gap
                  type: single
                  members: [{id: only, instruction: i}]
                """);

        assertThatThrownBy(() -> BlueprintWorkflowCompiler.compile(spec, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing binding for member=only");
    }

    @Test
    void memberAsToolWrapsExecutorAsLocalFunction() throws Exception {
        MemberSpec member = new MemberSpec("searcher", "检索证据");
        var tool = BlueprintWorkflowCompiler.memberAsTool(member, ECHO, true);

        assertThat(tool.getCard().getId()).isEqualTo("searcher");
        var result = tool.invoke(Map.of("query", "test"), Map.of());
        assertThat(String.valueOf(((Map<?, ?>) result).get("result"))).contains("检索证据");
    }

    @Test
    void upstreamOutputFlowsViaSubGoalProjection() throws Exception {
        // 评审修复回归:后续步的上游产物必须进 subGoal 的 [upstream outputs] 投影段,
        // 原始用户输入经 userInput 参数(图内接线 ${start.query})走 userInput 位——
        // 与调度器「每步收 userInput + 上游产物投影」口径同构(产物断链修复前,
        // 上游产物被放进 userInput 位而成员只消费 subGoal 位,pipeline 名存实亡;
        // 二轮评审又发现后续步 userInput 恒空、原始输入不可达,一并修复)。
        List<String> seenUserInput = new java.util.ArrayList<>();
        List<String> seenSubGoal = new java.util.ArrayList<>();
        SubAgentExecutor recorder = (userInput, subGoal) -> {
            seenUserInput.add(userInput);
            seenSubGoal.add(subGoal);
            return "ok";
        };
        MemberSpec member = new MemberSpec("reviewer", "审校");
        var tool = BlueprintWorkflowCompiler.memberAsTool(member, recorder, false);

        tool.invoke(Map.of("query", "STEP1-OUTPUT", "userInput", "原始问题"), Map.of());

        assertThat(seenUserInput).containsExactly("原始问题");
        assertThat(seenSubGoal).hasSize(1);
        assertThat(seenSubGoal.get(0)).contains("审校").contains("[upstream outputs]")
                .contains("STEP1-OUTPUT");
    }

    @Test
    void laterStepWithoutUserInputLeavesPositionEmpty() throws Exception {
        // userInput 为可选参数(老接线/直调缺席时):userInput 位留空串,
        // 上游产物投影不受影响。
        List<String> seenUserInput = new java.util.ArrayList<>();
        List<String> seenSubGoal = new java.util.ArrayList<>();
        SubAgentExecutor recorder = (userInput, subGoal) -> {
            seenUserInput.add(userInput);
            seenSubGoal.add(subGoal);
            return "ok";
        };
        var tool = BlueprintWorkflowCompiler.memberAsTool(new MemberSpec("reviewer", "审校"),
                recorder, false);

        tool.invoke(Map.of("query", "STEP1-OUTPUT"), Map.of());

        assertThat(seenUserInput).containsExactly("");
        assertThat(seenSubGoal.get(0)).contains("[upstream outputs]").contains("STEP1-OUTPUT");
    }

    @Test
    void firstStepReceivesQueryViaUserInputPosition() throws Exception {
        List<String> seenUserInput = new java.util.ArrayList<>();
        List<String> seenSubGoal = new java.util.ArrayList<>();
        SubAgentExecutor recorder = (userInput, subGoal) -> {
            seenUserInput.add(userInput);
            seenSubGoal.add(subGoal);
            return "ok";
        };
        MemberSpec member = new MemberSpec("analyst", "分析");
        var tool = BlueprintWorkflowCompiler.memberAsTool(member, recorder, true);

        tool.invoke(Map.of("query", "原始问题"), Map.of());

        assertThat(seenUserInput).containsExactly("原始问题");
        assertThat(seenSubGoal).containsExactly("分析");
    }
}
