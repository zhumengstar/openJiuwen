/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.impression;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.wealthpilot.agent.model.AgentEvent;
import com.wealthpilot.agent.model.ErrorEvent;
import com.wealthpilot.agent.model.TextEvent;
import com.wealthpilot.mcp.McpClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Scheduler;

import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 客户初印象生成服务（移植 Python backend/app/api/customers.py
 * customer_first_impression_stream 的 gen()：直连轻量模型 one-shot，脱离 ReAct/DeepAgent）。
 *
 * <p><b>流程</b>（计划 Phase 4）：进程内 ConcurrentHashMap 缓存命中 → Flux.just(整段
 * TextEvent)（done 由 SseStreamPump 收尾）；未命中 → mcpClient.getCustomerFull
 * （empty → error 帧「无法获取客户信息」）→ CustomerFactCompressor.compress →
 * LlmStreamer 阻塞迭代包成 Flux（Flux.create 在 agentStreamScheduler 上泵送，
 * getContent 增量 → TextEvent；getReasoningContent 不发——初印象模型走低思考档，
 * 前端也不渲染初印象思考过程）。</p>
 *
 * <p><b>守卫链</b>（Python asyncio.timeout 双层 + 零产出重试的 Reactor 等效）：</p>
 * <ul>
 * <li>逐 chunk 停滞：{@code .timeout(15s)}——Reactor timeout 即「上一元素起无新元素
 * 超时」，每元素自动重置，等价 Python 每次 anext 包 asyncio.timeout(15)；</li>
 * <li>零产出停滞 → 换新请求重试 1 次（Python: for attempt in range(2)）；已有产出停滞
 * → 直接 error 帧「生成停滞，请重试」不重试；</li>
 * <li>总时长：{@code .take(60s)} 到点截流（等价 Python async with asyncio.timeout(60)
 * 包裹整个重试循环），concatWith 按「是否自然完成」区分截流 → error 帧
 * 「生成超时（60s），请重试」；</li>
 * <li>结束时累计文本（strip 后）>=50 字写缓存；停滞/生成失败路径不缓存
 * （Python 同款；正常完成的阈值按计划取 >=50，Python 为非空即缓存，见 deviations）；</li>
 * <li>一切失败折叠为 {type:error} 事件帧后正常 complete，绝不把异常抛给
 * SseEmitter（计划：不 completeWithError）；客户端断连 cancel → 不写缓存
 * （Python GeneratorExit：yield 之后的缓存代码不执行）。</li>
 * </ul>
 *
 * <p><b>停滞迭代器弃置</b>：Java Iterator 无 Python aiter.aclose() 等价物，停滞/截流时
 * 置 stop 标志让泵线程在下一个检查点退出，阻塞中的 hasNext() 由 SDK client 超时
 * （wealthpilot.llm.timeout-seconds）收尾——与 DeepAgentRuntime 的 requestAbort 取舍一致。</p>
 *
 * @since 0.1.0
 */
@Slf4j
@Component
public class ImpressionService {
    /**
     * Python: async with asyncio.timeout(15) 包 anext——逐 chunk 停滞守卫
     */
    static final Duration STALL_TIMEOUT = Duration.ofSeconds(15);

    /**
     * Python: async with asyncio.timeout(60) 包整个重试循环——总时长守卫
     */
    static final Duration TOTAL_TIMEOUT = Duration.ofSeconds(60);

    /**
     * Python: for attempt in range(2)——零产出停滞最多换 1 次新请求
     */
    static final int MAX_RETRY = 1;

    /**
     * 计划 Phase 4：结束时累计文本 >=50 字才写缓存（Python 超时分支同款阈值）
     */
    static final int MIN_CACHE_CHARS = 50;

    /**
     * Python: f"初印象生成失败：{e}"[:500]
     */
    static final int FAILURE_TEXT_MAX = 500;
    static final String FAILURE_PREFIX = "初印象生成失败：";

    /**
     * 计划口径「无法获取客户信息」（Python 原文为「客户不存在」，见 deviations）
     */
    static final String CUSTOMER_MISSING_ERROR = "无法获取客户信息";

