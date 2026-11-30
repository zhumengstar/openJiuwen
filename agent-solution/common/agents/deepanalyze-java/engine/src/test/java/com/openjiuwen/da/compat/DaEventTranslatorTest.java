/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.singleagent.interrupt.ToolCallInterruptRequest;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.exception.AgentExecutionException;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DaEventTranslator 单测：逐行覆盖事件映射表。
 *
 * @since 0.1.1
 */
class DaEventTranslatorTest {
    private static final String TASK_ID = "task-1";

    private final DaEventTranslator translator = new DaEventTranslator(TASK_ID, "general");

    @Test
    void onChunk_llmReasoning_opensThinkingSegmentAndEmitsDelta() {
        // Given / When
        List<DaEvent> events = translator.onChunk(chunk("llm_reasoning", 0, Map.of("content", "思考中")));
        // Then：thinking_start + thinking_delta，轮次为 0
        assertThat(events).extracting(DaEvent::event).containsExactly("thinking_start", "thinking_delta");
        assertThat(events.get(0).data()).isEqualTo(Map.of("taskId", TASK_ID, "turn", 0));
        assertThat(events.get(1).data()).isEqualTo(Map.of("delta", "思考中", "taskId", TASK_ID, "turn", 0));
    }

    @Test
    void onChunk_segmentSwitch_closesThinkingBeforeContent() {
        // Given：thinking 段在场
        translator.onChunk(chunk("llm_reasoning", 0, Map.of("content", "想")));
        // When：切到 content
        List<DaEvent> events = translator.onChunk(chunk("llm_output", 0, Map.of("content", "正文")));
        // Then：先 thinking_end(segment_switch) 再 content_start/content_delta
        assertThat(events).extracting(DaEvent::event)
                .containsExactly("thinking_end", "content_start", "content_delta");
        assertThat(((Map<?, ?>) events.get(0).data()).get("reason")).isEqualTo("segment_switch");
    }

    @Test
    void onChunk_toolCall_closesSegmentAndPairsWithResult() {
        // Given：content 段在场
        translator.onChunk(chunk("llm_output", 0, Map.of("content", "正文")));
        // When：tool_call
        List<DaEvent> callEvents = translator.onChunk(chunk("tool_call", 0, toolPayload("bash", null)));
        // Then：闭段(reason=tool_call) + tool_call(id 含轮次与同名序号)
        assertThat(callEvents).extracting(DaEvent::event).containsExactly("content_end", "tool_call");
        Map<?, ?> callData = (Map<?, ?>) callEvents.get(1).data();
        assertThat(callData.get("id")).isEqualTo(TASK_ID + "-tc-0-0-bash");
        assertThat(callData.get("status")).isEqualTo("running");
        // When：tool_result
        List<DaEvent> resultEvents = translator.onChunk(chunk("tool_result", 0, toolPayload("bash", "ok")));
        // Then：配对同一 id，状态回填 completed
        Map<?, ?> resultData = (Map<?, ?>) resultEvents.get(0).data();
        assertThat(resultData.get("id")).isEqualTo(TASK_ID + "-tc-0-0-bash");
        assertThat(resultData.get("output")).isEqualTo("ok");
    }

    @Test
    void onChunk_toolResultBackfill_doesNotRewriteEmittedToolCallEvent() {
        // Given：tool_call 事件已发出
        List<DaEvent> callEvents = translator.onChunk(chunk("tool_call", 0, toolPayload("bash", null)));
        Map<?, ?> emittedCall = (Map<?, ?>) callEvents.get(0).data();
        // When：tool_result 回填配对调用的 status/output
        translator.onChunk(chunk("tool_result", 0, toolPayload("bash", "ok")));
        // Then：已发出的 tool_call 事件保持发出时快照（running、无 output 键），不被二次改写
        assertThat(emittedCall.get("status")).isEqualTo("running");
        assertThat(emittedCall.containsKey("output")).isFalse();
        // Then：complete 汇总里的 toolCalls 仍带终态（设计内行为，不随快照化丢失）
        List<DaEvent> answerEvents = translator.onChunk(chunk("answer", 0, Map.of("output", "x")));
        Map<?, ?> completeData = (Map<?, ?>) answerEvents.get(answerEvents.size() - 2).data();
        Map<?, ?> summary = (Map<?, ?>) ((List<?>) completeData.get("toolCalls")).get(0);
        assertThat(summary.get("status")).isEqualTo("completed");
        assertThat(summary.get("output")).isEqualTo("ok");
    }

