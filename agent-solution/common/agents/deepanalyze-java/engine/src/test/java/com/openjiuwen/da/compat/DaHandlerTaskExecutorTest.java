/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static com.openjiuwen.da.compat.DaChunkFixtures.ALLOW;
import static com.openjiuwen.da.compat.DaChunkFixtures.answer;
import static com.openjiuwen.da.compat.DaChunkFixtures.chunk;
import static com.openjiuwen.da.compat.DaChunkFixtures.dataOf;
import static com.openjiuwen.da.compat.DaChunkFixtures.errorChunk;
import static com.openjiuwen.da.compat.DaChunkFixtures.interrupts;
import static com.openjiuwen.da.compat.DaChunkFixtures.nativeCall;
import static com.openjiuwen.da.compat.DaChunkFixtures.nativeResult;
import static com.openjiuwen.da.compat.DaChunkFixtures.permissionAsk;
import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.toolguardrail.interrupt.GuardrailCancelResponse;
import com.openjiuwen.da.toolcontext.DaInjectionInbox;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextRegistry;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/**
 * DaHandlerTaskExecutor 的执行桥：取消后清理挂起的中断、core 误报“用户取消”的改写、同一轮几条权限确认提前作答、
 * 最后一次模型调用期间追加的消息续跑一轮、单轮到点中止时只报一条可读原因。
 *
 * @since 0.1.3
 */
class DaHandlerTaskExecutorTest {
    private static final String ABORT_SESSION = "sess-abort";

    private final DaTaskEventBuffer buffer = new DaTaskEventBuffer(200, 60_000L);

    @AfterEach
    void cleanUp() {
        DaToolContextRegistry.unregister(ABORT_SESSION);
    }

    // 待答时取消：core 里的中断还挂着，下一条消息会被当成对它的回答；取消后用一次不对外推事件的续跑清掉
    @Test
    void cancelDrain_pendingPermissionAsks_deniedWithCancelFlag() {
        DaTaskRecord record = new DaTaskRecord("t-c1", "sess-c1", "general", "等 120 秒后告诉我时间");
        record.notePermissionAsk("call_cron");

        DaTaskExecution drain = DaHandlerTaskExecutor.cancelDrain(record, "t-c1");

        Map<String, Object> metadata = drain.request().getMetadata();
        assertThat(metadata).containsEntry(DaRunParamMapper.META_CANCEL_DRAIN, Boolean.TRUE)
                .containsEntry(DaRunParamMapper.META_CONTINUATION, Boolean.TRUE);
        assertThat(metadata.get(DaHandlerTaskExecutor.RESUME_TOOL_RESULTS_KEY)).isEqualTo(Map.of("call_cron",
                Map.of("approved", false, "feedback", GuardrailCancelResponse.CANCELLED_DEFAULT)));
        assertThat(drain.record()).as("一次性任务记录，原任务的取消终态不受影响").isNotSameAs(record);
        assertThat(drain.request().getConversationId()).isEqualTo("sess-c1");
    }

    @Test
    void cancelDrain_plainQuestion_answeredAsCancelled() {
        DaTaskRecord record = new DaTaskRecord("t-c2", "sess-c2", "general", "帮我写报告");

        DaTaskExecution drain = DaHandlerTaskExecutor.cancelDrain(record, "t-c2");

        assertThat(drain.request().getMetadata()).containsEntry(DaRunParamMapper.META_CANCEL_DRAIN, Boolean.TRUE)
                .doesNotContainKey(DaHandlerTaskExecutor.RESUME_TOOL_RESULTS_KEY);
        assertThat(drain.request().getMessages())
                .containsExactly(Map.of("role", "user", "content", GuardrailCancelResponse.CANCELLED_DEFAULT));
    }

