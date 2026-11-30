/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.customrest;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter.A2ASendCommand;
import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter.Context;
import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter.CustomRestError;
import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter.SseEvent;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

/**
 * 验证 MoaCustomRestAdapter 的行为及回归场景。
 *
 * @since 0.1.0
 */
class MoaCustomRestAdapterTest {
    private final MoaCustomRestAdapter adapter = new MoaCustomRestAdapter(new ObjectMapper());

    @Test
    void infoAndDebugLogsNeverContainFrameOrErrorPayloads() {
        Logger logger = org.junit.jupiter.api.Assertions.assertInstanceOf(Logger.class, LoggerFactory
                .getLogger(MoaCustomRestAdapter.class));
        Level original = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (Level level : List.of(Level.INFO, Level.DEBUG)) {
                logger.setLevel(level);
                appender.list.clear();
                Context context = new Context(Map.of(), Map.of("conversation_id", "private-session"), Map.of(),
                        Map.of("input", "private-input", "stream", true));
                adapter.toA2ARequest(context);
                Map<String, Object> data = Map.of("token", "private-token", "workspace", "private-workspace");
                Map<String, Object> custom = customRspData(customEventFrame(Map.of("event", "private-event",
                        "content", "private-content", "data", data)));
                assertThat(custom).containsEntry("content", "private-content").containsEntry("data", data);
                assertThat(customRspData(outputLineFrame("private-plaintext")))
                        .containsEntry("content", "private-plaintext");
                assertThat(appender.list).noneMatch(event -> event.getLevel().isGreaterOrEqual(Level.INFO));

                CustomRestError error = new CustomRestError(500, "private-code", "private-error-message");
                Object response = adapter.fromError(error, context);
                assertThat((com.moaagent.support.RailTestSupport.mapValue(response)).get("error"))
                        .isEqualTo("private-error-message");
                assertThat(customRspData(adapter.fromStreamError(error, context)))
                        .containsEntry("content", "private-error-message");
                assertThat(appender.list).anyMatch(event -> event.getFormattedMessage().contains("httpStatus=500"));
                assertThat(appender.list).allSatisfy(event -> {
                    assertThat(event.getFormattedMessage()).doesNotContain("private-", "OUTBOUND", "custom_rsp_data");
                    assertThat(event.getThrowableProxy()).isNull();
                });
                if (level == Level.DEBUG) {
                    assertThat(appender.list).anyMatch(event -> event.getFormattedMessage().contains("sseType=chunk"));
                }
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            logger.setLevel(original);
        }
    }

    private static Context ctx(String conversationId) {
        return ctx(conversationId, Map.of());
    }

    private static Context ctx(String conversationId, Map<String, List<String>> queryParams) {
        return new Context(Map.of("content-type", List.of("application/json")),
                Map.of("project_id", "mock_project_id", "agent_id", "moa-agent",
                        "conversation_id", conversationId),
                queryParams,
                Map.of("input", Map.of("query", "先查容量"), "stream", true));
    }

    @Test
    void rawMainModelDeltasAreHiddenAtProtocolBoundary() {
        for (String type : List.of("llm_output", "llm_reasoning")) {
            Artifact artifact = new Artifact("raw", null, null, List.of(new DataPart(Map.of("type", type,
                    "index", 0, "payload", Map.of("content", "PRIVATE_MODEL_DELTA")))), null, null);
            var event = new TaskArtifactUpdateEvent("task", artifact, "context", null, null, null);
            var frame = adapter.fromA2AStreamEvent(event, ctx("context"));
            assertThat(customRspData(frame)).containsEntry("event", "task_output").containsEntry("content", "");
            assertThat(String.valueOf(frame.data())).doesNotContain("PRIVATE_MODEL_DELTA");
        }
        assertThat(customRspData(customEventFrame(Map.of("event", "think_chunk", "content", "受控进度"))))
                .containsEntry("content", "受控进度");
    }