    /**
     * Python: yield sse_frame({"type": "error", "error": "生成停滞，请重试"})
     */
    static final String STALLED_ERROR = "生成停滞，请重试";

    /**
     * Python: yield sse_frame({"type": "error", "error": "生成超时（60s），请重试"})
     */
    static final String TIMEOUT_ERROR = "生成超时（60s），请重试";

    /**
     * Python customers.py _IMPRESSIONS: dict[int, str]——进程内缓存，命中即一次性回放
     */
    private final ConcurrentHashMap<Integer, String> cache = new ConcurrentHashMap<>();

    private final McpClient mcpClient;
    private final CustomerFactCompressor compressor;
    private final LlmStreamer streamer;
    private final Scheduler agentStreamScheduler;
    private final Duration stallTimeout;
    private final Duration totalTimeout;

    @Autowired
    public ImpressionService(McpClient mcpClient,
                             CustomerFactCompressor compressor,
                             LlmStreamer streamer,
                             @Qualifier("agentStreamScheduler") Scheduler agentStreamScheduler) {
        this(mcpClient, compressor, streamer, agentStreamScheduler, STALL_TIMEOUT, TOTAL_TIMEOUT);
    }

    /**
     * 测试构造器：自定义守卫时长（隔离总时长守卫需把停滞守卫推后，见 ImpressionServiceTest）
     */
    ImpressionService(McpClient mcpClient,
                      CustomerFactCompressor compressor,
                      LlmStreamer streamer,
                      Scheduler agentStreamScheduler,
                      Duration stallTimeout,
                      Duration totalTimeout) {
        this.mcpClient = mcpClient;
        this.compressor = compressor;
        this.streamer = streamer;
        this.agentStreamScheduler = agentStreamScheduler;
        this.stallTimeout = stallTimeout;
        this.totalTimeout = totalTimeout;
    }

    /**
     * 已生成的初印象回放（Python _IMPRESSIONS.get(customer_id)；stream() 内部走同一缓存）
     *
     * @param customerId customerId
     * @return result
     */
    public Optional<String> cached(int customerId) {
        return Optional.ofNullable(cache.get(customerId));
    }

    /**
     * 初印象事件流（冷流，订阅时才查缓存/拉客户/调模型；由 SseStreamPump 泵成 data-only SSE 帧）。
     * 终局恒为正常 complete（业务失败已折叠为 ErrorEvent），泵负责补 done 帧。
     *
     * @param customerId customerId
     * @return result
     */
    public Flux<AgentEvent> stream(int customerId) {
        return Flux.defer(() -> {
            // Python gen(): cached = _IMPRESSIONS.get(customer_id) → 整段一次性回放 + done
            String hit = cache.get(customerId);
            if (hit != null) {
                log.debug("First impression cache hit for customer {}", customerId);
                return Flux.just(textEvent(hit));
            }
            StreamState state = new StreamState(customerId);
            return mcpClient.getCustomerFull(customerId)
                    .flatMapMany(full -> full == null || full.isEmpty()

                            // Python: if full is None → error 帧（文案按计划取「无法获取客户信息」）
                            ? Flux.just(errorEvent(CUSTOMER_MISSING_ERROR))
                            : generate(customerId, full, state))

                    // Mono.empty（McpClient 404 语义：detail ok=false）→ 同客户缺失 error 帧
                    .switchIfEmpty(Flux.defer(() -> Flux.just(errorEvent(CUSTOMER_MISSING_ERROR))))

                    // 一切失败 → error 事件帧后正常 complete（绝不把异常抛给 emitter）
                    .onErrorResume(e -> Flux.just(state.toErrorEvent(e)))

                    // 终局缓存判定（cancel/断连不触发——Python GeneratorExit 同款）
                    .doOnComplete(state::cacheIfEligible);
        });
    }

