/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * TeamBlueprints: original workflow_run input (mode + agents[]) compiled to blueprints and executed.
 */
class TeamBlueprintsTest {
    private static Map<String, String> run(final BlueprintSpec spec, final Map<String, String> outputs,
            final Map<String, String> goals) {
        Map<String, SubAgentExecutor> bindings = new LinkedHashMap<>();
        for (MemberSpec member : spec.members()) {
            bindings.put(member.id(), (userInput, subGoal) -> {
                goals.put(member.id(), subGoal);
                return outputs.getOrDefault(member.id(), "out-" + member.id());
            });
        }
        Map<String, String> skipped = new LinkedHashMap<>();
        try (BlueprintScheduler scheduler = new BlueprintScheduler(new TraceForest(), 2)) {
            scheduler.execute(spec, bindings, "q").stepOutcomes()
                    .forEach(step -> skipped.put(step.stepId(), String.valueOf(step.skipped())));
        }
        return skipped;
    }

    private static Map<String, Object> agent(final String id, final String task) {
        return Map.of("id", id, "role", "role-" + id, "task", task);
    }

    @Test
    void parseAgentsDefaultsIdAndRoleAndRejectsMissingTask() {
        List<TeamBlueprints.TeamAgent> agents = TeamBlueprints.parseAgents(List.of(Map.of("task", "only task")));

        assertThat(agents.get(0).id()).isEqualTo("agent-1");
        assertThat(agents.get(0).role()).isEqualTo("agent-1");
        assertThatThrownBy(() -> TeamBlueprints.parseAgents(List.of(Map.of("id", "a"))))
                .hasMessageContaining("task must be non-blank");
        assertThatThrownBy(() -> TeamBlueprints.parseAgents(List.of(agent("a", "x"), agent("a", "y"))))
                .hasMessageContaining("duplicate agent id=a");
        assertThatThrownBy(() -> TeamBlueprints.parseAgents("not a list"))
                .hasMessageContaining("non-empty array");
    }

    @Test
    void pipelineStepsSeeAllEarlierOutputs() {
        BlueprintSpec spec = TeamBlueprints.compile("pipeline",
                TeamBlueprints.parseAgents(List.of(agent("a", "A"), agent("b", "B"), agent("c", "C"))), false);
        Map<String, String> goals = new ConcurrentHashMap<>();

        run(spec, Map.of(), goals);

        assertThat(goals.get("c")).contains("out-a").contains("out-b").startsWith("[角色] role-c\nC");
    }

    @Test
    void singleRunsOnlyFirstAgentAndParallelRunsAll() {
        List<TeamBlueprints.TeamAgent> agents = TeamBlueprints.parseAgents(List.of(agent("a", "A"), agent("b", "B")));

        assertThat(TeamBlueprints.compile("single", agents, false).steps()).extracting(StepSpec::id)
                .containsExactly("a");
        assertThat(TeamBlueprints.compile("parallel", agents, false).type()).isEqualTo(BlueprintType.PARALLEL);
        assertThatThrownBy(() -> TeamBlueprints.compile("serial", agents, false))
                .hasMessageContaining("unknown mode=serial");
    }

    @Test
    void graphConditionAndDependencySkipping() {
        BlueprintSpec spec = TeamBlueprints.compile("graph", TeamBlueprints.parseAgents(List.of(
                agent("check", "judge"),
                Map.of("id", "yes", "task", "y", "condition",
                        Map.of("type", "output_contains", "node", "check", "text", "YES")),
                Map.of("id", "no", "task", "n", "condition",
                        Map.of("type", "output_not_contains", "node", "check", "text", "YES")),
                Map.of("id", "after_no", "task", "z", "dependsOn", List.of("no")))), false);
        Map<String, String> goals = new ConcurrentHashMap<>();

        Map<String, String> skipped = run(spec, Map.of("check", "verdict YES"), goals);

        assertThat(skipped).containsEntry("yes", "false").containsEntry("no", "true").containsEntry("after_no", "true");
        assertThat(goals).containsKeys("check", "yes").doesNotContainKeys("no", "after_no");
        assertThat(goals.get("yes")).contains("verdict YES");
    }

    @Test
    void graphRejectsUnknownDependencyAndCycle() {
        assertThatThrownBy(() -> TeamBlueprints.compile("graph", TeamBlueprints.parseAgents(List.of(
                Map.of("id", "a", "task", "x", "dependsOn", List.of("ghost")))), false))
                .hasMessageContaining("references non-existent agent \"ghost\"");
        assertThatThrownBy(() -> TeamBlueprints.compile("graph", TeamBlueprints.parseAgents(List.of(
                Map.of("id", "a", "task", "x", "dependsOn", List.of("b")),
                Map.of("id", "b", "task", "y", "dependsOn", List.of("a")))), false))
                .hasMessageContaining("cycle");
    }

    @Test
    void councilCrossReviewSeesAllFirstRoundViews() {
        BlueprintSpec spec = TeamBlueprints.compile("council", TeamBlueprints.parseAgents(List.of(
                Map.of("id", "risk", "role", "风险", "task", "看风险", "perspective", "风险与合规"),
                agent("cost", "看成本"))), true);
        Map<String, String> goals = new ConcurrentHashMap<>();

        run(spec, Map.of(), goals);

        assertThat(spec.steps()).extracting(StepSpec::id).containsExactly("risk", "cost", "review_risk", "review_cost");
        assertThat(goals.get("risk")).contains("[视角] 风险与合规");
        assertThat(goals.get("review_risk")).contains("风险与合规").contains("out-risk").contains("out-cost");
        assertThat(TeamBlueprints.compile("council", TeamBlueprints.parseAgents(List.of(agent("a", "x"))), false)
                .steps()).hasSize(1);
    }

    @Test
    void instructionFoldsContextRoleAndPrompt() {
        TeamBlueprints.TeamAgent agent = TeamBlueprints.parseAgents(List.of(Map.of("id", "w", "role", "撰写员",
                "task", "写报告", "systemPrompt", "你是严谨的撰写员", "context", "用户问题：X"))).get(0);

        assertThat(TeamBlueprints.instruction(agent))
                .isEqualTo("[任务上下文]\n用户问题：X\n\n---\n\n[角色] 撰写员\n[角色设定]\n你是严谨的撰写员\n写报告");
        assertThat(TeamBlueprints.deriveGoal(List.of(agent))).isEqualTo("撰写员: 写报告");
        assertThat(TeamBlueprints.deriveGoal(List.of())).isEqualTo("Multi-agent workflow");
    }
}
