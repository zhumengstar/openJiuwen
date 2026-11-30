/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.impression;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.wealthpilot.agent.model.AgentEvent;
import com.wealthpilot.agent.model.ErrorEvent;
import com.wealthpilot.agent.model.TextEvent;
import com.wealthpilot.mcp.McpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.Arrays;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ImpressionService 单测（计划 Phase 4）：假 LlmStreamer 注入——缓存回放 / 停滞 15s 触发 /
 * 总时长 60s / 零产出重试 1 次 / >=50 字缓存与 <50 不缓存 / 客户不存在 error 帧。
 *
 * <p><b>时间模型</b>：停滞与总时长守卫都是 Reactor 时间算子（默认 Schedulers.parallel()，
 * 在 Flux.defer 订阅期装配）→ StepVerifier.withVirtualTime 可捕获虚拟时钟；而阻塞泵线程走
 * Schedulers.fromExecutor（真实 executor，不受虚拟时钟工厂替换影响）。停滞场景假迭代器阻塞在
 * latch 上（tearDown 统一释放 + 30s 保险），断言顺序先 expectNext 等真实信号到达、再 thenAwait
 * 推虚拟时钟，确保时序确定无竞态。</p>
 *
 * <p><b>泵任务会合点</b>：停滞计时器触发会 cancel 上游——若 subscribeOn 的泵任务还在
 * executor 队列里未起跑，会被 dispose 标记跳过（stream() 永不执行，calls 计数不确定）。
 * 因此虚拟时钟推进前先用 .then(() -> awaitCalls(n)) 墙钟等待对应 attempt 的泵线程真实
 * 进入 stream()（此刻该 attempt 尚无可取消它的计时器），使 calls 断言完全确定。</p>
 */
class ImpressionServiceTest {
    /**
     * verify 的墙钟上限：虚拟 thenAwait 瞬时完成，真实信号毫秒级到达；上限放宽到 30s
     * 只为容忍冷 JVM/杀软扫描等系统级卡顿（正常路径远小于此），防挂死。
     */
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(30);

    /**
     * 含两次 awaitCalls 真实会合（各 10s 上限）的测试的墙钟上限
     */
    private static final Duration RENDEZVOUS_VERIFY_TIMEOUT = Duration.ofSeconds(45);

    private static final int CID = 7;

    private McpClient mcpClient;
    private RecordingStreamer streamer;
    private ExecutorService pumpExecutor;
    private Scheduler pumpScheduler;

    @BeforeEach
    void setUp() {
        mcpClient = mock(McpClient.class);
        streamer = new RecordingStreamer();

        // G.CON.12：禁 Executors.newCachedThreadPool / 裸 new Thread——defaultThreadFactory
        // 生产线程后重命名/置 daemon；线程池用显式 ThreadPoolExecutor（SynchronousQueue 交接、
        // 60s 空闲回收，等价 cachedThreadPool 语义）
        ThreadFactory pumpFactory = r -> {
            Thread t = Executors.defaultThreadFactory().newThread(r);
            t.setName("imp-test-pump");
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((th, e) ->
                    org.slf4j.LoggerFactory.getLogger(ImpressionServiceTest.class)
                            .warn("imp-test-pump 线程异常退出", e));
            return t;
        };
        pumpExecutor = new ThreadPoolExecutor(0, Integer.MAX_VALUE, 60L, TimeUnit.SECONDS,
                new SynchronousQueue<>(), pumpFactory);
        pumpScheduler = Schedulers.fromExecutor(pumpExecutor);
    }

    @AfterEach
    void tearDown() {
        streamer.releaseAll();       // 放行阻塞中的停滞迭代器，泵线程自然退出
        pumpExecutor.shutdownNow();
    }

    private ImpressionService service() {
        return new ImpressionService(mcpClient, new CustomerFactCompressor(), streamer, pumpScheduler);
    }

    private ImpressionService service(Duration stallTimeout, Duration totalTimeout) {
        return new ImpressionService(mcpClient, new CustomerFactCompressor(), streamer,
                pumpScheduler, stallTimeout, totalTimeout);
    }

