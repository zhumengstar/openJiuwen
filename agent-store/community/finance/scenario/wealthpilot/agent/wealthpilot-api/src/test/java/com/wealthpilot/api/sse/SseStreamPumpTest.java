/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.sse;

import com.wealthpilot.agent.model.AgentEvent;
import com.wealthpilot.agent.model.ErrorEvent;
import com.wealthpilot.agent.model.FinalEvent;
import com.wealthpilot.agent.model.RawEvent;
import com.wealthpilot.agent.model.TextEvent;
import com.wealthpilot.agent.model.ToolCallEvent;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SseStreamPump 单测（任务清单：正常序 text→final→done / error 帧后仍 done+落库 /
 * 断连走 onDisconnect 不落库），另覆盖 data-only 帧形状与 emitter 超时钩子。
 */
class SseStreamPumpTest {
    // ---------- 测试替身 ----------
    /**
     * 捕获帧的 emitter：SseEmitter.send(SseEventBuilder) 在 MVC 初始化前也能被覆写捕获
     * （builder.build() 的 DataWithMediaType 数据项即真实写出的内容）。
     */
    static class RecordingEmitter extends SseEmitter {
        final List<Map<String, Object>> frames = new ArrayList<>();

        /**
         * builder.build() 全部原始数据项（断言 data-only：不得出现 "event:" 前缀项）
         */
        final List<Object> rawItems = new ArrayList<>();
        boolean completed;
        Throwable completedWithError;

        /**
         * send 总次数（含失败的）
         */
        int sendAttempts;

        /**
         * 第 failOnSend（1 起）次 send 抛 IOException 模拟客户端断连
         */
        int failOnSend = Integer.MAX_VALUE;
        Runnable timeoutCallback;
        Runnable completionCallback;
        Consumer<Throwable> errorCallback;

        RecordingEmitter() {
            super(0L);
        }

        /**
         * send.
         *
         * @param builder builder
         * @throws IOException when error
         */
        @Override
        public void send(SseEventBuilder builder) throws IOException {
            sendAttempts++;
            if (sendAttempts == failOnSend) {
                // 先于记录抛出：断连帧不算已送达
                throw new IOException("Broken pipe (simulated)");
            }
            for (DataWithMediaType item : builder.build()) {
                rawItems.add(item.getData());
                if (item.getData() instanceof Map<?, ?> map) {
                    frames.add(castMap(map));
                }
            }
        }

        /**
         * complete.
         */
        @Override
        public void complete() {
            completed = true;
            if (completionCallback != null) {
                completionCallback.run();
            }
        }

        /**
         * completeWithError.
         *
         * @param failure failure
         */
        @Override
        public void completeWithError(Throwable failure) {
            completedWithError = failure;
        }

        /**
         * onTimeout.
         *
         * @param callback callback
         */
        @Override
        public void onTimeout(Runnable callback) {
            this.timeoutCallback = callback;
        }

        /**
         * onError.
         *
         * @param callback callback
         */
        @Override
        public void onError(Consumer<Throwable> callback) {
            this.errorCallback = callback;
        }