    @Test
    void cancelBeforeInterrupt_drainRunsAfterStreamWithoutPushingEvents() {
        List<ServeRequest> requests = new ArrayList<>();
        DaTaskRecord record = new DaTaskRecord("t-c3", "sess-c3", "general", "等 120 秒后告诉我时间");
        AgentHandler handler = streaming((request, observer) -> {
            requests.add(request);
            if (requests.size() == 1) {
                // 用户取消的同时，这一轮停在了 cron_create 的权限确认
                record.requestCancel();
                observer.onNext(interrupts(permissionAsk("cron_create", "call_cron", "{name=报时}")));
            } else {
                observer.onNext(answer(""));
            }
            observer.onComplete();
        });

        run(handler, record);

        assertThat(requests).as("首轮 + 取消后的清理续跑").hasSize(2);
        assertThat(requests.get(1).getMetadata()).containsEntry(DaRunParamMapper.META_CANCEL_DRAIN, Boolean.TRUE);
        assertThat(requests.get(1).getMetadata().get(DaHandlerTaskExecutor.RESUME_TOOL_RESULTS_KEY))
                .isEqualTo(Map.of("call_cron",
                        Map.of("approved", false, "feedback", GuardrailCancelResponse.CANCELLED_DEFAULT)));
        List<DaEventEnvelope> events = buffer.getEventsSince("t-c3", null);
        assertThat(events).extracting(DaEventEnvelope::event).doesNotContain("ask_user");
        assertThat(events.get(events.size() - 1).event()).isEqualTo("done");
        assertThat(record.getStatus()).isEqualTo("cancelled");
    }

    // core 把工具线程上的意外错误报成“用户取消”：用户没取消时，前端看到的工具结果改成真实情况
    @Test
    void coreCancelTextIsRelabeledWhenUserDidNotCancel() {
        DaTaskRecord record = new DaTaskRecord("t-e8", "sess-e8", "general", "x");
        run(streaming((request, observer) -> {
            observer.onNext(chunk("tool_call", nativeCall("call_1", "bash", "{}")));
            observer.onNext(chunk("tool_output", nativeResult("call_1", "bash", "completed",
                    "[Interrupted] Tool 'bash' execution was cancelled by user.")));
            observer.onComplete();
        }), record);

        String output = buffer.getEventsSince("t-e8", null).stream()
                .filter(event -> "tool_result".equals(event.event()))
                .map(event -> String.valueOf(dataOf(event).get("output"))).findFirst().orElseThrow();

        assertThat(output).doesNotContain("cancelled by the user.").contains("internal engine error")
                .contains("not cancelled by the user");
    }

    // 同一轮两条权限确认：第一条的续跑期间第二条就答了，回答先存下；续跑停到第二条时不再推提问，带着回答自动续跑
    @Test
    void secondAnswerArrivesDuringFirstContinuation_appliedWithoutReAsk() {
        List<ServeRequest> requests = new ArrayList<>();
        DaTaskRecord record = new DaTaskRecord("t-par", "sess-par", "general", "并行两个 bash");
        List<DaTaskRecord.AnswerAdmission> midRunAnswers = new ArrayList<>();

        DaHandlerTaskExecutor executor = run(answerDuringContinuationHandler(requests, record, midRunAnswers), record);
        assertThat(record.isAwaitingQuestion()).isTrue();
        DaTaskRecord.AnswerAdmission firstAnswer = record.admitAnswer("call_a", ALLOW);
        allow(executor, record, "call_a");

        assertThat(firstAnswer.kind()).isEqualTo(DaTaskRecord.AnswerAdmission.Kind.CLAIMED);
        assertThat(midRunAnswers).extracting(DaTaskRecord.AnswerAdmission::kind)
                .containsExactly(DaTaskRecord.AnswerAdmission.Kind.QUEUED);
        assertThat(requests).as("首轮 + 第一条的续跑 + 自动续跑").hasSize(3);
        assertThat(requests.get(2).getMetadata().get(DaHandlerTaskExecutor.RESUME_TOOL_RESULTS_KEY))
                .isEqualTo(Map.of("call_b", ALLOW));
        assertThat(requests.get(2).getMetadata()).containsEntry(DaRunParamMapper.META_CONTINUATION, Boolean.TRUE)
                .containsEntry(DaRunParamMapper.META_TASK_ID, "t-par");
        List<DaEventEnvelope> events = buffer.getEventsSince("t-par", null);
        assertThat(events.stream().filter(e -> "ask_user".equals(e.event())).count())
                .as("两条确认各问一次，续跑重发的第二条不再推").isEqualTo(2);
        assertThat(events.get(events.size() - 1).event()).isEqualTo("done");
        assertThat(record.getStatus()).isEqualTo("completed");
        assertThat(record.getOutput()).isEqualTo("两个命令都完成");
    }

