/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import static com.openjiuwen.da.testsupport.ToolResults.data;
import static com.openjiuwen.da.testsupport.ToolResults.list;
import static com.openjiuwen.da.testsupport.ToolResults.map;
import static com.openjiuwen.da.testsupport.ToolSessions.inSession;
import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.orchestration.BlueprintException;
import com.openjiuwen.agents.orchestration.SubagentTranscriptTool;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 运行时三工具契约测试——subagent_transcript / workflow_status / send_message。
 */
class RuntimeToolsTest {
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
    void transcriptListsRootsWhenIdIsRoots() {
        TraceForest forest = new TraceForest();
        forest.addRoot(new com.openjiuwen.agents.reactrails.loopforest.observability.LoopForestTrace(
                List.of("user-input"), com.openjiuwen.agents.reactrails.loopforest.observability.LoopForestTrace
                        .TerminalReason.PASSED, 0));
        SubagentTranscriptTool tool = new SubagentTranscriptTool(forest);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("branch_id", "roots"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat((List<?>) ((Map<?, ?>) result.getData()).get("roots")).hasSize(1);
    }

    @Test
    void transcriptReturnsBranchDetailWithChildrenAndPath() {
        TraceForest forest = new TraceForest();
        String rootId = forest.addRoot(
                new com.openjiuwen.agents.reactrails.loopforest.observability.LoopForestTrace(
                        List.of("root"), com.openjiuwen.agents.reactrails.loopforest.observability.LoopForestTrace
                                .TerminalReason.PASSED, 0)).branchId();
        String childId = forest.addFork(rootId, 0,
                new com.openjiuwen.agents.reactrails.loopforest.observability.LoopForestTrace(
                        List.of("child-output"),
                        com.openjiuwen.agents.reactrails.loopforest.observability.LoopForestTrace
                                .TerminalReason.PASSED, 0)).branchId();
        SubagentTranscriptTool tool = new SubagentTranscriptTool(forest);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("branch_id", childId), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        Map<?, ?> data = (Map<?, ?>) result.getData();
        assertThat((List<?>) data.get("children")).isEmpty();
        assertThat((List<?>) data.get("path_to_root")).map(Object::toString).contains(childId);
        assertThat(data.get("depth")).isEqualTo(1);
    }

    @Test
    void transcriptUnknownBranchReturnsError() {
        SubagentTranscriptTool tool = new SubagentTranscriptTool(new TraceForest());

        ToolOutput result = asToolOutput(tool.invoke(Map.of("branch_id", "no-such"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("branch not found");
    }

    @Test
    void workflowStatusListsAllTasks() throws InterruptedException {
        try (DaTaskBoard board = new DaTaskBoard(1)) {
            board.submit(() -> "done-1");
            board.submit(() -> "done-2");
            WorkflowStatusTool tool = new WorkflowStatusTool(board);
            Thread.sleep(100);

            ToolOutput result = asToolOutput(tool.invoke(Map.of("action", "list"), Map.of()));

            assertThat(result.isSuccess()).isTrue();
            List<?> tasks = (List<?>) ((Map<?, ?>) result.getData()).get("tasks");
            assertThat(tasks).hasSize(2);
        }
    }

    @Test
    void workflowStatusQueriesSingleTask() throws InterruptedException {
        try (DaTaskBoard board = new DaTaskBoard(1)) {
            String taskId = board.submit(() -> "result-42");
            Thread.sleep(100);
            WorkflowStatusTool tool = new WorkflowStatusTool(board);

            ToolOutput result = asToolOutput(tool.invoke(
                    Map.of("action", "status", "task_id", taskId), Map.of()));

            assertThat(result.isSuccess()).isTrue();
            assertThat(String.valueOf(((Map<?, ?>) result.getData()).get("status")))
                    .isEqualTo("completed");
            assertThat(String.valueOf(((Map<?, ?>) result.getData()).get("output")))
                    .isEqualTo("result-42");
        }
    }

    @Test
    void workflowStatusUnknownActionReturnsError() {
        WorkflowStatusTool tool = new WorkflowStatusTool(new DaTaskBoard(1));

        ToolOutput result = asToolOutput(tool.invoke(Map.of("action", "bad"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("unknown action");
    }

    @Test
    void sendMessageDirectedAndBroadcast() {
        SendMessageTool tool = new SendMessageTool();

        ToolOutput directed = asToolOutput(tool.invoke(
                Map.of("target", "writer", "content", "focus on section 2", "from", "searcher"), Map.of()));
        ToolOutput broadcast = asToolOutput(tool.invoke(
                Map.of("target", "all", "content", "deadline in 5 min", "from", "coordinator"), Map.of()));

        assertThat(directed.isSuccess()).isTrue();
        assertThat(broadcast.isSuccess()).isTrue();
        List<WorkflowMessage> writerMessages = tool.drain("writer");
        assertThat(writerMessages).as("定向1条+广播1条=2条").hasSize(2);
        assertThat(writerMessages.get(0).content()).contains("focus on section 2");
    }

    @Test
    void sendMessagesAreDrainedOnce() {
        SendMessageTool tool = new SendMessageTool();
        tool.invoke(Map.of("target", "analyst", "content", "msg-1", "from", "a"), Map.of());

        assertThat(tool.drain("analyst")).hasSize(1);
        assertThat(tool.drain("analyst")).as("取走即清").isEmpty();
    }

    @Test
    void broadcastReachesRegisteredMemberWithoutDirectedSend() {
        // 登记过的成员即使从未被定向发送，广播也必须可达，不能因收件箱尚未创建而丢消息。
        SendMessageTool tool = new SendMessageTool();
        tool.registerMember(DaOrchestrationScope.currentKey(), "fresh-member");

        tool.invoke(Map.of("target", "all", "content", "broadcast-hi", "from", "coordinator"),
                Map.of());

        List<WorkflowMessage> messages = tool.drain("fresh-member");
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0).content()).isEqualTo("broadcast-hi");
    }

    @Test
    void sendMessageMissingParamsRejected() {
        SendMessageTool tool = new SendMessageTool();

        ToolOutput result = asToolOutput(tool.invoke(Map.of("target", "", "content", ""), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("required");
    }
    @Test
    void messageProjectionReachesMemberSubGoal() {
        // B2 闭环：send_message 写入 → 调度器投影 → 成员 subGoal 携带（drain 消费面真接线）
        List<String> subGoals = new java.util.ArrayList<>();
        DaWorkflowRunner runner = new DaWorkflowRunner(member -> (userInput, subGoal) -> {
            subGoals.add(subGoal);
            return "ok";
        }, 1);
        asToolOutput(runner.getSendMessage().invoke(
                Map.of("target", "only", "content", "urgent ping"), Map.of()));

        runner.run("blueprint:\n  id: msg-projection\n  type: pipeline\n"
                + "  members: [{id: only, instruction: 直跑}]\n"
                + "  steps: [{id: s1, member: only}]\n", "q");

        assertThat(subGoals).hasSize(1);
        assertThat(subGoals.get(0)).contains("urgent ping").contains("[pending messages]");
    }

    @Test
    void eachRunGetsOwnRootAndRunsStayQueryable() {
        // 运行记录跨 run 存活（transcript 工具的查询前提），且每次运行一个根分支、不混进第一次运行的根
        DaWorkflowRunner runner = new DaWorkflowRunner(member -> (userInput, subGoal) -> "ok", 1);
        String blueprint = "blueprint:\n  id: forest-keep\n  type: pipeline\n"
                + "  members: [{id: only, instruction: 直跑}]\n"
                + "  steps: [{id: s1, member: only}]\n";
        runner.run(blueprint, "q1");
        runner.run(blueprint, "q2");
        SubagentTranscriptTool tool = new SubagentTranscriptTool(runner.getTranscripts(),
                DaOrchestrationScope::currentKey, id -> Optional.empty());

        List<?> roots = list(data(tool.invoke(Map.of("branch_id", "roots"), Map.of())).get("roots"));
        Map<String, Object> second = map(roots.get(1));
        Map<String, Object> detail = data(tool.invoke(Map.of("branch_id", second.get("branch_id")), Map.of()));

        assertThat(roots).hasSize(2);
        assertThat(map(roots.get(0)).get("phases")).isEqualTo(List.of("q1"));
        assertThat(second.get("phases")).isEqualTo(List.of("q2"));
        assertThat(second.get("branch_id")).isEqualTo("r2/b-1");
        assertThat(list(detail.get("children"))).as("第二次运行的步骤挂在自己的根下").hasSize(1);
    }

    @Test
    void orchestrationStateIsScopedToSession() {
        DaWorkflowRunner runner = new DaWorkflowRunner(member -> (userInput, subGoal) -> "ok", 1);
        String blueprint = "blueprint:\n  id: scoped\n  type: pipeline\n"
                + "  members: [{id: only, instruction: 直跑}]\n"
                + "  steps: [{id: s1, member: only}]\n";
        SubagentTranscriptTool transcript = new SubagentTranscriptTool(runner.getTranscripts(),
                DaOrchestrationScope::currentKey, id -> Optional.empty());
        try (DaTaskBoard board = new DaTaskBoard(1)) {
            WorkflowStatusTool status = new WorkflowStatusTool(board, runner.getTranscripts());
            String taskA = inSession("session-a", () -> {
                runner.run(blueprint, "question-of-a");
                return board.submit(() -> "secret-of-a");
            });

            Map<String, Object> listB = inSession("session-b", () -> data(status.invoke(Map.of("action", "list"),
                    Map.of())));
            ToolOutput queryB = inSession("session-b", () -> asToolOutput(
                    status.invoke(Map.of("action", "status", "task_id", taskA), Map.of())));
            Map<String, Object> rootsB = inSession("session-b", () -> data(
                    transcript.invoke(Map.of("branch_id", "roots"), Map.of())));
            Map<String, Object> listA = inSession("session-a", () -> data(status.invoke(Map.of("action", "list"),
                    Map.of())));

            assertThat(list(listB.get("tasks"))).as("另一会话看不到任务").isEmpty();
            assertThat(list(listB.get("workflows"))).as("另一会话看不到运行").isEmpty();
            assertThat(queryB.isSuccess()).isFalse();
            assertThat(list(rootsB.get("roots"))).isEmpty();
            assertThat(list(listA.get("tasks"))).hasSize(1);
            assertThat(list(listA.get("workflows"))).hasSize(1);
        }
    }

    @Test
    void messagesStayInSenderSessionAndEarlyBroadcastReachesNextRun() {
        List<String> subGoals = Collections.synchronizedList(new ArrayList<>());
        DaWorkflowRunner runner = new DaWorkflowRunner(member -> (userInput, subGoal) -> {
            subGoals.add(subGoal);
            return "ok";
        }, 1);
        String blueprint = "blueprint:\n  id: msg-scope\n  type: pipeline\n"
                + "  members: [{id: m1, instruction: 一}, {id: m2, instruction: 二}]\n"
                + "  steps: [{id: s1, member: m1}, {id: s2, member: m2}]\n";
        SendMessageTool send = runner.getSendMessage();
        inSession("session-b", () -> send.invoke(Map.of("target", "all", "content", "FROM_OTHER_SESSION"), Map.of()));
        inSession("session-a", () -> {
            send.invoke(Map.of("target", "all", "content", "EARLY_BROADCAST"), Map.of());
            send.invoke(Map.of("target", "m1", "content", "DIRECT_TO_M1"), Map.of());
            return runner.run(blueprint, "q");
        });
        List<String> firstRun = List.copyOf(subGoals);
        subGoals.clear();
        inSession("session-a", () -> runner.run(blueprint, "q2"));

        assertThat(firstRun).hasSize(2);
        assertThat(firstRun.get(0)).contains("EARLY_BROADCAST").contains("DIRECT_TO_M1");
        assertThat(firstRun.get(1)).contains("EARLY_BROADCAST").doesNotContain("DIRECT_TO_M1");
        assertThat(String.join("\n", firstRun)).as("别的会话的广播不投进来").doesNotContain("FROM_OTHER_SESSION");
        assertThat(String.join("\n", subGoals)).as("广播只投给发出后的下一次运行").doesNotContain("EARLY_BROADCAST");
    }

    @Test
    void broadcastQueuedForNextRunSurvivesAFailedRun() {
        // 广播排给“下一次运行”，那次失败了，重跑成功的那次成员也要收到
        List<String> subGoals = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean isFirstCall = new AtomicBoolean(true);
        DaWorkflowRunner runner = new DaWorkflowRunner(member -> (userInput, subGoal) -> {
            subGoals.add(member.id() + ":" + subGoal);
            if (isFirstCall.getAndSet(false)) {
                throw new IllegalStateException("model call failed");
            }
            return "ok";
        }, 1);
        String blueprint = "blueprint:\n  id: msg-retry\n  type: pipeline\n"
                + "  members: [{id: m1, instruction: 一}, {id: m2, instruction: 二}]\n"
                + "  steps: [{id: s1, member: m1}, {id: s2, member: m2}]\n";
        SendMessageTool send = runner.getSendMessage();
        inSession("session-retry", () -> send.invoke(Map.of("target", "all", "content", "NUMBERS_NEED_SOURCES"),
                Map.of()));

        boolean isFirstRunFailed = inSession("session-retry", () -> {
            try {
                runner.run(blueprint, "q");
                return false;
            } catch (BlueprintException ex) {
                return true;
            }
        });
        List<String> failedRun = List.copyOf(subGoals);
        subGoals.clear();
        Map<?, ?> pendingAfterFailure = inSession("session-retry", () -> send.receipts().get(0));
        inSession("session-retry", () -> runner.run(blueprint, "q"));
        List<String> retryRun = List.copyOf(subGoals);
        subGoals.clear();
        Map<?, ?> afterRetry = inSession("session-retry", () -> send.receipts().get(0));
        inSession("session-retry", () -> runner.run(blueprint, "q"));

        assertThat(isFirstRunFailed).isTrue();
        assertThat(failedRun).as("失败的那次 m1 开始执行时取走了广播；m2 没轮到").hasSize(1);
        assertThat(failedRun.get(0)).startsWith("m1:").contains("NUMBERS_NEED_SOURCES");
        assertThat(pendingAfterFailure.get("queued_for_next_run")).as("运行失败不算用掉").isEqualTo(true);
        assertThat(retryRun).as("重跑的两个成员都收到广播（m1 再给一次）").hasSize(2)
                .allSatisfy(goal -> assertThat(goal).contains("NUMBERS_NEED_SOURCES"));
        assertThat(list(afterRetry.get("delivered_to"))).as("两次运行的投递都留痕").hasSize(3);
        assertThat(afterRetry.get("queued_for_next_run")).isEqualTo(false);
        assertThat(String.join("\n", subGoals)).as("成功完成后不再投给之后的运行").doesNotContain("NUMBERS_NEED_SOURCES");
    }
}