        /**
         * onCompletion.
         *
         * @param callback callback
         */
        @Override
        public void onCompletion(Runnable callback) {
            this.completionCallback = callback;
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> castMap(Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
    }

    /**
     * 记录回调的 handlers；onAgentError 按 controller 契约发 error 帧→"落库"→done→complete
     */
    static class TestHandlers implements SseStreamPump.StreamHandlers {
        final SseEmitter emitter;
        int completeCalls;
        int disconnectCalls;
        Throwable agentError;
        boolean persisted;

        TestHandlers(SseEmitter emitter) {
            this.emitter = emitter;
        }

        /**
         * onAgentError.
         *
         * @param t t
         */
        @Override
        public void onAgentError(Throwable t) {
            agentError = t;

            // controller 契约：错误帧（截 1000）后继续落库 + done + complete，绝不 completeWithError
            try {
                SseStreamPump.sendFrame(emitter, SseStreamPump.errorFrame(
                        t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
            } catch (IOException ignored) {
                // 测试内不会发生
            }
            persisted = true; // 代表 controller 的 persistAssistant()
            try {
                SseStreamPump.sendFrame(emitter, SseStreamPump.doneFrame());
            } catch (IOException ignored) {
                // 测试内不会发生
            }
            emitter.complete();
        }

        /**
         * onComplete.
         */
        @Override
        public void onComplete() {
            completeCalls++;
            persisted = true;
        }

        /**
         * onDisconnect.
         */
        @Override
        public void onDisconnect() {
            disconnectCalls++;
        }
    }

    // ---------- 用例 ----------

    @Test
    void normalSequence_textFinalDone_dataOnly() {
        RecordingEmitter emitter = new RecordingEmitter();
        TestHandlers handlers = new TestHandlers(emitter);

        SseStreamPump.pump(emitter, Flux.just(text("你"), text("好"), finalEvent("答案")), handlers);

        Map<String, Object> finalFrame = new LinkedHashMap<>();
        finalFrame.put("type", "final");
        finalFrame.put("content", "答案");
        Map<String, Object> doneFrame = new LinkedHashMap<>();
        doneFrame.put("type", "done");
        assertThat(emitter.frames).containsExactly(
                Map.of("type", "text", "text", "你"),
                Map.of("type", "text", "text", "好"),
                finalFrame,
                doneFrame);
        assertThat(handlers.completeCalls).isEqualTo(1);
        assertThat(handlers.persisted).isTrue(); // onComplete 落库发生在 done 帧之前
        assertThat(handlers.disconnectCalls).isZero();
        assertThat(emitter.completed).isTrue();
        assertThat(emitter.completedWithError).isNull(); // 绝不 completeWithError

        // data-only：无 "event:" 项，有 "data:" 项（前端只解析 data: 行）
        assertThat(emitter.rawItems).noneMatch(item -> item instanceof String s && s.startsWith("event:"));
        assertThat(emitter.rawItems).anyMatch(item -> item instanceof String s && s.startsWith("data:"));
    }

    @Test
    void agentError_handlerSendsErrorFrameThenDoneAndStillPersists() {
        RecordingEmitter emitter = new RecordingEmitter();
        TestHandlers handlers = new TestHandlers(emitter);

        SseStreamPump.pump(emitter,
                Flux.concat(Flux.just(text("部分")), Flux.error(new RuntimeException("网关炸了"))),
                handlers);

        assertThat(handlers.agentError).isInstanceOf(RuntimeException.class).hasMessage("网关炸了");
        assertThat(handlers.completeCalls).isZero(); // error 与 complete 互斥
        assertThat(handlers.persisted).isTrue();     // error 后仍落库
        assertThat(emitter.completedWithError).isNull();
        assertThat(emitter.completed).isTrue();

        Map<String, Object> errorFrame = new LinkedHashMap<>();
        errorFrame.put("type", "error");
        errorFrame.put("error", "网关炸了");
        Map<String, Object> doneFrame = new LinkedHashMap<>();
        doneFrame.put("type", "done");
        assertThat(emitter.frames).containsExactly(
                Map.of("type", "text", "text", "部分"),
                errorFrame,
                doneFrame);
    }

    @Test
    void disconnect_skipsPersistAndCancelsSubscription() {
        RecordingEmitter emitter = new RecordingEmitter();
        emitter.failOnSend = 2; // 第 2 帧 send 抛 IOException
        TestHandlers handlers = new TestHandlers(emitter);
        AtomicBoolean cancelled = new AtomicBoolean(false);

        Flux<AgentEvent> events = Flux.create(sink -> {
            sink.onCancel(() -> cancelled.set(true)); // DeepAgentRuntime 的 sink.onCancel → requestAbort
            sink.next(text("一"));
            sink.next(text("二"));
            sink.next(text("三"));
            // 不 complete：模拟仍在产出的流
        });

        SseStreamPump.pump(emitter, events, handlers);

        assertThat(cancelled).isTrue();                  // 断连 → 取消订阅 → onCancel(requestAbort)
        assertThat(handlers.disconnectCalls).isEqualTo(1);
        assertThat(handlers.completeCalls).isZero();
        assertThat(handlers.persisted).isFalse();        // 跳过落库（Python GeneratorExit）
        assertThat(emitter.completed).isTrue();          // 泵负责 complete
        assertThat(emitter.completedWithError).isNull();
        assertThat(emitter.frames).containsExactly(Map.of("type", "text", "text", "一"));
    }

    @Test
    void emitterTimeout_cancelsSubscriptionAndDisconnects() {
        RecordingEmitter emitter = new RecordingEmitter();
        TestHandlers handlers = new TestHandlers(emitter);
        AtomicBoolean cancelled = new AtomicBoolean(false);

        Flux<AgentEvent> events = Flux.create(sink -> sink.onCancel(() -> cancelled.set(true)));

        SseStreamPump.pump(emitter, events, handlers);
        assertThat(emitter.timeoutCallback).isNotNull();

        emitter.timeoutCallback.run(); // 模拟容器超时

        assertThat(cancelled).isTrue();
        assertThat(handlers.disconnectCalls).isEqualTo(1);
        assertThat(handlers.completeCalls).isZero();
        assertThat(handlers.persisted).isFalse();
    }

    @Test
    void afterNormalCompletion_timeoutHookIsNoOp() {
        RecordingEmitter emitter = new RecordingEmitter();
        TestHandlers handlers = new TestHandlers(emitter);

        SseStreamPump.pump(emitter, Flux.just(text("好")), handlers);
        assertThat(handlers.completeCalls).isEqualTo(1);

        emitter.timeoutCallback.run(); // 正常结束后容器回调不应再触发断连语义

        assertThat(handlers.disconnectCalls).isZero();
        assertThat(handlers.completeCalls).isEqualTo(1);
    }

    @Test
    void lateFramesAfterDisconnectAreDropped() {
        RecordingEmitter emitter = new RecordingEmitter();
        emitter.failOnSend = 1; // 首帧即断连
        TestHandlers handlers = new TestHandlers(emitter);

        // 同步流：cancel 无法中止 Flux.just 的剩余发射，closed 标记负责丢弃后续帧（不再 send）
        SseStreamPump.pump(emitter, Flux.just(text("一"), text("二"), text("三")), handlers);

        assertThat(emitter.sendAttempts).isEqualTo(1); // 后续两帧被 closed 短路
        assertThat(emitter.frames).isEmpty();
        assertThat(handlers.disconnectCalls).isEqualTo(1);
        assertThat(handlers.persisted).isFalse();
    }

    // ---------- 帧形状 ----------

    @Test
    void toolFrameStartHasArgsEndHasPreview() {
        ToolCallEvent start = new ToolCallEvent();
        start.setType("tool_call");
        start.setPhase("start");
        start.setName("wealth_assistant_customer_detail");
        start.setArgs(Map.of("customerId", 1));
        ToolCallEvent end = new ToolCallEvent();
        end.setType("tool_call");
        end.setPhase("end");
        end.setName("wealth_assistant_customer_detail");
        end.setPreview("结果预览");

        Map<String, Object> startFrame = SseStreamPump.toFrame(start);
        Map<String, Object> endFrame = SseStreamPump.toFrame(end);

        // 对齐 Python ToolTrackingRail：start {phase,name,args}，end {phase,name,preview}
        Map<String, Object> startTool = new HashMap<>();
        startTool.put("phase", "start");
        startTool.put("name", "wealth_assistant_customer_detail");
        startTool.put("args", Map.of("customerId", 1));
        Map<String, Object> endTool = new HashMap<>();
        endTool.put("phase", "end");
        endTool.put("name", "wealth_assistant_customer_detail");
        endTool.put("preview", "结果预览");
        assertThat(startFrame).isEqualTo(Map.of("type", "tool_call", "tool", startTool));
        assertThat(endFrame).isEqualTo(Map.of("type", "tool_call", "tool", endTool));
        assertThat(cast(startFrame.get("tool"))).doesNotContainKey("preview");
        assertThat(cast(endFrame.get("tool"))).doesNotContainKey("args");
    }

    @Test
    void errorFrameTruncatesTo1000() {
        ErrorEvent event = new ErrorEvent();
        event.setType("error");
        event.setError("炸".repeat(1500));

        Map<String, Object> frame = SseStreamPump.toFrame(event);

        assertThat(frame.get("type")).isEqualTo("error");
        assertThat(String.valueOf(frame.get("error"))).hasSize(1000);
        assertThat(String.valueOf(SseStreamPump.errorFrame("x".repeat(2000)).get("error"))).hasSize(1000);
    }

    @Test
    void rawEventPassesThroughTypeAndData() {
        RawEvent raw = new RawEvent();
        raw.setType("custom_chunk");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("someKey", 1);
        raw.setData(data);

        // Python sse.py 兜底：{"type": str(ctype or "event"), "data": out}（data 键原样透传）
        assertThat(SseStreamPump.toFrame(raw)).isEqualTo(Map.of("type", "custom_chunk", "data", data));
    }

    // ---------- 构造助手 ----------

    private static TextEvent text(String value) {
        TextEvent event = new TextEvent();
        event.setType("text");
        event.setText(value);
        return event;
    }

    private static FinalEvent finalEvent(String content) {
        FinalEvent event = new FinalEvent();
        event.setType("final");
        event.setContent(content);
        return event;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }
}