    @Test
    void bothAnswersArriveBeforeRunStops_resumedTogetherInOneContinuation() {
        List<ServeRequest> requests = new ArrayList<>();
        DaTaskRecord record = new DaTaskRecord("t-two", "sess-two", "general", "并行两个 bash");
        AgentHandler handler = streaming((request, observer) -> {
            requests.add(request);
            if (requests.size() == 1) {
                observer.onNext(interrupts(permissionAsk("bash", "call_a", "sleep 3"),
                        permissionAsk("bash", "call_b", "echo B")));

                // 提问已推出、运行还没收尾时两条都答了
                record.admitAnswer("call_a", ALLOW);
                record.admitAnswer("call_b", Map.of("approved", false, "feedback", "拒绝"));
            } else {
                observer.onNext(answer("完成"));
            }
            observer.onComplete();
        });

        run(handler, record);

        assertThat(requests).hasSize(2);
        assertThat(requests.get(1).getMetadata().get(DaHandlerTaskExecutor.RESUME_TOOL_RESULTS_KEY))
                .isEqualTo(Map.of("call_a", ALLOW, "call_b", Map.of("approved", false, "feedback", "拒绝")));
        assertThat(record.getStatus()).isEqualTo("completed");
    }

    // 并行 5 条写库、逐条作答：core 续跑时把仍未回答的确认全部重发，不能每次都再推给前端
    @Test
    void fiveParallelConfirmations_eachAskedOnceWhileAnsweredOneByOne() {
        List<String> ids = List.of("call_1", "call_2", "call_3", "call_4", "call_5");
        List<ServeRequest> requests = new ArrayList<>();
        DaTaskRecord record = new DaTaskRecord("t-five", "sess-five", "general", "并行 5 条写库");
        DaHandlerTaskExecutor executor = run(streaming((request, observer) -> {
            requests.add(request);
            List<Map<String, Object>> pending = ids.subList(Math.min(requests.size() - 1, ids.size()), ids.size())
                    .stream().map(id -> permissionAsk("bash", id, "insert " + id)).toList();
            observer.onNext(pending.isEmpty() ? answer("5 条都写好了") : interrupts(pending));
            observer.onComplete();
        }), record);

        for (String id : ids) {
            assertThat(record.admitAnswer(id, ALLOW).kind()).isEqualTo(DaTaskRecord.AnswerAdmission.Kind.CLAIMED);
            allow(executor, record, id);
        }

        long asks = buffer.getEventsSince("t-five", null).stream().filter(e -> "ask_user".equals(e.event())).count();
        assertThat(asks).as("5 条确认各下发一次").isEqualTo(5);
        assertThat(record.getStatus()).isEqualTo("completed");
    }

    // 追加消息在最后一次模型调用期间才到：先不发 complete / done，流结束后带着消息续跑一轮
    @Test
    void lateInjection_terminalHeld_thenFollowUpRunCarriesTheMessage() {
        List<ServeRequest> requests = new ArrayList<>();
        AgentHandler handler = streaming((request, observer) -> {
            requests.add(request);
            if (requests.size() == 1) {
                // 最后一次模型调用期间用户追加了消息
                DaInjectionInbox.offer("sess-late", "改成只统计 2025 年");
            }
            observer.onNext(answer("第" + requests.size() + "轮回答"));
            observer.onComplete();
        });
        DaTaskRecord record = new DaTaskRecord("t-late", "sess-late", "general", "原始输入");

        run(handler, record);

        assertThat(requests).hasSize(2);
        assertThat(String.valueOf(requests.get(1).getMessages().get(0).get("content"))).isEqualTo("改成只统计 2025 年");
        assertThat(requests.get(1).getMetadata()).containsEntry(DaRunParamMapper.META_CONTINUATION, Boolean.TRUE);
        List<String> events = buffer.getEventsSince("t-late", null).stream().map(DaEventEnvelope::event).toList();
        assertThat(events.stream().filter("done"::equals).count()).as("只在续跑结束时发一次 done").isEqualTo(1);
        assertThat(events.get(events.size() - 1)).isEqualTo("done");
        assertThat(record.getStatus()).isEqualTo("completed");
        assertThat(DaInjectionInbox.hasPending("sess-late")).isFalse();
    }