    private void givenCustomer(int customerId) {
        Map<String, Object> customer = new LinkedHashMap<>();
        customer.put("CUST_NAME", "测试客户");
        Map<String, Object> full = new LinkedHashMap<>();
        full.put("customer", customer);
        when(mcpClient.getCustomerFull(customerId)).thenReturn(Mono.just(full));
    }

    // ---------- 缓存回放 ----------

    @Test
    void cacheHitReplaysWholeTextAndSkipsModelAndMcp() {
        givenCustomer(CID);
        String first = "初印象正文第一段".repeat(4);   // 32 字
        String second = "初印象正文第二段".repeat(4);  // 32 字 → 合计 64 >= 50 → 写缓存
        streamer.withScript(chunks(chunk(first), chunk(second)));
        ImpressionService svc = service();

        StepVerifier.create(svc.stream(CID))
                .expectNextMatches(text(first))
                .expectNextMatches(text(second))
                .expectComplete()
                .verify(VERIFY_TIMEOUT);

        // prompt 接线：system = ImpressionPrompt 逐字常量；user = 压缩后的事实清单（Python _impression_user_prompt）
        assertThat(streamer.prompts).hasSize(1);
        assertThat(streamer.prompts.get(0).get(0)).isEqualTo(ImpressionPrompt.SYSTEM_PROMPT);
        assertThat(streamer.prompts.get(0).get(1))
                .startsWith("【客户信息】")
                .contains("姓名：测试客户")
                .endsWith("请现在为我生成客户初印象总结。");
        assertThat(svc.cached(CID)).hasValue(first + second);

        // Python gen(): cached is not None → 整段一次性回放（done 由泵收尾），不再碰 MCP/模型
        StepVerifier.create(svc.stream(CID))
                .expectNextMatches(text(first + second))
                .expectComplete()
                .verify(VERIFY_TIMEOUT);
        assertThat(streamer.calls.get()).isEqualTo(1);
        verify(mcpClient, times(1)).getCustomerFull(CID);
    }

    @Test
    void cachesOnlyWhenAccumulatedTextReaches50Chars() {
        givenCustomer(CID);
        ImpressionService svc = service();

        // <50 字 → 不缓存（计划：>=50 才写）
        String shortBody = "短文本不足五十字".repeat(3);   // 24 字
        streamer.withScript(chunks(chunk(shortBody)));
        StepVerifier.create(svc.stream(CID))
                .expectNextMatches(text(shortBody))
                .expectComplete()
                .verify(VERIFY_TIMEOUT);
        assertThat(svc.cached(CID)).isEmpty();

        // 恰好 50 字 → 缓存（边界 >=50）
        String exact50 = "字".repeat(50);
        streamer.withScript(chunks(chunk(exact50)));
        StepVerifier.create(svc.stream(CID))
                .expectNextCount(1)
                .expectComplete()
                .verify(VERIFY_TIMEOUT);
        assertThat(svc.cached(CID)).hasValue(exact50);
    }

    @Test
    void cachedContentIsStrippedAndEmptyChunksSkipped() {
        givenCustomer(CID);
        String body = "字".repeat(60);

        // 空白 chunk（truthy）照发帧（Python if text:），纯空串 chunk 不发；缓存取 strip 后全文
        streamer.withScript(chunks(chunk("  "), chunk(body), chunk(""), chunk("\n")));
        ImpressionService svc = service();

        StepVerifier.create(svc.stream(CID))
                .expectNextMatches(text("  "))
                .expectNextMatches(text(body))
                .expectNextMatches(text("\n"))
                .expectComplete()
                .verify(VERIFY_TIMEOUT);

        // Python: content = "".join(parts).strip() → 写缓存
        assertThat(svc.cached(CID)).hasValue(body);
    }

    // ---------- 停滞守卫（15s，逐 chunk 重置） ----------