    @Test
    void preservesExplicitIntentEnvelopeInsteadOfDiscardingRoutingHint() throws Exception {
        Context context = new Context(Map.of(), Map.of("conversation_id", "explicit"), Map.of(),
                Map.of("input", Map.of("query", "查容量", "intent", "cap.workspace.capacity.query")));
        A2ASendCommand command = adapter.toA2ARequest(context);
        String text = (org.junit.jupiter.api.Assertions.assertInstanceOf(TextPart.class, command.params().message()
                .parts().get(0))).text();
        assertThat(new ObjectMapper().readTree(text).path("intent").asText()).isEqualTo("cap.workspace.capacity.query");
    }

    @Test
    void eventNameCoercionPreservesNonTextAndMissingValues() {
        assertThat(customRspData(customEventFrame(Map.of("event", 42, "content", "内容"))))
                .containsEntry("event", "42").containsEntry("content", "内容");
        assertThat(customRspData(customEventFrame(Map.of("content", "内容"))))
                .containsEntry("event", "custom").containsEntry("content", "内容");
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("event", null);
        payload.put("content", "内容");
        assertThat(customRspData(customEventFrame(payload))).containsEntry("event", "custom");
    }

    @Test
    void preservesStructuredPlanningConfirmationForFrontend() {
        List<Map<String, String>> questions = List.of(Map.of("question", "确认整份规划"));
        Map<String, Object> custom = customRspData(customEventFrame(Map.of("event", "interrupt_start",
                "content", "确认整份规划", "plan", Map.of("revision", 2), "questions", questions,
                "stage_kind", "plan_confirmation")));
        assertThat(custom).doesNotContainKey("plan").containsEntry("questions", questions)
                .containsEntry("stage_kind", "plan_confirmation");
    }

    private SseEvent customEventFrame(Map<String, Object> railPayload) {
        Artifact artifact = new Artifact("a1", null, null,
                List.of(new DataPart(Map.of("type", "custom", "index", 0, "payload", railPayload))),
                null, null);
        TaskArtifactUpdateEvent event = new TaskArtifactUpdateEvent("t1", artifact, "ctx-1", null, null, null);
        return adapter.fromA2AStreamEvent(event, ctx("ctx-1"));
    }

    /**
     * RemoteInvocationBatchCoordinator.onStatus 投影形态：TextPart + agentEvent{type,status} 元数据。
     *
     * @param state 模拟远端任务的状态名称
     * @param text 待解析或展示的原始文本
     * @return 按运行时状态投影格式构造的 SSE 事件
     */
    private SseEvent statusProjectionFrame(String state, String text) {
        Artifact artifact = new Artifact("status:versatile-workspace:t1:u1", null, null,
                List.of(new TextPart(text)),
                Map.of("agentEvent", Map.of("type", "status", "state", state,
                        "source", Map.of("agentId", "versatile-workspace", "taskId", "t1"))),
                null);
        TaskArtifactUpdateEvent event = new TaskArtifactUpdateEvent("t1", artifact, "ctx-1", null, null, null);
        return adapter.fromA2AStreamEvent(event, ctx("ctx-1"));
    }

