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

import com.openjiuwen.agents.reactrails.toolkit.CancellationRail;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * MemberActivity：成员收到的输入、送达的消息、工具调用与结果、结局都记下来并逐项报告，文本按上限截断。
 */
class MemberActivityTest {
    @Test
    void recordsInputMessagesToolCallsAndOutputInOrder() {
        List<MemberActivity.Kind> kinds = new ArrayList<>();
        List<Map<String, Object>> payloads = new ArrayList<>();
        MemberActivity activity = new MemberActivity("s1", "tech", "技术专家", (a, kind, payload) -> {
            kinds.add(kind);
            payloads.add(payload);
        });

        String output = activity.record("评估固态电池\n\n[pending messages]\n数字注明来源", List.of("数字注明来源"), () -> {
            activity.toolStarted("call-1", "kb_search",
                    "{\"query\":\"固态电池\",\"password\":\"p@ss\",\"__da_session\":\"s-1\"}");
            activity.toolFinished("call-1", "kb_search", false, "{\"hits\":3}");
            activity.modelResponded("找到 3 条资料");
            return "结论：2027 年小批量";
        });

        assertThat(output).isEqualTo("结论：2027 年小批量");
        assertThat(kinds).containsExactly(MemberActivity.Kind.START, MemberActivity.Kind.TOOL_CALL,
                MemberActivity.Kind.TOOL_RESULT, MemberActivity.Kind.CHUNK, MemberActivity.Kind.COMPLETE);
        assertThat(payloads.get(0)).containsEntry("agentId", "tech").containsEntry("role", "技术专家")
                .containsEntry("messageCount", 1);
        assertThat(payloads.get(1)).containsEntry("toolName", "kb_search");
        assertThat(map(payloads.get(1).get("input"))).containsEntry("query", "固态电池")
                .containsEntry("password", "***").doesNotContainKey("__da_session");
        assertThat(payloads.get(2)).containsEntry("output", "{\"hits\":3}").containsEntry("status", "completed");
        assertThat(payloads.get(4)).containsEntry("status", "completed").containsEntry("toolCallCount", 1);
        Map<String, Object> snapshot = activity.snapshot();
        assertThat(snapshot).containsEntry("member_id", "tech").containsEntry("step_id", "s1")
                .containsEntry("status", "completed").containsEntry("messages_received", List.of("数字注明来源"));
        assertThat(asText(snapshot.get("input"))).contains("[pending messages]");
        List<?> calls = asList(snapshot.get("tool_calls"));
        assertThat(calls).hasSize(1);
        Map<?, ?> call = asMap(calls.get(0));
        assertThat(call.get("tool")).isEqualTo("kb_search");
        assertThat(asText(call.get("args"))).contains("固态电池").contains("***").doesNotContain("p@ss")
                .doesNotContain("__da_session");
        assertThat(call.get("result")).isEqualTo("{\"hits\":3}");
    }