    @Test
    void onChunk_sameToolTwice_incrementsSameNameIndex() {
        // Given / When：同名工具两次调用
        translator.onChunk(chunk("tool_call", 0, toolPayload("bash", null)));
        List<DaEvent> second = translator.onChunk(chunk("tool_call", 0, toolPayload("bash", null)));
        // Then：同名序号递增
        assertThat(((Map<?, ?>) second.get(0).data()).get("id")).isEqualTo(TASK_ID + "-tc-0-1-bash");
    }

    @Test
    void onChunk_consecutiveContentTokens_stayInOneSegment() {
        // Given / When：同一模型调用内连续 content token（index 递增只是轮内序号，非轮次）
        translator.onChunk(chunk("llm_output", 0, Map.of("content", "你")));
        translator.onChunk(chunk("llm_output", 1, Map.of("content", "好")));
        translator.onChunk(chunk("llm_output", 2, Map.of("content", "，")));
        List<DaEvent> last = translator.onChunk(chunk("llm_output", 3, Map.of("content", "DeepAnalyze")));
        // Then：token 间只有 content_delta——无 turn、无 content_end、无 content 快照
        assertThat(last).extracting(DaEvent::event).containsExactly("content_delta");
        // When / Then：终态统一收段（一个 content_end + 一次轮次关闭）
        List<DaEvent> closed = translator.onStreamClosed();
        assertThat(closed).extracting(DaEvent::event).containsExactly("content_end", "turn", "content", "done");
    }

    @Test
    void onChunk_consecutiveReasoningTokens_stayInOneSegment() {
        // Given / When：连续 thinking token（index 递增）
        translator.onChunk(chunk("llm_reasoning", 0, Map.of("content", "思")));
        translator.onChunk(chunk("llm_reasoning", 1, Map.of("content", "考")));
        List<DaEvent> last = translator.onChunk(chunk("llm_reasoning", 2, Map.of("content", "中")));
        // Then：单 thinking 段，token 间无边界事件
        assertThat(last).extracting(DaEvent::event).containsExactly("thinking_delta");
    }

    @Test
    void onChunk_indexResetAfterToolBoundary_synthesizesRealTurnBoundary() {
        // Given：轮 0 两个 content token -> 工具调用 -> 工具结果（index 递增未产生轮次）
        translator.onChunk(chunk("llm_output", 0, Map.of("content", "第一段")));
        translator.onChunk(chunk("llm_output", 1, Map.of("content", "续")));
        translator.onChunk(chunk("tool_call", 0, toolPayload("bash", null)));
        translator.onChunk(chunk("tool_result", 0, toolPayload("bash", "ok")));
        // When：下一轮模型调用开始，llm index 归零回退
        List<DaEvent> events = translator.onChunk(chunk("llm_output", 0, Map.of("content", "第二段")));
        // Then：轮 0 关闭（content 段已在 tool_call 处收过，此处只有 turn + content 快照），再开轮 1 新段
        assertThat(events).extracting(DaEvent::event)
                .containsExactly("turn", "content", "content_start", "content_delta");
        assertThat(events.get(0).data()).isEqualTo(Map.of("turn", 0, "taskId", TASK_ID));
        assertThat(((Map<?, ?>) events.get(1).data()).get("content")).isEqualTo("第一段续");
        assertThat(((Map<?, ?>) events.get(3).data()).get("turn")).isEqualTo(1);
    }

    @Test
    void onChunk_singleChunkRounds_toolBoundaryDistinguishesTurns() {
        // Given / When：两轮都是单 chunk（首 chunk index 均为 0，无回退可比），凭工具边界识别新轮次
        translator.onChunk(chunk("llm_output", 0, Map.of("content", "轮零")));
        translator.onChunk(chunk("tool_call", 0, toolPayload("bash", null)));
        translator.onChunk(chunk("tool_result", 0, toolPayload("bash", "ok")));
        List<DaEvent> events = translator.onChunk(chunk("llm_output", 0, Map.of("content", "轮一")));
        // Then：轮 0 关闭（content 段已在 tool_call 处收过）+ 轮 1 新段
        assertThat(events).extracting(DaEvent::event)
                .containsExactly("turn", "content", "content_start", "content_delta");
    }

