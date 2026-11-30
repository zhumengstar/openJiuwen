/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.da.testsupport.RailContexts;
import com.openjiuwen.da.testsupport.ToolResults;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * TodoProgressRail：按 core todo_* 的入参与结果跟踪会话待办清单，写出前端进度面板能解析的 todo_update。
 */
class TodoProgressRailTest {
    /** 前端 store 解析 todo_update 的正则（deep-analyze-front frontend/src/store/chat.ts onTodoUpdate）。 */
    private static final Pattern FRONTEND_LINE =
            Pattern.compile("[⬜🔄✅]\\s+\\[([^\\]]+)\\]\\s+(.+?)\\s*\\((pending|in_progress|completed)\\)");

    private static final String CREATED = "Successfully created 3 task(s):\n"
            + "  [→] task_id: a1 , content: 检索资料\n"
            + "  [ ] task_id: a2 , content: 撰写报告 (model: m1)\n"
            + "  [ ] task_id: a3 , content: 推送结果\n\n"
            + "Next step: Immediately execute task '检索资料'";

    private final TodoProgressRail rail = new TodoProgressRail();

    @Test
    void create_thenModify_rendersWholeListInFrontendFormat() {
        Optional<String> created = rail.apply("s1", "todo_create", Map.of(), Map.of("message", CREATED));

        assertThat(created).contains("🔄 [a1] 检索资料 (in_progress)\n⬜ [a2] 撰写报告 (pending)\n⬜ [a3] 推送结果 (pending)");
        assertThat(FRONTEND_LINE.matcher(created.orElseThrow()).results().count()).isEqualTo(3);

        Optional<String> updated = rail.apply("s1", "todo_modify", Map.of("action", "update", "todos", List.of(
                Map.of("id", "a1", "status", "completed"), Map.of("id", "a2", "status", "in_progress"))),
                Map.of("message", "Successfully updated 2 task(s)"));
        assertThat(updated).contains("✅ [a1] 检索资料 (completed)\n🔄 [a2] 撰写报告 (in_progress)\n⬜ [a3] 推送结果 (pending)");

        Optional<String> cancelled = rail.apply("s1", "todo_modify", Map.of("action", "cancel", "ids", List.of("a3")),
                Map.of("message", "Successfully cancelled 1 task(s) (IDs: a3)"));
        assertThat(cancelled.orElseThrow()).as("已取消的不列出（前端正则不认 cancelled）").doesNotContain("a3");
    }

    @Test
    void appendInsertDeleteAndList_keepOrderAndStatuses() {
        rail.apply("s2", "todo_create", Map.of(), Map.of("message", CREATED));
        rail.apply("s2", "todo_modify", Map.of("action", "append", "todos", List.of(
                Map.of("id", "a4", "content", "复核", "status", "pending"))),
                Map.of("message", "Successfully appended 1"));
        rail.apply("s2", "todo_modify", Map.of("action", "insert_after", "todo_data", Map.of("target_id", "a1",
                "items", List.of(Map.of("id", "a1b", "content", "补充检索")))), Map.of("message", "Successfully inserted"));
        rail.apply("s2", "todo_modify", Map.of("action", "delete", "ids", List.of("a3")),
                Map.of("message", "Successfully deleted 1 task(s) (IDs: a3)"));

        Optional<String> listed = rail.apply("s2", "todo_list", Map.of(), Map.of("tasks", List.of(
                Map.of("id", "a2", "content", "撰写报告", "status", "in_progress"))));

        assertThat(listed.orElseThrow().lines().map(line -> line.substring(line.indexOf('[') + 1, line.indexOf(']'))))
                .containsExactly("a1", "a1b", "a2", "a4");
        assertThat(listed.orElseThrow()).contains("🔄 [a2] 撰写报告 (in_progress)");
    }

    @Test
    void newCoreListWithoutCompletedItems_keepsThemCompleted() {
        // core f68f4da6 起 todo_list 不再列出已完成的待办；清单里它们仍应显示为已完成，不能被当成删掉
        rail.apply("s8", "todo_create", Map.of(), Map.of("message", CREATED));
        rail.apply("s8", "todo_modify", Map.of("action", "update", "todos", List.of(
                Map.of("id", "a1", "status", "completed"), Map.of("id", "a2", "status", "in_progress"))),
                Map.of("message", "Successfully updated 2 task(s)"));

        Optional<String> listed = rail.apply("s8", "todo_list", Map.of(), Map.of("tasks", List.of(
                Map.of("id", "a2", "content", "撰写报告", "status", "in_progress", "depends_on", List.of()),
                Map.of("id", "a3", "content", "推送结果", "status", "pending", "depends_on", List.of()))));

        assertThat(listed).as("与已知清单一致，不重复发").isEmpty();
        Optional<String> next = rail.apply("s8", "todo_modify", Map.of("action", "update", "todos", List.of(
                Map.of("id", "a2", "status", "completed"))), Map.of("message", "Successfully updated 1 task(s)"));
        assertThat(next).contains("✅ [a1] 检索资料 (completed)\n✅ [a2] 撰写报告 (completed)\n⬜ [a3] 推送结果 (pending)");
    }