    @Test
    void longInputArgumentsAndResultsAreTruncated() {
        List<Map<String, Object>> payloads = new ArrayList<>();
        MemberActivity activity = new MemberActivity("s1", "m", "", (a, kind, payload) -> payloads.add(payload));
        String longText = "x".repeat(9000);
        String chunk = "z".repeat(150);

        activity.begin(longText, List.of("y".repeat(900)));
        activity.toolStarted("c1", "read_file", Map.of("path", "a.md", "content", longText));
        activity.toolFinished("c1", "read_file", false, longText);
        activity.toolStarted("c2", "write_file", Map.of("a", chunk, "b", chunk, "c", chunk, "d", chunk,
                "e", chunk, "f", chunk, "g", chunk, "h", chunk));
        activity.finish(longText);

        assertThat(asText(payloads.get(0).get("task"))).hasSizeLessThan(MemberActivity.EVENT_TASK_CHARS + 40)
                .contains("…[truncated");
        assertThat(asText(asMap(payloads.get(1).get("input")).get("content")))
                .hasSizeLessThan(MemberActivity.EVENT_ARG_VALUE_CHARS + 40);
        assertThat(asText(payloads.get(2).get("output"))).hasSizeLessThan(MemberActivity.EVENT_RESULT_CHARS + 40);
        assertThat(map(payloads.get(3).get("input"))).containsOnlyKeys("preview");
        Map<String, Object> snapshot = activity.snapshot();
        assertThat(asText(snapshot.get("input"))).hasSizeLessThan(MemberActivity.INPUT_CHARS + 40);
        assertThat(snapshot).containsEntry("input_chars", 9000).containsEntry("output_chars", 9000);
        assertThat(asText(asList(snapshot.get("messages_received")).get(0)))
                .hasSizeLessThan(MemberActivity.MESSAGE_CHARS + 40);
        Map<?, ?> first = asMap(asList(snapshot.get("tool_calls")).get(0));
        assertThat(asText(first.get("args"))).hasSizeLessThan(MemberActivity.ARGS_CHARS + 40);
        assertThat(asText(first.get("result"))).hasSizeLessThan(MemberActivity.RESULT_CHARS + 40);
        Map<?, ?> unfinished = asMap(asList(snapshot.get("tool_calls")).get(1));
        assertThat(unfinished.get("status")).as("运行结束时没回来的调用").isEqualTo("error");
    }

    @Test
    void keepsAtMostMaxToolStepsButCountsAll() {
        MemberActivity activity = new MemberActivity(null, "delegate-agent", "子Agent", null);
        activity.begin("goal", null);
        for (int i = 0; i < MemberActivity.MAX_TOOL_STEPS + 10; i++) {
            activity.toolStarted(null, "grep", "{}");
            activity.toolFinished(null, "grep", false, "ok");
        }

        Map<String, Object> snapshot = activity.snapshot();

        assertThat(asList(snapshot.get("tool_calls"))).hasSize(MemberActivity.MAX_TOOL_STEPS);
        assertThat(snapshot).containsEntry("tool_call_count", MemberActivity.MAX_TOOL_STEPS + 10)
                .containsEntry("tool_calls_not_listed", 10).doesNotContainKey("step_id");
    }

    @Test
    void bodyExceptionLeavesRunFailedAndKeepsTheMessage() {
        MemberActivity activity = new MemberActivity("s1", "m", "", null);

        assertThatThrownBy(() -> activity.record("in", List.of(), () -> {
            throw new IllegalStateException("model down");
        })).isInstanceOf(IllegalStateException.class);
        activity.fail("model down");

        assertThat(activity.status()).isEqualTo(MemberActivity.STATUS_FAILED);
        assertThat(activity.summary()).containsEntry("error", "model down");
    }

    @Test
    void cancelledOutputAndSkipAreTheirOwnStatuses() {
        MemberActivity cancelled = new MemberActivity("s1", "m", "", null);
        cancelled.record("in", List.of(), () -> CancellationRail.CANCELLED_OUTPUT);
        MemberActivity skipped = new MemberActivity("s2", "n", "", null);
        skipped.skip("condition not met");
        skipped.finish("late");

        assertThat(cancelled.status()).isEqualTo(MemberActivity.STATUS_CANCELLED);
        assertThat(skipped.status()).isEqualTo(MemberActivity.STATUS_SKIPPED);
    }

    @Test
    void roleFallsBackToMemberIdAndClipKeepsShortText() {
        assertThat(new MemberActivity(null, "tech", " ", null).summary().get("role")).isEqualTo("tech");
        assertThat(MemberActivity.clip("short", 10)).isEqualTo("short");
        assertThat(MemberActivity.clip(null, 10)).isEmpty();
        assertThat(TeamBlueprints.roleOf("[任务上下文]\nctx\n\n---\n\n[角色] 成本分析师\n任务")).isEqualTo("成本分析师");
        assertThat(TeamBlueprints.roleOf("plain instruction")).isEmpty();
    }
}