    @Test
    void onChunk_llmUsage_emitsTurnUsage() {
        // Given / When
        Map<String, Object> usage = Map.of("input_tokens", 10, "output_tokens", 5);
        List<DaEvent> events = translator.onChunk(chunk("llm_usage", 0, Map.of("usage_metadata", usage)));
        // Then
        assertThat(events).hasSize(1);
        assertThat(events.get(0).data()).isEqualTo(Map.of("taskId", TASK_ID, "turn", 0, "usage", usage));
    }

    @Test
    void onChunk_answer_emitsCompleteAndDoneWithToolCalls() {
        // Given：一次工具调用 + 正文
        translator.onChunk(chunk("llm_output", 0, Map.of("content", "答案正文")));
        translator.onChunk(chunk("tool_call", 0, toolPayload("read_file", null)));
        translator.onChunk(chunk("tool_result", 0, toolPayload("read_file", "文件内容")));
        // When：answer（tool_call 时已闭段，无重复 content_end）
        List<DaEvent> events = translator.onChunk(chunk("answer", 0, Map.of("output", "最终答案")));
        // Then：turn + content + complete + done；complete 带 toolCalls 汇总
        assertThat(events).extracting(DaEvent::event).containsExactly("turn", "content", "complete", "done");
        Map<?, ?> completeData = (Map<?, ?>) events.get(2).data();
        assertThat(completeData.get("output")).isEqualTo("最终答案");
        assertThat((List<?>) completeData.get("toolCalls")).hasSize(1);
        assertThat(((Map<?, ?>) events.get(3).data()).get("status")).isEqualTo("completed");
    }

    @Test
    void onChunk_answerErrorResult_emitsErrorAndFailedDoneNotComplete() {
        // Given / When：core 模型重试耗尽形态（answer 载荷带 result_type=error）
        List<DaEvent> events = translator.onChunk(chunk("answer", 0,
                Map.of("output", "Model stream failed after retries, no terminal result",
                        "result_type", "error")));
        // Then：走 error+done{failed} 映射，不落 complete/done{completed}，失败文本进 error 字段
        assertThat(events).extracting(DaEvent::event).containsExactly("error", "done");
        Map<?, ?> errorData = (Map<?, ?>) events.get(0).data();
        assertThat(errorData.get("error")).isEqualTo("Model stream failed after retries, no terminal result");
        assertThat(errorData.get("code")).isEqualTo(DaErrorCodes.MODEL_ERROR);
        Map<?, ?> doneData = (Map<?, ?>) events.get(1).data();
        assertThat(doneData.get("status")).isEqualTo("failed");
        assertThat(doneData.containsKey("output")).isFalse();
        // Then：终态判定为 failed（同步聚合与重放终态同源）
        assertThat(translator.getTerminalStatus()).isEqualTo("failed");
        assertThat(translator.getTerminalError()).isEqualTo("Model stream failed after retries, no terminal result");
    }

    @Test
    void onChunk_errorChunk_emitsErrorAndFailedDone() {
        // Given / When
        List<DaEvent> events = translator.onChunk(
                chunk("error", 0, Map.of("output", "boom", "result_type", "error")));
        // Then
        assertThat(events).extracting(DaEvent::event).containsExactly("error", "done");
        assertThat(((Map<?, ?>) events.get(0).data()).get("error")).isEqualTo("boom");
        assertThat(((Map<?, ?>) events.get(1).data()).get("status")).isEqualTo("failed");
    }

    @Test
    void onStreamClosed_withoutTerminal_emitsFallbackDone() {
        // Given / When
        List<DaEvent> events = translator.onStreamClosed();
        // Then：兜底 done 恒在场
        assertThat(events).extracting(DaEvent::event).containsExactly("done");
        // When：重复收尾
        assertThat(translator.onStreamClosed()).isEmpty();
    }

    @Test
    void onStreamError_afterTerminal_emitsNothing() {
        // Given：已终态
        translator.onChunk(chunk("answer", 0, Map.of("output", "x")));
        // When / Then
        assertThat(translator.onStreamError(new IllegalStateException("late"))).isEmpty();
    }

