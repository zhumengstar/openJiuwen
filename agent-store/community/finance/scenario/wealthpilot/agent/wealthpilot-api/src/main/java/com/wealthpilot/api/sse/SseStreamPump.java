/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.sse;

import com.wealthpilot.agent.model.AgentEvent;
import com.wealthpilot.agent.model.DoneEvent;
import com.wealthpilot.agent.model.ErrorEvent;
import com.wealthpilot.agent.model.FinalEvent;
import com.wealthpilot.agent.model.InterruptEvent;
import com.wealthpilot.agent.model.RawEvent;
import com.wealthpilot.agent.model.ReasoningEvent;
import com.wealthpilot.agent.model.TextEvent;
import com.wealthpilot.agent.model.ToolCallEvent;
import org.reactivestreams.Subscription;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AgentEvent 流 → SSE 泵（移植 Python backend/app/api/sessions.py {@code event_stream}
 * 与 backend/app/agent/sse.py {@code sse_frame}/{@code map_chunk} 的输出侧语义）。
 *
 * <p><b>帧契约</b>（frontend/src/types.ts SseEvent，帧 Map 手工构造、键为字面量）：</p>
 * <ul>
 * <li>text → {@code {"type":"text","text":...}}</li>
 * <li>reasoning → {@code {"type":"reasoning","text":...}}</li>
 * <li>tool_call → {@code {"type":"tool_call","tool":{phase,name,args|preview}}}
 * （tool 内层形状对齐 Python ToolTrackingRail：start 帧带 args、end 帧带 preview）</li>
 * <li>final → {@code {"type":"final","content":...}}；interrupt → {@code {"type":"interrupt","content":...}}</li>
 * <li>error → {@code {"type":"error","error":截 1000}}（Python: error[:1000]）</li>
 * <li>done → {@code {"type":"done"}}；未知事件 → {@code {"type":原类型,"data":payload}}（RawEvent 透传）</li>
 * </ul>
 *
 * <p><b>data-only</b>：一律 {@code emitter.send(SseEmitter.event().data(map, APPLICATION_JSON))}，
 * 不设 event name——前端只解析 {@code data:} 行（frontend/src/api.ts streamChat）。</p>
 *
 * <p><b>断连语义</b>（对齐 Python GeneratorExit：生成器被取消 → yield 之后的落库代码不执行）：
 * send 抛 IOException（客户端断开）或 IllegalStateException（emitter 已完成/超时）→
 * 标记断连 + 取消订阅（触发 DeepAgentRuntime 的 sink.onCancel → requestAbort 中止 agent）
 * + {@code handlers.onDisconnect()}（调用方跳过落库）+ {@code emitter.complete()}。</p>
 *
 * <p><b>错误语义</b>：agent 流异常 → {@code handlers.onAgentError(t)}，由调用方发
 * {@code {type:error}} 帧后继续走落库 + {@code {type:done}} + complete()
 * （Python except 分支同款：错误帧后仍落库仍发 done），<b>绝不 completeWithError</b>。</p>
 *
 * <p><b>正常完成</b>：{@code handlers.onComplete()}（调用方落库）→ {@code {type:done}} 帧
 * → {@code emitter.complete()}。</p>
 *
 * <p>emitter 生命周期清理钩子（onTimeout/onError/onCompletion → 取消订阅/按断连处理）由
 * {@code pump} 内部注册——Disposable 只有泵持有；controller 只负责按
 * {@code wealthpilot.agent.chat-stream-timeout-seconds}（默认 60 分钟，glm-5.3 长思考
 * 单轮可达分钟级，短超时会误杀长任务）构造 emitter。</p>
 *
 * @since 0.1.0
 */
public final class SseStreamPump {
    private static final Logger log = LoggerFactory.getLogger(SseStreamPump.class);

    /**
     * 错误消息截断长度（Python sessions.py: {"type":"error","error":error[:1000]}）
     */
    static final int ERROR_TEXT_MAX = 1000;

