/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * workflow_run 工具契约测试——确定性成员工厂注入，无模型依赖。
 *
 * <p>承重判据：工具面（入参契约/出参 steps 留痕/final_output）与装载 fail-fast
 * （坏图纸给模型 error 文案而非异常炸会话）。编排语义本身由 orchestration
 * 模块 26 测覆盖，此处只测 DA 装配接缝。</p>
 */
class WorkflowRunToolTest {
    /**
     * 工具 invoke 返回值转 ToolOutput 信封（类型不符抛 AssertionError）。
     *
     * @param raw 工具 invoke 返回值
     * @return ToolOutput 信封（类型不符抛 AssertionError）
     */
    private static ToolOutput asToolOutput(final Object raw) {
        if (raw instanceof ToolOutput output) {
            return output;
        }
        throw new AssertionError("expected ToolOutput but was: " + raw.getClass());
    }

    @Test
    void runsPipelineAndReturnsStepTraces() {
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        DaWorkflowRunner runner = new DaWorkflowRunner(member -> (SubAgentExecutor) (userInput, subGoal) -> {
            calls.add(member.id() + "|" + subGoal);
            return "out-" + member.id();
        }, 2);
        WorkflowRunTool tool = new WorkflowRunTool(runner);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "blueprint", """
                        blueprint:
                          id: da-pipeline
                          type: pipeline
                          members:
                            - {id: searcher, instruction: 检索}
                            - {id: writer, instruction: 写作}
                          steps:
                            - {id: s1, member: searcher}
                            - {id: s2, member: writer}
                        """,
                "question", "分析这个问题"), Map.of()));

        Map<?, ?> map = (Map<?, ?>) result.getData();
        assertThat(map.get("status")).isEqualTo("completed");
        assertThat(String.valueOf(map.get("workflow_id"))).startsWith("wf-")
                .as("workflowId 必须随出参外流(前端 SSE 订阅键)");
        assertThat(String.valueOf(map.get("final_output"))).isEqualTo("out-writer");
        assertThat((List<?>) map.get("steps")).hasSize(2);
        Map<?, ?> firstStep = (Map<?, ?>) ((List<?>) map.get("steps")).get(0);
        assertThat(String.valueOf(firstStep.get("branch_id"))).as("steps[] 透出 "
                + "branch_id——subagent_transcript 必填入参的来源").isNotBlank();
        assertThat(String.valueOf(firstStep.get("branch_id"))).as("branch_id 带 run 前缀——"
                + "与 subagent_transcript 入参声明(e.g. r1/b-2)同形态，防同会话多次运行"
                + "裸值撞号").startsWith("r1/b-");
        assertThat(calls).hasSize(2);
        assertThat(calls.get(1)).contains("out-searcher").as("上游产物传入下游 subGoal");
    }

    @Test
    void blankParamsAreRejected() {
        WorkflowRunTool tool = new WorkflowRunTool(new DaWorkflowRunner(member -> (userInput, subGoal) -> "x", 1));

        ToolOutput result = asToolOutput(tool.invoke(Map.of("blueprint", " ", "question", "q"), Map.of()));

        assertThat(result.getError()).contains("required");
    }

    @Test
    void agentsGivenAsJsonString_parsedLikeArray() {
        // 模型把 agents 传成 JSON 字符串时也应按数组成员解析，不再误报 agents must be a non-empty array
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        WorkflowRunTool tool = new WorkflowRunTool(new DaWorkflowRunner(member -> (userInput, subGoal) -> {
            calls.add(member.id());
            return "out-" + member.id();
        }, 2));

        ToolOutput result = asToolOutput(tool.invoke(Map.of("mode", "parallel", "goal", "json-string-agents",
                "agents", "[{\"id\":\"tech\",\"task\":\"技术视角 json-string\"},"
                        + "{\"id\":\"cost\",\"task\":\"成本视角 json-string\"}]"), Map.of()));

        assertThat(result.getError()).isNull();
        assertThat(calls).containsExactlyInAnyOrder("tech", "cost");
    }

    @Test
    void agentsGivenAsBrokenJsonString_explainedNotSwallowed() {
        assertThatThrownBy(() -> WorkflowRunTool.agentsArg("[{\"id\":"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not valid JSON");
        assertThat(WorkflowRunTool.agentsArg("plain")).isEqualTo("plain");
    }

    @Test
    void invalidBlueprintReturnsErrorNotException() {
        WorkflowRunTool tool = new WorkflowRunTool(new DaWorkflowRunner(member -> (userInput, subGoal) -> "x", 1));

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "blueprint", "blueprint:\n  id: bad\n  type: circle\n  members: [{id: a, instruction: i}]",
                "question", "q"), Map.of()));

        assertThat(result.getError()).contains("unknown blueprint.type=circle");
    }

    @Test
    void memberFactoryReceivesDeclarations() {
        List<String> memberIds = Collections.synchronizedList(new ArrayList<>());
        DaWorkflowRunner runner = new DaWorkflowRunner(member -> {
            memberIds.add(member.id());
            return (SubAgentExecutor) (userInput, subGoal) -> "ok";
        }, 1);
        WorkflowRunTool tool = new WorkflowRunTool(runner);

        tool.invoke(Map.of(
                "blueprint", """
                        blueprint:
                          id: single-run
                          type: single
                          members: [{id: only, instruction: 直跑}]
                        """,
                "question", "q"), Map.of());

        assertThat(memberIds).containsExactly("only");
    }

    @Test
    void templateNameResolvesShippedAsset() {
        DaWorkflowRunner runner = new DaWorkflowRunner(member -> (SubAgentExecutor) (userInput, subGoal) -> "t-"
                + member.id(), 2);
        WorkflowRunTool tool = new WorkflowRunTool(runner);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("template", "research-pipeline", "question", "q"),
                Map.of()));

        assertThat(((Map<?, ?>) result.getData()).get("status")).isEqualTo("completed");
        assertThat((List<?>) ((Map<?, ?>) result.getData()).get("steps")).hasSize(3);
    }

    @Test
    void unknownTemplateNameReturnsError() {
        WorkflowRunTool tool = new WorkflowRunTool(new DaWorkflowRunner(member -> (userInput, subGoal) -> "x", 1));

        ToolOutput result = asToolOutput(tool.invoke(
                Map.of("template", "no-such-template", "question", "q"), Map.of()));

        assertThat(result.getError()).contains("unknown template");
    }

    @Test
    void templateNameRejectsPathTraversal() {
        assertThat(WorkflowRunTool.loadTemplate("../secrets")).isEmpty();
        assertThat(WorkflowRunTool.loadTemplate("a/b")).isEmpty();
    }

    private static DaWorkflowRunner recordingRunner(final Map<String, String> goals,
            final java.util.function.Function<String, String> outputOf) {
        return new DaWorkflowRunner(member -> (SubAgentExecutor) (userInput, subGoal) -> {
            goals.put(member.id(), subGoal + "|" + userInput);
            return outputOf.apply(member.id());
        }, 2);
    }

    private static Map<?, ?> stepById(final Map<?, ?> data, final String id) {
        return ((List<?>) data.get("steps")).stream().map(step -> (Map<?, ?>) step)
                .filter(step -> id.equals(step.get("id"))).findFirst().orElseThrow();
    }

    @Test
    void originalPipelineAgentsSeeAllEarlierOutputs() {
        Map<String, String> goals = new java.util.concurrent.ConcurrentHashMap<>();
        WorkflowRunTool tool = new WorkflowRunTool(recordingRunner(goals, id -> "out-" + id));

        ToolOutput result = asToolOutput(tool.invoke(Map.of("mode", "pipeline", "goal", "原版流水线 P1",
                "agents", List.of(
                        Map.of("id", "a", "role", "检索员", "task", "P1 检索"),
                        Map.of("id", "b", "role", "核验员", "task", "P1 核验"),
                        Map.of("id", "c", "role", "撰写员", "task", "P1 撰写", "context", "背景 CTX"))), Map.of()));

        assertThat(result.isSuccess()).as(String.valueOf(result.getError())).isTrue();
        assertThat(goals.get("c")).contains("out-a").contains("out-b").contains("[任务上下文]\n背景 CTX")
                .contains("[角色] 撰写员").contains("原版流水线 P1");
        assertThat(((Map<?, ?>) result.getData()).get("final_output")).isEqualTo("out-c");
    }

    @Test
    void originalGraphConditionSkipsStep() {
        Map<String, String> goals = new java.util.concurrent.ConcurrentHashMap<>();
        WorkflowRunTool tool = new WorkflowRunTool(recordingRunner(goals, id -> "check".equals(id) ? "结论 YES" : "ok"));

        ToolOutput result = asToolOutput(tool.invoke(Map.of("mode", "graph", "goal", "条件分支 G1",
                "agents", List.of(
                        Map.of("id", "check", "role", "r", "task", "G1 判断"),
                        Map.of("id", "on_yes", "role", "r", "task", "G1 是", "condition",
                                Map.of("type", "output_contains", "node", "check", "text", "YES")),
                        Map.of("id", "on_no", "role", "r", "task", "G1 否", "condition",
                                Map.of("type", "output_not_contains", "node", "check", "text", "YES")))), Map.of()));

        Map<?, ?> data = (Map<?, ?>) result.getData();
        assertThat(stepById(data, "on_yes").get("skipped")).isEqualTo(false);
        assertThat(stepById(data, "on_no").get("skipped")).isEqualTo(true);
        assertThat(goals).doesNotContainKey("on_no");
    }

    @Test
    void originalCouncilCrossReviewAddsReviewRound() {
        Map<String, String> goals = new java.util.concurrent.ConcurrentHashMap<>();
        WorkflowRunTool tool = new WorkflowRunTool(recordingRunner(goals, id -> "view-" + id));

        ToolOutput result = asToolOutput(tool.invoke(Map.of("mode", "council", "goal", "多视角 C1",
                "crossReview", true, "agents", List.of(
                        Map.of("id", "risk", "role", "风险分析师", "task", "C1 风险", "perspective", "风险与合规"),
                        Map.of("id", "cost", "role", "效率分析师", "task", "C1 效率"))), Map.of()));

        assertThat((List<?>) ((Map<?, ?>) result.getData()).get("steps")).hasSize(4);
        assertThat(goals.get("risk")).contains("[视角] 风险与合规");
        assertThat(goals.get("review_risk")).contains("交叉审查").contains("view-risk").contains("view-cost");
    }

    @Test
    void originalTeamNameResolvesShippedTemplate() {
        WorkflowRunTool tool = new WorkflowRunTool(recordingRunner(new java.util.concurrent.ConcurrentHashMap<>(),
                id -> "t-" + id));

        ToolOutput known = asToolOutput(tool.invoke(Map.of("teamName", "研究管道", "goal", "q"), Map.of()));
        ToolOutput unknown = asToolOutput(tool.invoke(Map.of("teamName", "不存在的团队", "goal", "q"), Map.of()));

        assertThat((List<?>) ((Map<?, ?>) known.getData()).get("steps")).hasSize(3);
        assertThat(unknown.getError()).contains("Team not found").contains("研究管道");
    }

    @Test
    void agentsWinOverTeamNameWhenBothGiven() {
        // teamName 与 agents 同给时必须优先使用用户指定的 agents，不得静默丢弃角色
        java.util.concurrent.ConcurrentHashMap<String, String> goals = new java.util.concurrent.ConcurrentHashMap<>();
        WorkflowRunTool tool = new WorkflowRunTool(recordingRunner(goals, id -> "t-" + id));

        ToolOutput result = asToolOutput(tool.invoke(Map.of("teamName", "研究管道", "mode", "parallel", "goal", "q",
                "agents", List.of(Map.of("id", "risk", "task", "风险"), Map.of("id", "cost", "task", "成本"))), Map.of()));

        assertThat((List<?>) ((Map<?, ?>) result.getData()).get("steps")).hasSize(2);
        assertThat(goals).containsOnlyKeys("risk", "cost");
        // 并行成员的 final_output 必须汇总各成员输出，不能只保留最后一个成员的输出
        assertThat(String.valueOf(((Map<?, ?>) result.getData()).get("final_output")))
                .contains("## risk\n\nt-risk").contains("## cost\n\nt-cost");
    }

    @Test
    void originalModeWithoutAgentsRejected() {
        WorkflowRunTool tool = new WorkflowRunTool(new DaWorkflowRunner(member -> (userInput, subGoal) -> "x", 1));

        ToolOutput result = asToolOutput(tool.invoke(Map.of("mode", "pipeline", "goal", "x"), Map.of()));

        assertThat(result.getError()).contains("Either 'teamName' or 'agents'");
    }

    @Test
    void duplicateDispatchInSameSessionRejected() {
        WorkflowRunTool tool = new WorkflowRunTool(new DaWorkflowRunner(member -> (userInput, subGoal) -> "x", 1));
        Map<String, Object> args = Map.of("mode", "parallel", "goal", "D1", "agents", List.of(
                Map.of("id", "a", "task", "D1 第一批：第 1-6 章"), Map.of("id", "b", "task", "D1 第一批：第 7-12 章")));

        ToolOutput first = asToolOutput(tool.invoke(args, Map.of()));
        ToolOutput second = asToolOutput(tool.invoke(args, Map.of()));

        assertThat(first.isSuccess()).isTrue();
        assertThat(second.isSuccess()).isFalse();
        assertThat(second.getError()).contains("重复派发检测");
    }

    @Test
    void failedDispatchCanBeRetriedAsIs() {
        // 成员模型调用失败中断后，原样重试必须放行；成功完成后才纳入重复派发检测
        java.util.concurrent.atomic.AtomicBoolean isFirstCall = new java.util.concurrent.atomic.AtomicBoolean(true);
        WorkflowRunTool tool = new WorkflowRunTool(new DaWorkflowRunner(member -> (userInput, subGoal) -> {
            if (isFirstCall.getAndSet(false)) {
                throw new IllegalStateException("model call failed: transport failure");
            }
            return "x";
        }, 1));
        Map<String, Object> args = Map.of("mode", "parallel", "goal", "调研", "agents", List.of(
                Map.of("id", "a", "task", "调研重试：技术视角"), Map.of("id", "b", "task", "调研重试：成本视角")));

        ToolOutput failed = asToolOutput(tool.invoke(args, Map.of()));
        ToolOutput retried = asToolOutput(tool.invoke(args, Map.of()));
        ToolOutput repeated = asToolOutput(tool.invoke(args, Map.of()));

        assertThat(failed.isSuccess()).isFalse();
        assertThat(failed.getError()).contains("workflow_run failed").contains("transport failure");
        assertThat(retried.isSuccess()).as("error=" + retried.getError()).isTrue();
        assertThat(repeated.isSuccess()).as("成功完成的那次照旧算进重复检测").isFalse();
        assertThat(repeated.getError()).contains("重复派发检测");
    }

    @Test
    void longStepOutputsSavedUnderWorkflowDirectory(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path root)
            throws java.io.IOException {
        String longOutput = "长".repeat(3000);
        WorkflowRunTool tool = new WorkflowRunTool(new DaWorkflowRunner(member -> (userInput, subGoal) -> longOutput,
                1), root);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("template", "research-pipeline", "question", "q"),
                Map.of()));

        Map<?, ?> step = stepById((Map<?, ?>) result.getData(), "search");
        String file = String.valueOf(step.get("output_file"));
        assertThat(file).startsWith("workflows/wf-").endsWith("/search_output.md");
        assertThat(String.valueOf(step.get("output"))).hasSizeLessThan(1700).contains("完整内容见 " + file);
        assertThat(java.nio.file.Files.readString(root.resolve(file))).isEqualTo(longOutput);
    }

    @Test
    void exceptionOutsideCatchSurfaceEscapesUnmasked() {
        // catch 面外失败（绑定/工厂期抛非枚举运行时异常）
        // 经 finally 兜底补发 failed 事件后,原异常必须原样逃逸——不被吞、不换型。
        // 事件面由 /push-stream 端点的执行级用例覆盖，此处锁定异常保真。
        DaWorkflowRunner runner = new DaWorkflowRunner(member -> {
            throw new UnsupportedOperationException("backend config missing");
        }, 1);
        WorkflowRunTool tool = new WorkflowRunTool(runner);

        assertThatThrownBy(() -> tool.invoke(Map.of(
                "blueprint", """
                        blueprint:
                          id: outside-catch
                          type: single
                          members: [{id: only, instruction: i}]
                        """,
                "question", "q"), Map.of()))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("backend config missing");
    }
}
