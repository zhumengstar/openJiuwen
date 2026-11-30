/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import static com.openjiuwen.da.testsupport.ToolResults.data;
import static com.openjiuwen.da.testsupport.ToolResults.list;
import static com.openjiuwen.da.testsupport.ToolResults.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.openjiuwen.agents.orchestration.ActivityAwareExecutor;
import com.openjiuwen.agents.orchestration.MemberActivity;
import com.openjiuwen.agents.orchestration.SubagentTranscriptTool;
import com.openjiuwen.da.compat.DaEventEnvelope;
import com.openjiuwen.da.compat.DaSessionEventTap;
import com.openjiuwen.da.compat.DaTaskEventBuffer;
import com.openjiuwen.da.testsupport.ToolResults;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextHolder;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 编排成员的进度以 workflow_event（原版 DA 的 workflow_* 形状）写进发起任务的 SSE；
 * 成员的输入、工具调用进运行记录（subagent_transcript / workflow_run / task_output 可见）；send_message 有投递回执。
 */
class DaMemberProgressTest {
    private static final String SESSION = "sess-member-progress";

    private static final String BLUEPRINT = "blueprint:\n  id: team-council\n  type: parallel\n"
            + "  members: [{id: tech, instruction: \"[角色] 技术专家\\n技术视角\"}, {id: cost, instruction: 成本视角}]\n";

    private DaTaskEventBuffer buffer;

    @BeforeEach
    void openSession() {
        buffer = new DaTaskEventBuffer(1000, 60_000L);
        DaToolContextHolder.set(new DaToolContext(SESSION, "tenant", List.of()));
        DaSessionEventTap.open(SESSION, "task-A", buffer);
    }

    @AfterEach
    void closeSession() {
        DaSessionEventTap.close(SESSION, "task-A");
        DaSessionEventTap.close(SESSION, "task-B");
        DaToolContextHolder.clear();
        buffer.destroy();
    }

    @Test
    void workflowRunStreamsMemberEventsAndKeepsMemberRecords() {
        DaWorkflowRunner runner = new DaWorkflowRunner(
                member -> (ActivityAwareExecutor) (userInput, goal, activity) -> {
                    activity.toolStarted("c-" + goal.length(), "kb_search", "{\"query\":\"固态电池\"}");
                    activity.toolFinished("c-" + goal.length(), "kb_search", false, "{\"hits\":2}");
                    return "结论";
                }, 1);
        runner.getSendMessage().invoke(Map.of("target", "all", "content", "数字注明来源"), Map.of());

        String workflowId = runner.run(BLUEPRINT, "评估固态电池").workflowId();

        List<Map<String, Object>> events = workflowEvents("task-A");
        assertThat(events).extracting(event -> event.get("type")).containsExactly("workflow_start",
                "workflow_agent_start", "workflow_agent_tool_call", "workflow_agent_tool_result",
                "workflow_agent_complete", "workflow_agent_start", "workflow_agent_tool_call",
                "workflow_agent_tool_result", "workflow_agent_complete", "workflow_complete");
        assertThat(events).allSatisfy(event -> assertThat(event.get("workflowId")).isEqualTo(workflowId));
        assertThat(events.get(0)).containsEntry("sessionId", SESSION).containsEntry("mode", "council")
                .containsEntry("agentCount", 2);
        assertThat(events.get(1)).containsEntry("agentId", "tech").containsEntry("role", "技术专家")
                .containsEntry("messageCount", 1);
        assertThat(events.get(1).get("task")).isInstanceOf(String.class).asString().contains("技术视角")
                .contains("数字注明来源");
        assertThat(events.get(2)).containsEntry("toolName", "kb_search");
        assertThat(events.get(9)).containsEntry("status", "completed");

        SubagentTranscriptTool transcript = new SubagentTranscriptTool(runner.getTranscripts(),
                DaOrchestrationScope::currentKey, id -> Optional.empty());
        Map<String, Object> roots = data(transcript.invoke(Map.of("branch_id", "roots"), Map.of()));
        Map<String, Object> root = map(list(roots.get("roots")).get(0));
        assertThat(list(root.get("members"))).hasSize(2);
    }