    /**
     * 泵生命周期回调（controller 实现：收集/落库/错误帧都由调用方决定，泵只管帧发送与断连控制）。
     *
     * @since 0.1.0
     */
    public interface StreamHandlers {
        /**
         * agent 流异常终止。调用方须发 {@code {type:error,error:消息截1000}} 帧后继续
         * 落库 + {@code {type:done}} 帧 + {@code emitter.complete()}（绝不 completeWithError）。
         * 注意：线程池拒绝（subscribeOn 调度失败）也经此回调同步到达
         * （reactor 实证：ReactorRejectedExecutionException 走 onError，不从 subscribe() 抛出）。
         */
        void onAgentError(Throwable t);

        /**
         * 流正常完成：调用方落库；泵随后发 {@code {type:done}} 帧并 {@code emitter.complete()}。
         */
        void onComplete();

        /**
         * 客户端断连/emitter 超时：调用方跳过落库（Python GeneratorExit 语义）；泵已取消订阅并 complete。
         */
        void onDisconnect();
    }

    private SseStreamPump() {
    }

    /**
     * 订阅事件流并把每帧写入 emitter。同步流（如测试的 Flux.just）在调用线程内跑完；
     * 生产流由 DeepAgentRuntime subscribeOn(agentStreamScheduler) 在专用线程泵送。
     *
     * @param emitter emitter
     * @param events events
     * @param handlers handlers
     */
    public static void pump(SseEmitter emitter, Flux<AgentEvent> events, StreamHandlers handlers) {
        // closed：断连或正常终止标记——短路后续帧、生命周期回调与重复终止
        AtomicBoolean closed = new AtomicBoolean(false);

        // 上游 Subscription：doOnSubscribe 在 subscribe() 调用栈内、任何 onNext 之前设置
        // （同步流在调用线程，subscribeOn 流也在调用线程拿到 SubscribeOnSubscriber），
        // 断连分支 cancel() 必达——触发 DeepAgentRuntime 的 sink.onCancel → requestAbort。
        AtomicReference<Subscription> upstreamRef = new AtomicReference<>();

        events.doOnSubscribe(upstreamRef::set)
                .subscribe(
                event -> {
                    if (closed.get()) {
                        return;
                    }
                    try {
                        sendFrame(emitter, toFrame(event));
                    } catch (IOException | IllegalStateException e) {
                        // IOException=客户端断开；IllegalStateException=emitter 已完成/超时。
                        // 对齐 Python GeneratorExit：断连 → 取消订阅（sink.onCancel → requestAbort）
                        // → onDisconnect（跳过落库）→ complete。
                        if (closed.compareAndSet(false, true)) {
                            log.info("SSE client disconnected (skip persisting): {}", e.toString());
                            cancelQuietly(upstreamRef.get());
                            handlers.onDisconnect();
                            completeQuietly(emitter);
                        }
                    }
                },
                error -> {
                    if (closed.compareAndSet(false, true)) {
                        handlers.onAgentError(error);
                    }
                },
                () -> {
                    if (closed.compareAndSet(false, true)) {
                        handlers.onComplete(); // 落库（Python：yield 完最后一个 chunk 后 store.add_message）
                        try {
                            sendFrame(emitter, doneFrame());
                        } catch (IOException | IllegalStateException e) {
                            // done 帧前一刻断连：落库已发生（Python 同样先落库再 yield done）
                            log.info("SSE done frame not delivered (client gone): {}", e.toString());
                        }
                        completeQuietly(emitter);
                    }
                });

        // emitter 生命周期清理：timeout/error → 视同断连（取消订阅 → requestAbort，跳过落库）；
        // completion → 兜底取消订阅（幂等：正常结束后 cancel 为 no-op，防止 agent 空转）。
        emitter.onTimeout(() -> onEmitterGone(closed, upstreamRef, handlers, "timeout"));
        emitter.onError(t -> onEmitterGone(closed, upstreamRef, handlers, "error: " + t));
        emitter.onCompletion(() -> cancelQuietly(upstreamRef.get()));
    }