    @Test
    void failedModifyAndUnchangedList_emitNothing() {
        rail.apply("s3", "todo_create", Map.of(), Map.of("message", CREATED));

        assertThat(rail.apply("s3", "todo_modify", Map.of("action", "delete", "ids", List.of("zz")),
                Map.of("message", "No tasks deleted: None of the provided IDs (zz) were found"))).isEmpty();
        assertThat(rail.apply("s3", "todo_list", Map.of(), Map.of("tasks", List.of(
                Map.of("id", "a1", "content", "检索资料", "status", "in_progress"))))).isEmpty();
        assertThat(rail.apply("s3", "todo_get", Map.of(), Map.of("todo", Map.of("id", "a1")))).isEmpty();
    }

    @Test
    void sessionsAreTrackedSeparately() {
        rail.apply("s4", "todo_create", Map.of(), Map.of("message", CREATED));

        Optional<String> other = rail.apply("s5", "todo_modify", Map.of("action", "update", "todos",
                List.of(Map.of("id", "a1", "status", "completed"))),
                Map.of("message", "Successfully updated 1 task(s)"));

        assertThat(other).as("另一会话没有清单，改动对不上任何条目").isEmpty();
    }

    @Test
    void afterToolCall_writesTodoUpdateChunkOnlyForSuccessfulTodoTools() {
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn("s6");

        rail.afterToolCall(ctx(session, "todo_create", "{}", Map.of("message", CREATED)));
        rail.afterToolCall(ctx(session, "read_file", "{}", Map.of("message", CREATED)));
        rail.afterToolCall(ctx(session, "todo_modify", "{\"action\":\"update\",\"todos\":[{\"id\":\"a1\"}]}",
                ToolOutput.builder().success(false).error("boom").build()));

        ArgumentCaptor<OutputSchema> chunks = ArgumentCaptor.forClass(OutputSchema.class);
        verify(session).writeStream(chunks.capture());
        assertThat(chunks.getValue().getType()).isEqualTo(TodoProgressRail.CHUNK_TYPE);
        assertThat(chunks.getValue().getPayload()).isInstanceOfSatisfying(Map.class, payload -> {
            assertThat(payload.get("action")).isEqualTo("bulk_set");
            assertThat(String.valueOf(payload.get("todos"))).startsWith("🔄 [a1] 检索资料 (in_progress)");
        });
    }

    @Test
    void afterToolCall_resultAlreadyJsonText_stillTracked() {
        // 装配里 DaToolResultJsonRail（110）先跑，ToolOutput 结果到这里已是 JSON 文本
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn("s7");
        String created = "{\"message\":\"" + CREATED.replace("\n", "\\n") + "\"}";

        rail.afterToolCall(ctx(session, "todo_create", "{}", created));
        rail.afterToolCall(ctx(session, "todo_modify", "{\"action\":\"delete\",\"ids\":[\"a3\"]}",
                "{\"error\":\"boom\"}"));

        ArgumentCaptor<OutputSchema> chunks = ArgumentCaptor.forClass(OutputSchema.class);
        verify(session).writeStream(chunks.capture());
        assertThat(String.valueOf(ToolResults.map(chunks.getValue().getPayload()).get("todos")))
                .contains("[a3] 推送结果 (pending)");
    }

    @Test
    void afterToolCall_withoutSession_isNoop() {
        AgentSessionApi session = mock(AgentSessionApi.class);

        rail.afterToolCall(ctx(session, "todo_create", "{}", Map.of("message", CREATED)));

        verify(session, never()).writeStream(any());
    }

    @Test
    void sameToolCallSeenTwice_acrossRailInstances_emitsOnce() {
        // 一次 insert_before 回调重复触发时，面板里新项不能出现多份
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn("s8");
        AgentCallbackContext first = ctx(session, "todo_create", "{}", Map.of("message", CREATED));
        RailContexts.toolInputs(first).setToolCall(new ToolCall("dup-call-s8", "function", "todo_create", "{}", 0));

        rail.afterToolCall(first);
        new TodoProgressRail().afterToolCall(first);

        verify(session).writeStream(any());
    }

    private static AgentCallbackContext ctx(final AgentSessionApi session, final String toolName, final String args,
            final Object result) {
        AgentCallbackContext ctx = RailContexts.toolCall(toolName, args, result);
        ctx.setSession(session);
        return ctx;
    }
}