    /**
     * 远端透传内容行形态：TextPart(JSON 行) + agentEvent{type,output} 元数据。
     *
     * @param jsonLine 模拟远端透传的 JSON 文本行
     * @return 按远端内容透传格式构造的 SSE 事件
     */
    private SseEvent outputLineFrame(String jsonLine) {
        Artifact artifact = new Artifact("remote:versatile-workspace:t1:x1", null, null,
                List.of(new TextPart(jsonLine)),
                Map.of("agentEvent", Map.of("type", "output",
                        "source", Map.of("agentId", "versatile-workspace", "taskId", "t1"))),
                null);
        TaskArtifactUpdateEvent event = new TaskArtifactUpdateEvent("t1", artifact, "ctx-1", null, null, null);
        return adapter.fromA2AStreamEvent(event, ctx("ctx-1"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> customRspData(SseEvent sse) {
        Map<String, Object> envelope = (Map<String, Object>) sse.data();
        return (Map<String, Object>) envelope.get("custom_rsp_data");
    }

    @Test
    void unwrapsDataPartCustomEventToFlatEnvelope() {
        SseEvent sse = customEventFrame(Map.of("event", "think_chunk", "content", "正在规划",
                "conversation_id", "ctx-1", "timestamp", 123L));

        assertThat(sse.event()).isEqualTo("chunk");
        Map<String, Object> custom = customRspData(sse);
        assertThat(custom.get("event")).isEqualTo("think_chunk");
        assertThat(custom.get("content")).isEqualTo("正在规划");
        assertThat(custom.get("conversation_id")).isEqualTo("ctx-1");
        assertThat(custom.get("timestamp")).isEqualTo(123);
    }

    @Test
    void keepsStructuredDataForTodolistItem() {
        SseEvent sse = customEventFrame(Map.of("event", "todolist_item",
                "data", Map.of("id", "t1", "content", "查容量", "status", "pending")));

        Map<String, Object> custom = customRspData(sse);
        assertThat(custom.get("event")).isEqualTo("todolist_item");
        // content 为空串（Shape1 解包默认），前端 EventParser 回落到 data 对象
        assertThat(custom.get("content")).isEqualTo("");
        assertThat(custom.get("data")).isEqualTo(
                Map.of("id", "t1", "content", "查容量", "status", "pending"));
    }

    @Test
    void keepsTodoLifecycleDataAndPlanIdentity() {
        for (String event : List.of("todo_start", "todo_end")) {
            Map<String, Object> data = Map.of("id", "v1-todo-1", "status",
                    "todo_start".equals(event) ? "RUNNING" : "SUCCEEDED", "result", "");
            Map<String, Object> custom = customRspData(customEventFrame(Map.of("event", event,
                    "revision", 1, "formal", true, "phase", "EXECUTING", "data", data)));
            assertThat(custom).containsEntry("event", event).containsEntry("revision", 1)
                    .containsEntry("formal", true).containsEntry("phase", "EXECUTING").containsEntry("data", data);
        }
    }

    @Test
    void keepsConditionOutcomeEventsAndReasonNoInventingRunLifecycle() {
        for (String event : List.of("todo_skipped", "todo_blocked")) {
            boolean skipped = "todo_skipped".equals(event);
            Map<String, Object> data = Map.of("id", "v1-todo-2", "status", skipped ? "SKIPPED" : "BLOCKED",
                    "condition_outcome", skipped ? "FALSE" : "UNKNOWN", "condition_reason",
                    skipped ? "CONDITION_NOT_MATCHED" : "RESULT_UNAVAILABLE_OR_INVALID", "result", "未执行");
            Map<String, Object> custom = customRspData(customEventFrame(Map.of("event", event,
                    "revision", 1, "formal", true, "phase", skipped ? "COMPLETED" : "BLOCKED", "data", data)));
            assertThat(custom).containsEntry("event", event).containsEntry("data", data).containsEntry("revision", 1);
        }
    }

    @Test
    void mapsInputQueryObjectToPlainText() {
        A2ASendCommand command = adapter.toA2ARequest(ctx("ctx-9"));

        Message message = command.params().message();
        assertThat(message.contextId()).isEqualTo("ctx-9");
        assertThat(command.stream()).isTrue();
        assertThat(message.parts()).hasSize(1);
        assertThat(message.parts().get(0)).isInstanceOf(TextPart.class);
        assertThat((org.junit.jupiter.api.Assertions.assertInstanceOf(TextPart.class, message.parts().get(0)))
                .text()).isEqualTo("先查容量");
    }

    @Test
    @SuppressWarnings("unchecked")
    void metadataCarriesBodyHeadersQueryAndPathVariables() {
        // 前端 buildSSEPath 同款 query 参数（L2 versatile 侧出站必填 type/workspace_id）
        A2ASendCommand command = adapter.toA2ARequest(
                ctx("ctx-9", Map.of("type", List.of("controller"), "workspace_id", List.of("12"))));

        Map<String, Object> metadata = command.params().metadata();
        assertThat(metadata).containsOnlyKeys("body", "headers", "query", "path_variables");
        assertThat(metadata.get("body")).isEqualTo(
                Map.of("input", Map.of("query", "先查容量"), "stream", true));
        // flatten 后 header/query 均为单值形态
        assertThat((Map<String, Object>) metadata.get("headers")).containsEntry("content-type", "application/json");
        assertThat((Map<String, Object>) metadata.get("query")).isEqualTo(
                Map.of("type", "controller", "workspace_id", "12"));
        assertThat((Map<String, Object>) metadata.get("path_variables")).containsEntry(
                "conversation_id", "ctx-9");
    }

    @Test
    void mapsRemoteStatusProjectionWordToTaskEvent() {
        // 投影 TextPart 是状态词本体（run.log 实录："working"）→ task_working，状态词不进 content
        SseEvent sse = statusProjectionFrame("working", "working");

        Map<String, Object> custom = customRspData(sse);
        assertThat(custom.get("event")).isEqualTo("task_working");
        assertThat(custom.get("content")).isEqualTo("");
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) custom.get("data");
        assertThat(data.get("state")).isEqualTo("TASK_STATE_WORKING");
        assertThat(data.get("taskId")).isEqualTo("t1");
    }

    @Test
    void mapsRemoteInterruptProjectionWithMessageContent() {
        // INPUT_REQUIRED 投影携带状态消息（run.log 实录："Remote agent requires input"）→ 保留消息文本
        SseEvent sse = statusProjectionFrame("input_required", "Remote agent requires input");

        Map<String, Object> custom = customRspData(sse);
        assertThat(custom.get("event")).isEqualTo("task_input_required");
        assertThat(custom.get("content")).isEqualTo("Remote agent requires input");
    }

    @Test
    void mapsDelegationProjectionToSummaryEvent() {
        Artifact artifact = new Artifact("delegation:t1:rt1", null, null,
                List.of(new TextPart("任务已委派给 versatile-workspace")),
                Map.of("agentEvent", Map.of("type", "delegation",
                        "toolCallId", "call_1", "source", Map.of(), "target", Map.of())),
                null);
        TaskArtifactUpdateEvent event = new TaskArtifactUpdateEvent("t1", artifact, "ctx-1", null, null, null);

        Map<String, Object> custom = customRspData(adapter.fromA2AStreamEvent(event, ctx("ctx-1")));
        assertThat(custom.get("event")).isEqualTo("summary");
        assertThat(custom.get("content")).isEqualTo("任务已委派给 versatile-workspace");
    }

    @Test
    void wrapsRawEnvExplorerQaLineIntoEventEnvelope() {
        // env-explorer 主机行（docker 实录形态，无外层 event）：包装为 {event:"message", data:<主机行>}
        String qaLine = """
                {"text":"{\\"SPTRANSRETCODE\\":\\"00009\\",\\"INSTRUCTIONKEY\\":\\"GET_MYACCTLIST_INFO\\"}",\
                "index":"0","node_id":"node_1231231231231","node_type":"QA",\
                "node_name":"问答_参与者列表查询_容量_高代码","workflow_id":"a1b2c3d4"}""";

        Map<String, Object> custom = customRspData(outputLineFrame(qaLine));

        assertThat(custom.get("event")).isEqualTo("message");
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) custom.get("data");
        assertThat(data.get("text")).isEqualTo(
                "{\"SPTRANSRETCODE\":\"00009\",\"INSTRUCTIONKEY\":\"GET_MYACCTLIST_INFO\"}");
        assertThat(data.get("node_type")).isEqualTo("QA");
        assertThat(data.get("node_name")).isEqualTo("问答_参与者列表查询_容量_高代码");
        assertThat(data.get("index")).isEqualTo("0");
    }

    @Test
    void wrapsRawEnvExplorerSummaryLineIntoEventEnvelope() {
        // qasummary/end 收尾行（裸形态）：同样包装，summary/is_finished 在 data 内
        String summaryLine = """
                {"text":"","summary":"{\\"SPTRANSRETCODE\\":\\"00009\\"}","index":"0",\
                "node_type":"QA","node_name":"问答_参与者列表查询_容量_高代码","is_finished":true}""";

        Map<String, Object> custom = customRspData(outputLineFrame(summaryLine));

        assertThat(custom.get("event")).isEqualTo("message");
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) custom.get("data");
        assertThat(data.get("text")).isEqualTo("");
        assertThat(data.get("summary")).isEqualTo("{\"SPTRANSRETCODE\":\"00009\"}");
        assertThat(data.get("is_finished")).isEqualTo(true);
    }