    /**
     * Python gen() 的 try 块：压缩事实 → 守卫链包裹的 LLM 流 → TextEvent 映射
     *
     * @param customerId customerId
     * @param full full
     * @param state state
     * @return result
     */
    private Flux<AgentEvent> generate(int customerId, Map<String, Object> full, StreamState state) {
        // Python: _impression_user_prompt(full) 内联在每次 model.stream 消息里（纯函数，算一次重试复用）
        String userPrompt = compressor.compress(full);
        return guardedAttempts(customerId, userPrompt, state, 0)
                .doOnComplete(() -> state.naturalComplete.set(true))

                // Python asyncio.timeout(60)：take(Duration) 到点 cancel 上游并正常 complete，
                // concatWith 依 naturalComplete 区分「自然完成」与「总时长截流」（后者折叠为超时 error）
                .take(totalTimeout)
                .concatWith(Flux.defer(() -> state.naturalComplete.get()
                        ? Flux.<String>empty()
                        : Flux.<String>error(new ImpressionTimeoutException())))
                .map(ImpressionService::textEvent);
    }

    /**
     * 单次 attempt：阻塞迭代泵送 + 逐 chunk 停滞守卫 + 零产出重试。
     * Python: for attempt in range(2) 循环体——每 attempt 重建流（换新请求）。
     *
     * @param customerId customerId
     * @param userPrompt userPrompt
     * @param state state
     * @param attempt attempt
     * @return result
     */
    private Flux<String> guardedAttempts(int customerId, String userPrompt, StreamState state, int attempt) {
        return attemptStream(userPrompt)

                // Python: parts.append(text)（emitted 计数即 len(parts)，零产出重试的判据）
                .doOnNext(state::accept)
                .timeout(stallTimeout)
                .onErrorResume(TimeoutException.class, e -> {
                    if (state.emitted.get() == 0 && attempt < MAX_RETRY) {
                        // Python: 零产出停滞 → attempt+1 换新请求重试（旧流 best-effort 关闭；
                        // Java 无 aclose，弃置迭代器由 SDK client 超时收尾，stop 标志让泵线程退出）
                        log.info("[IMP] cid={} stream stalled (zero output), retrying with fresh request, attempt={}",
                                customerId, attempt + 1);
                        return guardedAttempts(customerId, userPrompt, state, attempt + 1);
                    }

                    // Python: print("[IMP] cid=... stream stalled, parts=..., attempt=...")
                    log.info("[IMP] cid={} stream stalled, parts={}, attempt={}",
                            customerId, state.emitted.get(), attempt);
                    return Flux.error(new ImpressionStalledException());
                });
    }

    /**
     * LlmStreamer 阻塞迭代 → 文本增量 Flux（在 agentStreamScheduler 专用线程上泵送）
     *
     * @param userPrompt userPrompt
     * @return result
     */
    private Flux<String> attemptStream(String userPrompt) {
        return Flux.<String>create(sink -> {
            AtomicBoolean stop = new AtomicBoolean(false);
            sink.onCancel(() -> stop.set(true));
            sink.onDispose(() -> stop.set(true));
            try {
                Iterator<AssistantMessageChunk> iterator =
                        streamer.stream(ImpressionPrompt.SYSTEM_PROMPT, userPrompt);
                while (!stop.get() && iterator.hasNext()) {
                    AssistantMessageChunk chunk = iterator.next();

                    // Python: text = chunk.content if isinstance(chunk.content, str) else ""; if text: yield
                    // getReasoningContent 不发：初印象模型走低思考档（noThinkingExtraFields）
                    Object content = chunk == null ? null : chunk.getContent();
                    if (content instanceof String text && !text.isEmpty()) {
                        sink.next(text);
                    }
                }
                if (!stop.get()) {
                    sink.complete();
                }
            } catch (Throwable t) {
                // 专用包装：把源自身异常与 .timeout(stallTimeout) 算子的 TimeoutException 严格区分
                //（Python except TimeoutError 只捕 asyncio.timeout 的停滞，其余走 except Exception）
                sink.error(new StreamSourceException(t));
            }
        }, FluxSink.OverflowStrategy.BUFFER).subscribeOn(agentStreamScheduler);
    }

    // ---------- 事件构造（对齐 AgentEventMapper 的 new + setter 模式） ----------

