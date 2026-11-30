/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static com.openjiuwen.agents.orchestration.JsonValues.asList;
import static com.openjiuwen.agents.orchestration.JsonValues.asMap;
import static com.openjiuwen.agents.orchestration.JsonValues.asText;
import static com.openjiuwen.agents.orchestration.JsonValues.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 调度器带观察者：每步一份成员活动记录（完整输入、送达的消息、工具调用、结局），绑定到步骤分支；
 * subagent_transcript 按分支给出成员 id、输入与工具调用，根分支列出全部成员，另可按委托任务 id 查。
 */
class MemberObservationTest {
    private static final String PIPELINE = """
            blueprint:
              id: observed-pipeline
              type: pipeline
              members:
                - {id: searcher, instruction: "[角色] 检索员\\n检索资料"}
                - {id: writer, instruction: 写作}
              steps:
                - {id: s1, member: searcher}
                - {id: s2, member: writer}
            """;

    @Test
    void observedRunRecordsInputMessagesToolCallsAndBranches() {
        RunTranscripts transcripts = new RunTranscripts();
        RunTranscripts.Run run = transcripts.begin("sess", "wf-1", "问题");
        List<MemberActivity.Kind> kinds = new CopyOnWriteArrayList<>();
        BlueprintSpec spec = BlueprintLoader.load(PIPELINE);
        ActivityAwareExecutor searcher = (userInput, subGoal, activity) -> {
            activity.toolStarted("c1", "kb_search", "{\"query\":\"固态\"}");
            activity.toolFinished("c1", "kb_search", false, "3 hits");
            return "检索结果 A";
        };
        SubAgentExecutor writer = (userInput, subGoal) -> "报告";
        Map<String, List<String>> inbox = new HashMap<>(Map.of("writer", List.of("注明来源")));

        BlueprintResult result;
        try (BlueprintScheduler scheduler = new BlueprintScheduler(run.forest(), 1,
                member -> Optional.ofNullable(inbox.remove(member)).orElse(List.of()),
                run.observer(spec, (a, kind, payload) -> kinds.add(kind)))) {
            result = scheduler.execute(spec, Map.of("searcher", searcher, "writer", writer), "问题");
        }

        List<MemberActivity> activities = run.activities();
        assertThat(activities).extracting(activity -> activity.summary().get("step_id")).containsExactly("s1", "s2");
        assertThat(activities.get(0).summary().get("role")).isEqualTo("检索员");
        assertThat(activities.get(0).snapshot()).containsEntry("tool_call_count", 1)
                .containsEntry("status", "completed");
        Map<String, Object> second = activities.get(1).snapshot();
        assertThat(asText(second.get("input"))).contains("检索结果 A").contains("[pending messages]")
                .contains("[user input]\n问题");
        assertThat(second).containsEntry("messages_received", List.of("注明来源"))
                .containsEntry("tool_call_count", 0);
        String writerBranch = result.outcomes().get("s2").branchId();
        assertThat(run.activityOf(writerBranch)).containsSame(activities.get(1));
        assertThat(kinds).containsSubsequence(MemberActivity.Kind.START, MemberActivity.Kind.TOOL_CALL,
                MemberActivity.Kind.TOOL_RESULT, MemberActivity.Kind.COMPLETE, MemberActivity.Kind.START,
                MemberActivity.Kind.COMPLETE);
    }

    @Test
    void skippedStepGetsSkippedRecordAndFailureKeepsMessage() {
        RunTranscripts.Run run = new RunTranscripts().begin("sess", "wf-2", "q");
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: skip-dag
                  type: dag
                  members:
                    - {id: a, instruction: 先做}
                    - {id: b, instruction: 后做}
                  steps:
                    - {id: s1, member: a}
                    - {id: s2, member: b, depends_on: [s1], skip_if: DEPS_INCONCLUSIVE}
                """);
        try (BlueprintScheduler scheduler = new BlueprintScheduler(run.forest(), 1, null,
                run.observer(spec, null))) {
            scheduler.execute(spec, Map.of("a", (u, g) -> "", "b", (u, g) -> "never"), "q");
        }
        RunTranscripts.Run failing = new RunTranscripts().begin("sess", "wf-3", "q");
        BlueprintSpec single = BlueprintLoader.load("""
                blueprint:
                  id: boom
                  type: single
                  members: [{id: a, instruction: 做}]
                  steps: [{id: s1, member: a}]
                """);
        try (BlueprintScheduler scheduler = new BlueprintScheduler(failing.forest(), 1, null,
                failing.observer(single, null))) {
            assertThatThrownBy(() -> scheduler.execute(single, Map.of("a", (u, g) -> {
                throw new IllegalStateException("model down");
            }), "q")).isInstanceOf(BlueprintException.class);
        }

        assertThat(run.activities()).extracting(MemberActivity::status)
                .containsExactly(MemberActivity.STATUS_COMPLETED, MemberActivity.STATUS_SKIPPED);
        assertThat(failing.activities().get(0).summary()).containsEntry("status", "failed")
                .containsEntry("error", "model down");
    }

    @Test
    void transcriptShowsMemberDetailsRootMembersAndDelegatedTasks() {
        RunTranscripts transcripts = new RunTranscripts();
        RunTranscripts.Run run = transcripts.begin("sess", "wf-1", "问题");
        BlueprintSpec spec = BlueprintLoader.load(PIPELINE);
        ActivityAwareExecutor searcher = (userInput, subGoal, activity) -> {
            activity.toolStarted("c1", "kb_search", "{\"query\":\"固态\"}");
            activity.toolFinished("c1", "kb_search", false, "3 hits");
            return "长".repeat(SubagentTranscriptTool.PHASE_CHARS + 100);
        };
        BlueprintResult result;
        try (BlueprintScheduler scheduler = new BlueprintScheduler(run.forest(), 1, null,
                run.observer(spec, null))) {
            result = scheduler.execute(spec, Map.of("searcher", searcher, "writer", (u, g) -> "报告"), "问题");
        }
        MemberActivity delegated = new MemberActivity(null, "delegate-agent", "子Agent", null);
        delegated.record("调研", List.of(), () -> "ok");
        SubagentTranscriptTool tool = new SubagentTranscriptTool(transcripts, () -> "sess",
                id -> "task-1".equals(id) ? Optional.of(delegated) : Optional.empty());

        Map<?, ?> branch = data(tool, run.qualify(result.outcomes().get("s1").branchId()));
        Map<?, ?> roots = data(tool, "roots");
        Map<?, ?> task = data(tool, "task-1");

        Map<?, ?> member = asMap(asMap(branch.get("branch")).get("member"));
        assertThat(member.get("member_id")).isEqualTo("searcher");
        assertThat(asText(member.get("input"))).contains("检索资料");
        assertThat(asList(member.get("tool_calls"))).hasSize(1);
        String phase = asText(asList(asMap(branch.get("branch")).get("phases")).get(0));
        assertThat(phase).contains("…[truncated 100 chars]");
        Map<?, ?> root = asMap(asList(roots.get("roots")).get(0));
        assertThat(asList(root.get("members"))).hasSize(2);
        assertThat(map(task.get("member"))).containsEntry("member_id", "delegate-agent");
    }

    private static Map<?, ?> data(final SubagentTranscriptTool tool, final String branchId) {
        Object result = tool.invoke(Map.of("branch_id", branchId), Map.of());
        assertThat(result).isInstanceOf(ToolOutput.class);
        if (!(result instanceof ToolOutput output)) {
            return Map.of();
        }
        assertThat(output.isSuccess()).as(String.valueOf(output.getError())).isTrue();
        return asMap(output.getData());
    }
}