    /**
     * onTimeout/onError：MVC 随即结束异步请求，无需（也不应）再调 complete()。
     */
    private static void onEmitterGone(AtomicBoolean closed, AtomicReference<Subscription> upstreamRef,
                                      StreamHandlers handlers, String why) {
        if (closed.compareAndSet(false, true)) {
            log.info("SSE emitter {} → cancel agent stream, skip persisting", why);
            cancelQuietly(upstreamRef.get());
            handlers.onDisconnect();
        }
    }

    // ---------- 帧构造（键为字面量；LinkedHashMap 保键序，命名策略不改 Map key） ----------

    /**
     * AgentEvent → 前端契约帧 Map（对齐 Python sse.py map_chunk 的输出形状，见类 javadoc）。
     */
    public static Map<String, Object> toFrame(AgentEvent event) {
        Map<String, Object> frame = new LinkedHashMap<>();
        if (event instanceof TextEvent e) {
            frame.put("type", "text");
            frame.put("text", nz(e.getText()));
        } else if (event instanceof ReasoningEvent e) {
            frame.put("type", "reasoning");
            frame.put("text", nz(e.getText()));
        } else if (event instanceof ToolCallEvent e) {
            frame.put("type", "tool_call");
            frame.put("tool", toolPayload(e));
        } else if (event instanceof FinalEvent e) {
            frame.put("type", "final");
            frame.put("content", e.getContent()); // content 可为 null（Python frame.get("content") 同款）
        } else if (event instanceof InterruptEvent e) {
            frame.put("type", "interrupt");
            frame.put("content", e.getContent());
        } else if (event instanceof ErrorEvent e) {
            frame.put("type", "error");
            frame.put("error", truncate(nz(e.getError()), ERROR_TEXT_MAX));
        } else if (event instanceof DoneEvent) {
            frame.put("type", "done");
        } else if (event instanceof RawEvent e) {
            // Python sse.py 兜底：{"type": str(ctype or "event"), "data": out}
            frame.put("type", e.getType() == null || e.getType().isBlank() ? "event" : e.getType());
            frame.put("data", e.getData());
        } else {
            frame.put("type", event != null && event.getType() != null ? event.getType() : "event");
        }
        return frame;
    }

    /**
     * tool_call 帧的 tool 内层（也是 assistant 消息 tool_calls 落库的元素形状）。
     * 对齐 Python runtime.py ToolTrackingRail：start 帧 {phase,name,args}，end 帧 {phase,name,preview}。
     */
    public static Map<String, Object> toolPayload(ToolCallEvent event) {
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("phase", event.getPhase());
        tool.put("name", event.getName());
        if ("end".equals(event.getPhase())) {
            tool.put("preview", nz(event.getPreview()));
        } else {
            // start（及未知 phase）：args 键恒在（Python start 帧恒带 args，值可为 null）
            tool.put("args", event.getArgs());
        }
        return tool;
    }

    /**
     * {@code {"type":"done"}}（Python sessions.py: yield sse_frame({"type": "done"})）
     */
    public static Map<String, Object> doneFrame() {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "done");
        return frame;
    }

    /**
     * {@code {"type":"error","error":截 1000}}（Python: error[:1000]）
     */
    public static Map<String, Object> errorFrame(String error) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "error");
        frame.put("error", truncate(nz(error), ERROR_TEXT_MAX));
        return frame;
    }

    /**
     * data-only 发送：不设 event name，前端只解析 data: 行。
     *
     * @param emitter emitter
     * @param frame frame
     * @throws IOException when error
     */
    public static void sendFrame(SseEmitter emitter, Map<String, Object> frame) throws IOException {
        emitter.send(SseEmitter.event().data(frame, MediaType.APPLICATION_JSON));
    }

    // ---------- helpers ----------

    private static void cancelQuietly(Subscription subscription) {
        if (subscription != null) {
            try {
                subscription.cancel();
            } catch (RuntimeException e) {
                log.debug("SSE subscription cancel failed (ignored): {}", e.toString());
            }
        }
    }

    private static void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (RuntimeException e) {
            log.debug("SSE emitter complete failed (ignored): {}", e.toString());
        }
    }

    static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }
}