    static AgentEvent textEvent(String text) {
        TextEvent e = new TextEvent();
        e.setType("text");
        e.setText(text);
        return e;
    }

    static AgentEvent errorEvent(String error) {
        ErrorEvent e = new ErrorEvent();
        e.setType("error");
        e.setError(error);
        return e;
    }

    // ---------- 终局状态（每次订阅一个实例；Reactor 信号串行化保证可见性） ----------

    /**
     * Python gen() 闭包内 parts/stalled/缓存判定的等价物。text/emitted 在泵线程追加，
     * cacheIfEligible 在终结信号线程读取——Reactive Streams 对同一订阅者的信号交付
     * 有 happens-before 保证（与 SessionController.ChatStreamState 同一前提）。
     */
    private final class StreamState {
        private final int customerId;
        private final StringBuilder text = new StringBuilder();
        private final AtomicInteger emitted = new AtomicInteger();
        private final AtomicBoolean naturalComplete = new AtomicBoolean(false);

        /**
         * 停滞/生成失败 → false（Python 停滞与 except 分支不写缓存）；正常完成/总超时 → true
         */
        private final AtomicBoolean cacheable = new AtomicBoolean(true);

        StreamState(int customerId) {
            this.customerId = customerId;
        }

        /**
         * Python: parts.append(text)
         *
         * @param chunk 文本块
         */
        void accept(String chunk) {
            text.append(chunk);
            emitted.incrementAndGet();
        }

        /**
         * 异常 → error 事件帧（三类终局与 Python gen() 的 except 分支一一对应）
         *
         * @param e 异常
         * @return 错误事件
         */
        AgentEvent toErrorEvent(Throwable e) {
            if (e instanceof ImpressionStalledException) {
                // Python: yield {"type":"error","error":"生成停滞，请重试"}; return（不缓存）
                cacheable.set(false);
                return errorEvent(STALLED_ERROR);
            }
            if (e instanceof ImpressionTimeoutException) {
                // Python except TimeoutError: partial >= 50 仍写缓存（cacheIfEligible 随后执行）再发 error 帧
                return errorEvent(TIMEOUT_ERROR);
            }

            // Python except Exception: yield {"type":"error","error":f"初印象生成失败：{e}"[:500]}（不缓存）
            cacheable.set(false);
            Throwable real = (e instanceof StreamSourceException && e.getCause() != null) ? e.getCause() : e;
            String message = real.getMessage() != null && !real.getMessage().isBlank()
                    ? real.getMessage()
                    : real.getClass().getSimpleName();
            String failure = FAILURE_PREFIX + message;
            return errorEvent(failure.length() > FAILURE_TEXT_MAX
                    ? failure.substring(0, FAILURE_TEXT_MAX)
                    : failure);
        }

        /**
         * Python: content = "".join(parts).strip() → 写缓存（阈值按计划取 >=50 字）
         */
        void cacheIfEligible() {
            if (!cacheable.get()) {
                return;
            }
            String content = text.toString().strip();
            if (content.length() >= MIN_CACHE_CHARS) {
                cache.put(customerId, content);
                log.debug("Cached first impression for customer {} ({} chars)", customerId, content.length());
            }
        }
    }

    // ---------- 终局异常类型（仅服务内部流转，不出 error 帧文案） ----------

    /**
     * 停滞（已有产出，或零产出且重试耗尽）→「生成停滞，请重试」
     */
    static final class ImpressionStalledException extends RuntimeException {
        ImpressionStalledException() {
            super("impression stream stalled");
        }
    }

    /**
     * 总时长 60s 截流 →「生成超时（60s），请重试」（自定义类型与停滞的 TimeoutException 区分）
     */
    static final class ImpressionTimeoutException extends RuntimeException {
        ImpressionTimeoutException() {
            super("impression stream exceeded total timeout");
        }
    }

    /**
     * LLM 源自身异常包装：与 .timeout() 算子产生的 TimeoutException 严格区分（见 attemptStream）
     */
    static final class StreamSourceException extends RuntimeException {
        StreamSourceException(Throwable cause) {
            super(cause);
        }
    }
}