    @Test
    void stallAfterOutputEmitsStallErrorWithoutRetryOrCaching() {
        givenCustomer(CID);
        String body = "已产出正文".repeat(12);   // 60 字 >= 50：验证停滞路径即便够阈值也不缓存（Python 同款）
        streamer.withScript(chunksThenStall(chunk(body)));
        ImpressionService svc = service();

        StepVerifier.withVirtualTime(() -> svc.stream(CID))
                .expectNextMatches(text(body))               // 先等真实信号（每元素重置停滞计时）
                .thenAwait(ImpressionService.STALL_TIMEOUT)  // 虚拟 +15s → 停滞守卫触发
                .expectNextMatches(error(ImpressionService.STALLED_ERROR))
                .expectComplete()
                .verify(VERIFY_TIMEOUT);

        assertThat(streamer.calls.get()).isEqualTo(1);   // Python: if parts → error return（不重试）
        assertThat(svc.cached(CID)).isEmpty();
    }

    @Test
    void zeroOutputStallRetriesOnceWithFreshRequest() {
        givenCustomer(CID);
        String body = "重试后正文".repeat(12);   // 60 字 → 重试成功后正常完成 → 缓存
        streamer.withScript(stalling());                 // attempt 0：零产出停滞
        streamer.withScript(chunks(chunk(body)));        // attempt 1：换新请求正常产出
        ImpressionService svc = service();

        StepVerifier.withVirtualTime(() -> svc.stream(CID))

                // 会合点：先等 attempt 0 泵线程真实进入 stream()。停滞计时器触发会 cancel 上游，
                // 若泵任务还在 executor 队列里未起跑，会被 dispose 标记跳过（永不执行）→ calls 计数不确定
                .then(() -> awaitCalls(1))
                .thenAwait(ImpressionService.STALL_TIMEOUT)  // 虚拟 +15s → 零产出 → 换新请求重试
                .expectNextMatches(text(body))
                .expectComplete()
                .verify(VERIFY_TIMEOUT);

        assertThat(streamer.calls.get()).isEqualTo(2);       // Python: for attempt in range(2)
        assertThat(svc.cached(CID)).hasValue(body);
    }

    @Test
    void zeroOutputStallTwiceEmitsStallError() {
        givenCustomer(CID);
        streamer.withScript(stalling());
        streamer.withScript(stalling());
        ImpressionService svc = service();

        StepVerifier.withVirtualTime(() -> svc.stream(CID))

                // 每段虚拟推进前先等对应 attempt 的泵线程真实进入 stream()：
                // cancel 只会跳过「还在队列里未起跑」的任务，已起跑的泵线程不受影响
                .then(() -> awaitCalls(1))                   // attempt 0 泵已起跑
                .thenAwait(ImpressionService.STALL_TIMEOUT)  // attempt 0 停滞 → 换新请求重试
                .then(() -> awaitCalls(2))                   // attempt 1 泵已起跑（其停滞计时尚未触发）
                .thenAwait(ImpressionService.STALL_TIMEOUT)  // attempt 1 停滞 → 重试耗尽
                .expectNextMatches(error(ImpressionService.STALLED_ERROR))
                .expectComplete()
                .verify(RENDEZVOUS_VERIFY_TIMEOUT);

        assertThat(streamer.calls.get()).isEqualTo(2);   // Python: for attempt in range(2)，两次都真实发起请求
        assertThat(svc.cached(CID)).isEmpty();
    }

    // ---------- 总时长守卫（60s） ----------

    @Test
    void totalTimeoutEmitsTimeoutErrorAndCachesUsablePartial() {
        givenCustomer(CID);
        String partial = "已产出部分正文".repeat(10);   // 70 字 >= 50 → 超时也缓存（Python except TimeoutError 分支）
        streamer.withScript(chunksThenStall(chunk(partial)));

        // 停滞守卫推到 65s（> 总时长 60s）隔离验证总守卫：否则 15s 停滞守卫会在 thenAwait(60s) 途中先触发
        ImpressionService svc = service(ImpressionService.TOTAL_TIMEOUT.plusSeconds(5),
                ImpressionService.TOTAL_TIMEOUT);

        StepVerifier.withVirtualTime(() -> svc.stream(CID))
                .expectNextMatches(text(partial))
                .thenAwait(ImpressionService.TOTAL_TIMEOUT)  // 虚拟 +60s → take 截流 → 超时 error
                .expectNextMatches(error(ImpressionService.TIMEOUT_ERROR))
                .expectComplete()
                .verify(VERIFY_TIMEOUT);

        assertThat(svc.cached(CID)).hasValue(partial);       // Python: partial >= 50 仍写缓存，避免下次重复等
        assertThat(streamer.calls.get()).isEqualTo(1);       // 总超时不重试
    }