    @Test
    void wrappedLinePassesThroughVerbatim() {
        // 前端期望形态（用户实录）：{event:"message", data:{...}} 报文原样进 custom_rsp_data
        String wrappedLine = """
                {"event":"message","data":{"text":"{\\"SPTRANSRETCODE\\":\\"00009\\",\\"INSTRUCTIONKEY\\":\\"GET_GR\
                AY_INFO\\"}",\
                "index":"0","node_id":"node_1231231231231","node_type":"QA",\
                "node_name":"问答_获取灰度策略","workflow_id":"b2c3d4e5"}}""";

        Map<String, Object> custom = customRspData(outputLineFrame(wrappedLine));

        assertThat(custom.get("event")).isEqualTo("message");
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) custom.get("data");
        assertThat(data.get("node_name")).isEqualTo("问答_获取灰度策略");
        assertThat(data.get("INSTRUCTIONKEY")).isNull();
        assertThat(data.get("text")).isEqualTo(
                "{\"SPTRANSRETCODE\":\"00009\",\"INSTRUCTIONKEY\":\"GET_GRAY_INFO\"}");
    }

    @Test
    void wrappedEndLineWithEmptyDataPassesThrough() {
        // 前端期望形态（用户实录）：{event:"end", data:{}} 原样透传
        Map<String, Object> custom = customRspData(outputLineFrame("{\"event\":\"end\",\"data\":{}}"));

        assertThat(custom.get("event")).isEqualTo("end");
        assertThat(custom.get("data")).isEqualTo(Map.of());
    }

    @Test
    void plainTextArtifactWithoutProjectionFallsToSummaryQuietly() {
        // 无 agentEvent 元数据的纯文本（防御路径）：不抛错、不 WARN，落 summary 兜底
        Artifact artifact = new Artifact("legacy", null, null, List.of(new TextPart("plain text")), null, null);
        TaskArtifactUpdateEvent event = new TaskArtifactUpdateEvent("t1", artifact, "ctx-1", null, null, null);

        Map<String, Object> custom = customRspData(adapter.fromA2AStreamEvent(event, ctx("ctx-1")));
        assertThat(custom.get("event")).isEqualTo("summary");
        assertThat(custom.get("content")).isEqualTo("plain text");
    }

    @Test
    void errorEnvelopeCarriesFalseSuccess() {
        Object result = adapter.fromError(new CustomRestError(500, "E1", "boom"), ctx("ctx-1"));

        @SuppressWarnings("unchecked")
        Map<String, Object> envelope = (Map<String, Object>) result;
        assertThat(envelope.get("success")).isEqualTo(false);
        assertThat(envelope.get("error")).isEqualTo("boom");
        @SuppressWarnings("unchecked")
        Map<String, Object> custom = (Map<String, Object>) envelope.get("custom_rsp_data");
        assertThat(custom.get("event")).isEqualTo("error");
        assertThat(custom.get("content")).isEqualTo("boom");
    }
}