    // 单轮到点被中止：前端只收到一条可读的超时原因；core 留在后台的那一轮在推出 done 之前就被标成已取消
    @Test
    void timeoutWithLateCommitError_readableFailureCancelledBeforeDone() {
        DaToolContextRegistry.register(new DaToolContext(ABORT_SESSION, "default-user", List.of()));
        AgentHandler handler = streaming((request, observer) -> {
            observer.onNext(chunk("tool_call", nativeCall("call_1", "sleep", "{\"duration\":3600}")));
            observer.onNext(answer(Map.of("type", "deep_agent_result",
                    "final_result", Map.of("error", "completion_timeout", "task_id", "round_1"))));

            // runtime：core 收尾提交检查点失败，先发错误块再 onError（JiuwenCoreAgentHandler.streamQuery）
            String late = "post agent execute error, session_id=" + ABORT_SESSION
                    + ", agent=deepanalyze-agent, error=''agent store not found''";
            observer.onNext(errorChunk(late));
            observer.onError(new IllegalStateException(late));
        });
        DaTaskRecord record = new DaTaskRecord("t-abort", ABORT_SESSION, "general", "sleep 3600");
        AtomicReference<Boolean> cancelledWhenDonePushed = new AtomicReference<>();
        buffer.subscribe("t-abort", envelope -> {
            if ("done".equals(envelope.event())) {
                cancelledWhenDonePushed.set(DaToolContextRegistry.isCancelled(ABORT_SESSION));
            }
        });

        run(handler, record);

        List<DaEventEnvelope> errors = buffer.getEventsSince("t-abort", null).stream()
                .filter(e -> "error".equals(e.event())).toList();
        assertThat(errors).as("只有一条错误").hasSize(1);
        assertThat(String.valueOf(dataOf(errors.get(0)).get("error"))).contains("单轮运行超过")
                .doesNotContain("agent store not found");
        assertThat(dataOf(errors.get(0)).get("code")).isEqualTo(DaErrorCodes.TIMEOUT);
        assertThat(record.getStatus()).isEqualTo("failed");
        assertThat(cancelledWhenDonePushed.get()).as("推出 done 时后台那一轮已被标成取消").isTrue();
    }

    // 首轮停在两条确认上；第一条的续跑期间用户答了第二条、续跑又停在第二条上；第三次运行两条都完成
    private static AgentHandler answerDuringContinuationHandler(List<ServeRequest> requests, DaTaskRecord record,
            List<DaTaskRecord.AnswerAdmission> midRunAnswers) {
        return streaming((request, observer) -> {
            requests.add(request);
            if (requests.size() == 1) {
                observer.onNext(interrupts(permissionAsk("bash", "call_a", "sleep 3"),
                        permissionAsk("bash", "call_b", "echo B")));
            } else if (requests.size() == 2) {
                // 第一条续跑期间，用户答了第二条
                midRunAnswers.add(record.admitAnswer("call_b", ALLOW));
                observer.onNext(chunk("tool_result", nativeResult("call_a", "bash", "success", "A")));
                observer.onNext(interrupts(permissionAsk("bash", "call_b", "echo B")));
            } else {
                observer.onNext(chunk("tool_result", nativeResult("call_b", "bash", "success", "B")));
                observer.onNext(answer("两个命令都完成"));
            }
            observer.onComplete();
        });
    }

    // 只关心 streamQuery 的 AgentHandler
    private static AgentHandler streaming(BiConsumer<ServeRequest, QueryStreamObserver> body) {
        return new AgentHandler() {
            @Override
            public QueryResponse query(ServeRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
                body.accept(request, observer);
            }
        };
    }

    // 以任务记录的会话跑首轮，返回执行器供后续续跑
    private DaHandlerTaskExecutor run(AgentHandler handler, DaTaskRecord record) {
        ServeRequest first = new ServeRequest();
        first.setConversationId(record.getSessionId());
        first.setMetadata(new LinkedHashMap<>());
        DaHandlerTaskExecutor executor = new DaHandlerTaskExecutor(handler);
        executor.execute(execution(record, first));
        return executor;
    }

    // 允许某条权限确认后续跑
    private void allow(DaHandlerTaskExecutor executor, DaTaskRecord record, String toolCallId) {
        executor.execute(execution(record,
                DaHandlerTaskExecutor.permissionContinuation(record, record.getTaskId(), Map.of(toolCallId, ALLOW))));
    }

    private DaTaskExecution execution(DaTaskRecord record, ServeRequest request) {
        return new DaTaskExecution(record.getTaskId(), request,
                new DaEventTranslator(record.getTaskId(), "general", record.getToolCallLedger()), buffer, record);
    }
}