    @Test
    void onChunk_todoUpdateChunk_forwardedAsTodoUpdate() {
        // Given / When：TodoProgressRail 写出的整份待办清单
        Map<String, Object> todos = Map.of("todos", "🔄 [a1] 检索资料 (in_progress)", "action", "bulk_set");
        List<DaEvent> events = translator.onChunk(chunk(TodoProgressRail.CHUNK_TYPE, 0, todos));
        // Then：原样转成前端进度面板事件
        assertThat(events).extracting(DaEvent::event).containsExactly("todo_update");
        assertThat(events.get(0).data()).isEqualTo(todos);
    }

    @Test
    void onChunk_todoToolResult_noLongerSynthesizesTodoUpdate() {
        // Given / When：待办工具结果本身只是 tool_result（进度事件改由 TodoProgressRail 单独写出）
        List<DaEvent> events = translator.onChunk(chunk("tool_result", 0,
                toolPayload("todo_modify", "{\"message\":\"Successfully updated 1 task(s)\"}")));
        // Then
        assertThat(events).extracting(DaEvent::event).containsExactly("tool_result");
    }

    @Test
    void onChunk_pushContentResult_synthesizesPushContent() {
        // Given / When
        String pushJson = "{\"pushed\":true,\"type\":\"report\",\"title\":\"标题\",\"data\":\"正文数据\"}";
        List<DaEvent> events = translator.onChunk(chunk("tool_result", 0, toolPayload("push_content", pushJson)));
        // Then：push_content 载荷含 dataLength 缺省回填
        assertThat(events).extracting(DaEvent::event).containsExactly("tool_result", "push_content");
        Map<?, ?> data = (Map<?, ?>) events.get(1).data();
        assertThat(data.get("dataLength")).isEqualTo(4);
        assertThat(data.get("title")).isEqualTo("标题");
        // tool_result 另带解析后的 result 对象：前端后端据此生成推送卡片并存进会话
        Map<?, ?> resultData = (Map<?, ?>) events.get(0).data();
        assertThat(resultData.get("output")).isEqualTo(pushJson);
        assertThat(resultData.get("result")).isInstanceOfSatisfying(Map.class, result ->
                assertThat(result).containsEntry("pushed", true).containsEntry("title", "标题"));
    }

    @Test
    void onChunk_nonPushToolResult_carriesOutputOnly() {
        List<DaEvent> events = translator.onChunk(chunk("tool_result", 0, toolPayload("read_file", "{\"a\":1}")));

        assertThat(((Map<?, ?>) events.get(0).data()).keySet().stream().map(String::valueOf).toList())
                .containsExactlyInAnyOrder("id", "toolName", "output");
    }

    @Test
    void onChunk_pushFileResult_carriesResultObjectWithoutExtraPushEvent() {
        // Given / When
        String pushJson = "{\"pushed\":true,\"type\":\"file\",\"title\":\"附件\","
                + "\"fileName\":\"main_1_report.pdf\",\"fileSize\":1024,"
                + "\"mimeType\":\"application/pdf\",\"downloadUrl\":\"/api/sessions/s1/output/main_1_report.pdf\"}";
        List<DaEvent> events = translator.onChunk(chunk("tool_result", 0, toolPayload("push_file", pushJson)));
        // Then：只发 tool_result，避免另发 push_content 让前端多出一张空文件卡；
        // 文件卡所需字段都在 result 对象里，前端照它生成卡片
        assertThat(events).extracting(DaEvent::event).containsExactly("tool_result");
        Map<?, ?> result = (Map<?, ?>) ((Map<?, ?>) events.get(0).data()).get("result");
        assertThat(result.get("type")).isEqualTo("file");
        assertThat(result.get("fileName")).isEqualTo("main_1_report.pdf");
        assertThat(result.get("downloadUrl")).isEqualTo("/api/sessions/s1/output/main_1_report.pdf");
    }

    @Test
    void onChunk_dedupSkipResult_emitsNoPushEvent() {
        // Given / When：去重命中（无 pushed 字段）
        String skipJson = "{\"skipped\":true,\"reason\":\"duplicate\",\"contentHash\":\"abc\"}";
        List<DaEvent> events = translator.onChunk(chunk("tool_result", 0, toolPayload("push_content", skipJson)));
        // Then：只产 tool_result，不产 push_content
        assertThat(events).extracting(DaEvent::event).containsExactly("tool_result");
    }