    @Test
    void workflowRunResultAndStatusShowMemberSummariesAndDelivery() {
        DaWorkflowRunner runner = new DaWorkflowRunner(member -> (userInput, goal) -> "ok", 1);
        DaTaskBoard board = new DaTaskBoard(1);
        Map<String, Object> receipt = data(runner.getSendMessage()
                .invoke(Map.of("target", "tech", "content", "看第 3 章"), Map.of()));
        WorkflowRunTool tool = new WorkflowRunTool(runner);

        Map<String, Object> result = data(tool.invoke(Map.of("blueprint", BLUEPRINT, "question", "q"), Map.of()));
        Map<String, Object> status = data(new WorkflowStatusTool(board, runner.getTranscripts(),
                runner.getSendMessage()).invoke(Map.of("action", "list"), Map.of()));

        assertThat(receipt.get("message_id")).isEqualTo("msg-1");
        assertThat(receipt.get("queued_for")).isEqualTo(List.of("tech"));
        assertThat(receipt.get("warning")).as("本会话还没有 tech 成员").isNotNull();
        Map<String, Object> techStep = map(list(result.get("steps")).get(0));
        assertThat(techStep).containsEntry("member", "tech");
        // branch_id 带运行前缀时，成员摘要仍能正确关联
        assertThat(String.valueOf(techStep.get("branch_id"))).startsWith("r1/");
        assertThat(map(techStep.get("member_summary"))).containsEntry("member_id", "tech")
                .containsEntry("message_count", 1).containsEntry("status", "completed");
        Map<String, Object> message = map(list(status.get("messages")).get(0));
        Map<String, Object> delivery = map(list(message.get("delivered_to")).get(0));
        assertThat(delivery.get("member_id")).isEqualTo("tech");
        assertThat(delivery.get("workflow_id")).isEqualTo(result.get("workflow_id"));
        assertThat(message.get("queued_for")).isEqualTo(List.of());
        Map<String, Object> again = data(runner.getSendMessage()
                .invoke(Map.of("target", "tech", "content", "补充"), Map.of()));
        Map<String, Object> recipient = map(list(again.get("recipients")).get(0));
        assertThat(recipient.get("state")).as("成员最近一次运行的状态").isEqualTo("completed");
        assertThat(again).doesNotContainKey("warning");
        board.close();
    }

    @Test
    void delegateTaskReportsProgressSummaryAndTranscript() {
        DaTaskBoard board = new DaTaskBoard(1);
        DaWorkflowRunner.Delegate delegate = (goal, activity) -> {
            activity.toolStarted("d1", "web_search", "{\"q\":\"x\"}");
            activity.toolFinished("d1", "web_search", false, "results");
            return "done:" + goal;
        };
        DelegateTaskTool tool = new DelegateTaskTool(board, delegate);

        Map<String, Object> submitted = data(tool.invoke(Map.of("goal", "调研 A"), Map.of()));
        String taskId = String.valueOf(submitted.get("task_id"));
        Map<String, Object> status = awaitDone(board, taskId);

        assertThat(submitted.get("workflow_id")).asString().startsWith("wf-");
        assertThat(status).containsEntry("status", "completed");
        assertThat(map(status.get("member"))).containsEntry("member_id", DelegateTaskTool.AGENT_ID)
                .containsEntry("tool_call_count", 1);
        List<Map<String, Object>> events = workflowEvents("task-A");
        assertThat(events).extracting(event -> event.get("type")).containsExactly("workflow_start",
                "workflow_agent_start", "workflow_agent_tool_call", "workflow_agent_tool_result",
                "workflow_agent_complete", "workflow_complete");
        assertThat(events.get(0)).containsEntry("teamName", "delegate").containsEntry("mode", "single");
        SubagentTranscriptTool transcript = new SubagentTranscriptTool(new DaWorkflowRunner(m -> null, 1)
                .getTranscripts(), DaOrchestrationScope::currentKey, board::activityOf);
        Map<String, Object> member = map(data(transcript.invoke(Map.of("branch_id", taskId), Map.of()))
                .get("member"));
        assertThat(member.get("input")).isEqualTo("调研 A");
        assertThat(list(member.get("tool_calls"))).hasSize(1);
        board.close();
    }

    @Test
    void eventsFollowTheLiveTaskAndReannounceTheWorkflow() {
        DaWorkflowEvents events = DaWorkflowEvents.start(SESSION, "wf-x",
                new DaWorkflowEvents.StartInfo("delegate", "single", "goal", 1));
        MemberActivity activity = new MemberActivity(null, "delegate-agent", "子Agent", events.listener());
        activity.begin("goal", List.of());
        DaSessionEventTap.close(SESSION, "task-A");
        activity.toolStarted("c1", "grep", "{}");
        DaSessionEventTap.open(SESSION, "task-B", buffer);
        activity.toolFinished("c1", "grep", false, "ok");
        activity.finish("done");
        events.complete("completed", 5L, 1);

        assertThat(workflowEvents("task-A")).extracting(event -> event.get("type"))
                .containsExactly("workflow_start", "workflow_agent_start");
        assertThat(workflowEvents("task-B")).extracting(event -> event.get("type")).containsExactly(
                "workflow_start", "workflow_agent_start", "workflow_agent_tool_result", "workflow_agent_complete",
                "workflow_complete");
    }

    private List<Map<String, Object>> workflowEvents(final String taskId) {
        return buffer.getEventsSince(taskId, null).stream()
                .filter(envelope -> DaWorkflowEvents.SSE_EVENT.equals(envelope.event()))
                .map(DaEventEnvelope::data).map(ToolResults::map).toList();
    }

    // 等委托任务连同成员活动都收尾；任务板按会话隔离，要在持有会话上下文的测试线程里查
    private static Map<String, Object> awaitDone(final DaTaskBoard board, final String taskId) {
        return await("task " + taskId + " finished").atMost(Duration.ofSeconds(4)).pollInterval(Duration.ofMillis(20))
                .pollInSameThread()
                .until(() -> board.statusOf(taskId).filter(status -> !"running".equals(status.get("status"))
                        && status.get("member") instanceof Map<?, ?> member
                        && "completed".equals(member.get("status"))), Optional::isPresent).orElseThrow();
    }
}