    // ---------- 客户缺失 / 失败折叠 ----------

    @Test
    void missingCustomerEmitsErrorFrame() {
        when(mcpClient.getCustomerFull(404)).thenReturn(Mono.empty());       // McpClient 404 语义
        when(mcpClient.getCustomerFull(8)).thenReturn(Mono.just(Map.of()));  // 空包同样视为缺失
        ImpressionService svc = service();

        StepVerifier.create(svc.stream(404))
                .expectNextMatches(error(ImpressionService.CUSTOMER_MISSING_ERROR))
                .expectComplete()
                .verify(VERIFY_TIMEOUT);
        StepVerifier.create(svc.stream(8))
                .expectNextMatches(error(ImpressionService.CUSTOMER_MISSING_ERROR))
                .expectComplete()
                .verify(VERIFY_TIMEOUT);

        assertThat(streamer.calls.get()).isZero();   // 不碰模型
        assertThat(svc.cached(404)).isEmpty();
    }

    @Test
    void mcpFailureEmitsGenerationFailedFrameWithoutCaching() {
        when(mcpClient.getCustomerFull(CID)).thenReturn(Mono.error(new RuntimeException("网关故障")));
        ImpressionService svc = service();

        StepVerifier.create(svc.stream(CID))
                .expectNextMatches(error("初印象生成失败：网关故障"))
                .expectComplete()
                .verify(VERIFY_TIMEOUT);
        assertThat(svc.cached(CID)).isEmpty();
    }

    @Test
    void sourceFailureMessageIsTruncatedTo500Chars() {
        givenCustomer(CID);
        streamer.withScript(throwing(new IllegalStateException("x".repeat(600))));
        ImpressionService svc = service();

        // Python: f"初印象生成失败：{e}"[:500]——前缀计入截断长度
        StepVerifier.create(svc.stream(CID))
                .expectNextMatches(e -> e instanceof ErrorEvent ev
                        && ev.getError().startsWith("初印象生成失败：")
                        && ev.getError().length() == 500)
                .expectComplete()
                .verify(VERIFY_TIMEOUT);
        assertThat(svc.cached(CID)).isEmpty();
    }

    @Test
    void reasoningContentChunksAreNotEmitted() {
        givenCustomer(CID);

        // 初印象模型低思考档：getReasoningContent 不发（Python 只转发 isinstance(chunk.content, str)）
        streamer.withScript(chunks(reasoningChunk("思考过程"), chunk("正文增量"), reasoningChunk("更多思考")));
        ImpressionService svc = service();

        StepVerifier.create(svc.stream(CID))
                .expectNextMatches(text("正文增量"))
                .expectComplete()
                .verify(VERIFY_TIMEOUT);
        assertThat(svc.cached(CID)).isEmpty();   // 4 字 < 50 → 不缓存
    }

    // ---------- 断言 helpers ----------

    /**
     * 墙钟轮询等待假 streamer 被调用到 expected 次（上限 10s，容忍系统级卡顿）；虚拟时钟与真实泵线程的会合点
     *
     * @param expected expected
     */
    private void awaitCalls(int expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (streamer.calls.get() < expected && System.nanoTime() < deadline) {
            LockSupport.parkNanos(10_000_000L); // 10ms（G.CON.10：Thread.sleep 的中断恢复惯用法被禁）
        }
        assertThat(streamer.calls.get()).as("pump thread entered stream()").isEqualTo(expected);
    }

    private static Predicate<AgentEvent> text(String expected) {
        return e -> e instanceof TextEvent t && expected.equals(t.getText());
    }

    private static Predicate<AgentEvent> error(String expected) {
        return e -> e instanceof ErrorEvent ev && expected.equals(ev.getError());
    }

    // ---------- 假流 fixtures ----------