    @Test
    void onChunk_askUserResult_synthesizesAskUserAnswered() {
        // Given / When
        List<DaEvent> events = translator.onChunk(
                chunk("tool_result", 0, toolPayload("ask_user", "{\"answer\":\"选 A\"}")));
        // Then
        assertThat(events).extracting(DaEvent::event).containsExactly("tool_result", "ask_user_answered");
        assertThat(events.get(1).data()).isEqualTo(Map.of("taskId", TASK_ID, "answer", "选 A"));
    }

    @Test
    void onChunk_interruptChunk_emitsAskUser() {
        // Given：单中断形态（message + context.options）
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("type", "__interaction__");
        interrupt.put("message", "确认范围？");
        interrupt.put("context", Map.of("options", List.of("A", "B")));
        // When
        List<DaEvent> events = translator.onChunk(new QueryChunk(QueryChunk.TYPE_INTERRUPT, interrupt));
        // Then
        assertThat(events).hasSize(1);
        assertThat(events.get(0).event()).isEqualTo("ask_user");
        assertThat(events.get(0).data()).isEqualTo(Map.of("question", "确认范围？", "options", List.of("A", "B"),
                "taskId", TASK_ID, "kind", DaEventTranslator.QUESTION_KIND, "toolName", "ask_user"));
    }