    private static AssistantMessageChunk chunk(String content) {
        AssistantMessageChunk c = new AssistantMessageChunk();
        c.setContent(content);
        return c;
    }

    private static AssistantMessageChunk reasoningChunk(String reasoning) {
        AssistantMessageChunk c = new AssistantMessageChunk();
        c.setReasoningContent(reasoning);   // content 保持 null → 不产出 text 帧
        return c;
    }

    private static Iterator<AssistantMessageChunk> chunks(AssistantMessageChunk... items) {
        return Arrays.asList(items).iterator();
    }

    /**
     * 停滞迭代器：hasNext 阻塞到测试释放（模拟网关整流停滞；30s 保险防测试挂死）
     *
     * @return result
     */
    private Iterator<AssistantMessageChunk> stalling() {
        CountDownLatch latch = new CountDownLatch(1);
        streamer.stalls.add(latch);
        return new Iterator<>() {
            /**
             * hasNext.
             *
             * @return result
             */
            @Override
            public boolean hasNext() {
                // G.CON.10：latch.await 的中断恢复惯用法被禁 → 非中断轮询（保留 30s 保险防挂死）
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (latch.getCount() > 0 && System.nanoTime() < deadline) {
                    LockSupport.parkNanos(2_000_000L);
                }
                return false;
            }

            /**
             * next.
             *
             * @return result
             */
            @Override
            public AssistantMessageChunk next() {
                throw new NoSuchElementException();
            }
        };
    }

    /**
     * 先产出若干 chunk 再停滞（Python：停滞时 parts 非空 → error 不重试）
     *
     * @param first first
     * @return result
     */
    private Iterator<AssistantMessageChunk> chunksThenStall(AssistantMessageChunk... first) {
        Iterator<AssistantMessageChunk> head = chunks(first);
        Iterator<AssistantMessageChunk> tail = stalling();
        return new Iterator<>() {
            /**
             * hasNext.
             *
             * @return result
             */
            @Override
            public boolean hasNext() {
                return head.hasNext() || tail.hasNext();
            }

            /**
             * next.
             *
             * @param e e
             * @return result
             */
            @Override
            public AssistantMessageChunk next() {
                return head.hasNext() ? head.next() : tail.next();
            }
        };
    }

    /**
     * 迭代即抛（模拟 SDK 源故障 → StreamSourceException 包装 → 初印象生成失败帧）
     *
     * @param e e
     * @return result
     */
    private static Iterator<AssistantMessageChunk> throwing(RuntimeException e) {
        return new Iterator<>() {
            /**
             * hasNext.
             *
             * @return result
             */
            @Override
            public boolean hasNext() {
                throw e;
            }

            /**
             * next.
             *
             * @return result
             */
            @Override
            public AssistantMessageChunk next() {
                throw e;
            }
        };
    }

    /**
     * 假 LlmStreamer：每次 stream() 弹出下一个脚本迭代器（对应 Python 每 attempt 重建 aiter）
     */
    private static final class RecordingStreamer implements LlmStreamer {
        private final Deque<Iterator<AssistantMessageChunk>> scripts = new ConcurrentLinkedDeque<>();
        final List<CountDownLatch> stalls = new CopyOnWriteArrayList<>();
        final AtomicInteger calls = new AtomicInteger();
        final List<List<String>> prompts = new CopyOnWriteArrayList<>();

        RecordingStreamer withScript(Iterator<AssistantMessageChunk> script) {
            scripts.addLast(script);
            return this;
        }

        /**
         * stream.
         *
         * @param systemPrompt systemPrompt
         * @param userPrompt userPrompt
         * @return result
         */
        @Override
        public Iterator<AssistantMessageChunk> stream(String systemPrompt, String userPrompt) {
            calls.incrementAndGet();
            prompts.add(List.of(systemPrompt, userPrompt));
            Iterator<AssistantMessageChunk> script = scripts.pollFirst();
            if (script == null) {
                throw new IllegalStateException("no script for call #" + calls.get());
            }
            return script;
        }

        void releaseAll() {
            stalls.forEach(CountDownLatch::countDown);
        }
    }
}