    @Test
    void onChunk_questionInterruptWithId_carriesToolCallId() {
        // 模型主动提问的 ask_user 事件带上 kind、toolName、toolCallId，页面能与权限确认区分
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("type", "__interaction__");
        interrupt.put("message", "按哪个口径统计？");
        interrupt.put("id", "call_q1");
        interrupt.put("context", Map.of("options", List.of("全球", "中国")));

        List<DaEvent> events = translator.onChunk(new QueryChunk(QueryChunk.TYPE_INTERRUPT, interrupt));

        assertThat(events.get(0).data()).asInstanceOf(InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("kind", DaEventTranslator.QUESTION_KIND).containsEntry("toolName", "ask_user")
                .containsEntry("toolCallId", "call_q1").doesNotContainKey("payloadSchema");
    }

    @Test
    void onChunk_permissionInterrupt_emitsConfirmWithIdentityAndOptions() {
        // Given：权限确认中断（payloadSchema 含 approved 键；core PermissionInterruptRail 形态）
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("type", "__interaction__");
        interrupt.put("message", "Permission approval required for tool: write_file {...}");
        interrupt.put("payloadSchema", Map.of("approved", Map.of("type", "boolean")));
        interrupt.put("toolCallId", "tc-42");
        interrupt.put("toolName", "write_file");
        interrupt.put("context", Map.of("tool_name", "write_file"));
        // When
        List<DaEvent> events = translator.onChunk(new QueryChunk(QueryChunk.TYPE_INTERRUPT, interrupt));
        // Then：带 kind 判别、身份键与固定允许/拒绝选项
        assertThat(events).hasSize(1);
        assertThat(events.get(0).event()).isEqualTo("ask_user");
        assertThat(events.get(0).data())
                .asInstanceOf(InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("kind", DaEventTranslator.PERMISSION_CONFIRM_KIND)
                .containsEntry("toolCallId", "tc-42")
                .containsEntry("toolName", "write_file")
                .containsEntry("options", DaEventTranslator.PERMISSION_OPTIONS)
                .containsEntry("taskId", TASK_ID);
    }

    @Test
    void onChunk_permissionInterruptSnakeCase_identityExtracted() {
        // Given：snake_case 键位变体（序列化口径防御）
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("type", "__interaction__");
        interrupt.put("message", "Permission approval required for tool: edit_file");
        interrupt.put("payload_schema", Map.of("approved", Map.of("type", "boolean")));
        interrupt.put("tool_call_id", "tc-7");
        interrupt.put("context", Map.of("tool_name", "edit_file"));
        // When
        List<DaEvent> events = translator.onChunk(new QueryChunk(QueryChunk.TYPE_INTERRUPT, interrupt));
        // Then
        assertThat(events).hasSize(1);
        assertThat(events.get(0).data())
                .asInstanceOf(InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("kind", DaEventTranslator.PERMISSION_CONFIRM_KIND)
                .containsEntry("toolCallId", "tc-7")
                .containsEntry("toolName", "edit_file");
    }

    @Test
    void onChunk_permissionRealChainShape_kindFromLivePayload() {
        // Given：真实链路形状——agent-service-adapters-agentcore
        // toInterruptData 输出：顶层只有 type/index/payload/message/context/toolCallId/
        // toolName，payloadSchema 不透传；payload 是活对象 InteractionOutput，
        // value 为 ToolCallInterruptRequest，schema 是 JSON-schema 风格、
        // approved 嵌于 properties（core PermissionInterruptRail 实测形态）
        ToolCallInterruptRequest request = new ToolCallInterruptRequest();
        request.setMessage("Permission approval required for tool: write_file");
        request.setToolCallId("call-99");
        request.setToolName("write_file");
        request.setPayloadSchema(Map.of("type", "object", "properties", Map.of(
                "approved", Map.of("type", "boolean"),
                "feedback", Map.of("type", "string"),
                "persist_allow", Map.of("type", "boolean", "default", false))));
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("type", "__interaction__");
        interrupt.put("index", 0);
        interrupt.put("payload", new InteractionOutput("io-1", request));
        interrupt.put("message", request.getMessage());
        interrupt.put("toolCallId", "call-99");
        interrupt.put("toolName", "write_file");
        // When
        List<DaEvent> events = translator.onChunk(new QueryChunk(QueryChunk.TYPE_INTERRUPT, interrupt));
        // Then：从活对象 schema 判别出权限确认，身份键按适配器拍平键位带出
        assertThat(events).hasSize(1);
        assertThat(events.get(0).event()).isEqualTo("ask_user");
        assertThat(events.get(0).data())
                .asInstanceOf(InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("kind", DaEventTranslator.PERMISSION_CONFIRM_KIND)
                .containsEntry("toolCallId", "call-99")
                .containsEntry("toolName", "write_file")
                .containsEntry("options", DaEventTranslator.PERMISSION_OPTIONS)
                .containsEntry("taskId", TASK_ID);
    }

    @Test
    void onChunk_permissionLivePayloadOnly_identityFromObject() {
        // Given：顶层未拍平 toolCallId/toolName（适配器行为漂移兜底），仅靠 payload 活对象
        ToolCallInterruptRequest request = new ToolCallInterruptRequest();
        request.setMessage("Permission approval required");
        request.setToolCallId("call-100");
        request.setToolName("edit_file");
        request.setPayloadSchema(Map.of("properties", Map.of("approved", Map.of("type", "boolean"))));
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("type", "__interaction__");
        interrupt.put("message", request.getMessage());
        interrupt.put("payload", new InteractionOutput("io-1", request));
        // When
        List<DaEvent> events = translator.onChunk(new QueryChunk(QueryChunk.TYPE_INTERRUPT, interrupt));
        // Then：身份键从活对象兜底取出
        assertThat(events).hasSize(1);
        assertThat(events.get(0).data())
                .asInstanceOf(InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("kind", DaEventTranslator.PERMISSION_CONFIRM_KIND)
                .containsEntry("toolCallId", "call-100")
                .containsEntry("toolName", "edit_file");
    }

    @Test
    void onChunk_plainInteractionLivePayload_notPermission() {
        // Given：真实链路普通提问——InteractionOutput(value=String)，无 InterruptRequest
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("type", "__interaction__");
        interrupt.put("message", "确认范围？");
        interrupt.put("payload", new InteractionOutput("io-2", "确认范围？"));
        // When
        List<DaEvent> events = translator.onChunk(new QueryChunk(QueryChunk.TYPE_INTERRUPT, interrupt));
        // Then：不误判为权限确认（kind 是普通提问、没有允许 / 拒绝选项覆盖）
        assertThat(events).hasSize(1);
        assertThat(events.get(0).data())
                .asInstanceOf(InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("kind", DaEventTranslator.QUESTION_KIND)
                .doesNotContainEntry("options", DaEventTranslator.PERMISSION_OPTIONS)
                .containsEntry("question", "确认范围？");
    }

    @Test
    void onChunk_unknownType_skippedSilently() {
        // Given / When / Then：无源事件不伪造、未知类型不报错
        assertThat(translator.onChunk(chunk("compaction", 0, Map.of("tokensSaved", 100)))).isEmpty();
        assertThat(translator.onChunk(new QueryChunk(QueryChunk.TYPE_CHUNK, "plain-string"))).isEmpty();
    }

    @Test
    void onChunk_llmOutputToolCallsPayload_notTranslated() {
        // Given：llm_output 携带 tool_calls 原始载荷（tool_call 以 ToolTrackingRail 为权威源）
        List<DaEvent> events = translator.onChunk(
                chunk("llm_output", 0, Map.of("tool_calls", List.of(Map.of("name", "bash")))));
        // Then：不翻译（无双发）
        assertThat(events).isEmpty();
    }

    @Test
    void onCancelled_emitsCancelledAndDoneTerminalGroup() {
        // Given：content 段在场
        translator.onChunk(chunk("llm_output", 0, Map.of("content", "半截正文")));
        // When：协作式取消落定
        List<DaEvent> events = translator.onCancelled();
        // Then：content_end(cancelled) + cancelled + done(cancelled)，终态登记
        assertThat(events).extracting(DaEvent::event).containsExactly("content_end", "cancelled", "done");
        assertThat(((Map<?, ?>) events.get(0).data()).get("reason")).isEqualTo("cancelled");
        assertThat(((Map<?, ?>) events.get(2).data()).get("status")).isEqualTo("cancelled");
        assertThat(translator.getTerminalStatus()).isEqualTo("cancelled");
        // When / Then：幂等——二次取消与迟到收尾均不再产出
        assertThat(translator.onCancelled()).isEmpty();
        assertThat(translator.onStreamClosed()).isEmpty();
    }

    @Test
    void onStreamClosed_whileAwaitingAnswer_emitsNoTerminal() {
        // Given：ask_user 中断已发（core run 在 run 边界收尾）
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("type", "__interaction__");
        interrupt.put("message", "确认范围？");
        translator.onChunk(new QueryChunk(QueryChunk.TYPE_INTERRUPT, interrupt));
        // When / Then：流关闭不产出终态组，待答标记在场
        assertThat(translator.isAwaitingAnswer()).isTrue();
        assertThat(translator.onStreamClosed()).isEmpty();
        assertThat(translator.getTerminalStatus()).isEmpty();
    }

    @Test
    void errorEvents_carryEngineCodeField() {
        // Given / When：超时错误文本
        List<DaEvent> events = translator.onStreamError(new IllegalStateException("model timeout reached"));
        // Then：error 事件携带 ENGINE_ 错误码（适配层集中映射）
        Map<?, ?> errorData = (Map<?, ?>) events.get(0).data();
        assertThat(errorData.get("code")).isEqualTo(DaErrorCodes.TIMEOUT);
        assertThat(translator.getTerminalStatus()).isEqualTo("failed");
        assertThat(translator.getTerminalError()).isEqualTo("model timeout reached");
    }

    @Test
    void onStreamError_busyDescriptorWithNeutralWording_codesBusy() {
        // 结构化失败码优先于文案启发式——ext 会话忙拒绝的文案不含 busy 字样仍标 ENGINE_BUSY
        List<DaEvent> events = translator.onStreamError(new AgentExecutionException(
                "another task is still running for this conversation",
                new AgentFailureDescriptor("CONVERSATION_BUSY", null, true), null));
        // Then：error 事件 code 来自描述符；文案原样透出
        Object errorData = events.get(0).data();
        assertThat(errorData).isInstanceOf(Map.class);
        if (errorData instanceof Map<?, ?> errorMap) {
            assertThat(errorMap.get("code")).isEqualTo(DaErrorCodes.BUSY);
            assertThat(errorMap.get("error")).isEqualTo("another task is still running for this conversation");
        }
        assertThat(translator.getTerminalStatus()).isEqualTo("failed");
    }

    @Test
    void errorEvents_quotaExceeded_appendsGuidanceEverywhere() {
        // Given / When：core 欠费分类错误（181010 模板签名）
        String coreMessage = "BaseError: model call rejected: insufficient balance or quota, reason: 402";
        List<DaEvent> events = translator.onChunk(
                chunk("answer", 0, Map.of("output", coreMessage, "result_type", "error")));
        // Then：专码命中；处置文案同时进 error 事件、done 事件与终态快照三面
        Map<?, ?> errorData = (Map<?, ?>) events.get(0).data();
        assertThat(errorData.get("code")).isEqualTo(DaErrorCodes.QUOTA_EXCEEDED);
        assertThat(errorData.get("error").toString()).contains(coreMessage).contains("充值");
        Map<?, ?> doneData = (Map<?, ?>) events.get(1).data();
        assertThat(doneData.get("error").toString()).contains("充值");
        assertThat(translator.getTerminalError()).contains("充值");
    }

    @Test
    void errorEvents_plainError_noGuidanceAppended() {
        // Given / When：无处置文案的错误码
        List<DaEvent> events = translator.onStreamError(new IllegalStateException("model timeout reached"));
        // Then：原文不追加任何文案
        assertThat(((Map<?, ?>) events.get(0).data()).get("error")).isEqualTo("model timeout reached");
    }

    @Test
    void onChunk_shortAnswerAfterUnpushedWrite_autoPushesLargestFile() {
        // Given：写了一份长报告和一份短笔记，没推送；回答只有一句
        String report = "报告正文".repeat(200);
        writeFile(translator, "output/report.md", report);
        writeFile(translator, "output/note.md", "短");
        // When
        List<DaEvent> events = translator.onChunk(chunk("answer", 0, Map.of("output", "报告已写入 output/report.md。")));
        // Then：complete 之前补推长报告（原版 finish 的自动推送补偿）
        assertThat(events).extracting(DaEvent::event).containsSubsequence("push_content", "complete", "done");
        Map<?, ?> push = (Map<?, ?>) events.stream().filter(e -> "push_content".equals(e.event())).findFirst()
                .orElseThrow().data();
        assertThat(push.get("title")).isEqualTo("report.md");
        assertThat(push.get("data")).isEqualTo(report);
        assertThat(push.get("autoPushed")).isEqualTo(true);
    }

    @Test
    void onChunk_pushedOrLongAnswerOrEdited_noAutoPush() {
        String report = "报告正文".repeat(200);
        DaEventTranslator pushed = new DaEventTranslator(TASK_ID, "general");
        writeFile(pushed, "output/report.md", report);
        pushed.onChunk(chunk("tool_call", 0, toolPayload("push_content", null)));
        DaEventTranslator longAnswer = new DaEventTranslator(TASK_ID, "general");
        writeFile(longAnswer, "output/report.md", report);
        DaEventTranslator edited = new DaEventTranslator(TASK_ID, "general");
        writeFile(edited, "output/report.md", report);
        edited.onChunk(chunk("tool_call", 0, Map.of("tool_name", "edit_file", "tool_args", Map.of("path",
                "output/report.md", "old_string", "报告", "new_string", "结论"))));

        assertThat(pushed.onChunk(chunk("answer", 0, Map.of("output", "已推送。"))))
                .extracting(DaEvent::event).doesNotContain("push_content");
        assertThat(longAnswer.onChunk(chunk("answer", 0, Map.of("output", report))))
                .extracting(DaEvent::event).doesNotContain("push_content");
        assertThat(edited.onChunk(chunk("answer", 0, Map.of("output", "已写入。"))))
                .extracting(DaEvent::event).doesNotContain("push_content");
    }

    private static void writeFile(DaEventTranslator target, String path, String content) {
        Map<String, Object> args = Map.of("path", path, "content", content);
        target.onChunk(chunk("tool_call", 0, Map.of("tool_name", "write_file", "tool_args", args)));
        target.onChunk(chunk("tool_result", 0, Map.of("tool_name", "write_file", "tool_args", args,
                "tool_result", "{\"chars\":" + content.length() + ",\"path\":\"" + path + "\"}")));
    }

    private static QueryChunk chunk(String type, int index, Object payload) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("type", type);
        data.put("index", index);
        data.put("payload", payload);
        return new QueryChunk(QueryChunk.TYPE_CHUNK, data);
    }

    private static Map<String, Object> toolPayload(String toolName, String result) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool_name", toolName);
        payload.put("tool_args", Map.of("arg", "v"));
        if (result != null) {
            payload.put("tool_result", result);
        }
        return payload;
    }
}
