/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * WikipediaSearchTool 限流纪律——钉住 real-LLM e2e 暴露的「429 重试风暴」。
 *
 * <p>现场：en.wikipedia.org 对检索端点返回 {@code 429 + retry-after: 21}
 * （{@code x-envoy-ratelimited: true}）。旧实现把 429 直接当终态交回模型，而
 * transport 文案又写着「retry the same query」→ agent 并发工具调用热重试，
 * 单格实测（按 {@code Tool result: } <b>事件</b>计数）：<b>341 次 transport error、
 * 32 次成功检索</b>（约 91% 失败）——报告仍照常产出。
 * 注：子串计数会把同一份日志报成「8483 次」，虚高约 25×（错误文本进消息历史后
 * 被每次 LLM 请求重打全表），故本仓一律按事件计数；详见生产类
 * {@link WikipediaSearchTool} 的「度量口径警告」。
 *
 * <p><b>实测得出的限流形态</b>：429 由<b>并发突发</b>触发；进入惩罚窗口后
 * {@code retry-after: 21} 期间连宽松间隔的请求也照拒（10 连打全 429、1.5s 间隔
 * 仍是 429），而窗口外的顺序请求即使 0 间隔也全通。故治本是<b>不发突发</b>
 * （串行闸），退避重试只是入窗后的恢复路径。
 *
 * <p>本类只测<b>闸类本身</b>与退避算术（确定性、不联网）。<b>生产装配是否真的用它</b>
 * 由 {@link WikipediaSearchToolWiringTest} 用本地 stub server 承担——那是「工具真的
 * 把检索端点送进闸」「429 真的会重试」这类接线承重的归属地（本类原先的盲区：
 * 把 {@code REQUEST_GATE.run(...)} 整个换成直连、或把 429 改回终态，本类全绿）。
 *
 * <p>承重（剥→RED，各条独立非恒真）：
 * <ul>
 *   <li>剥 {@link WikipediaSearchTool#backoffMillis} 的 Retry-After 解析 →
 *       {@code retryAfterIsHonoredInSeconds} RED（空白用例取 {@code " 7 "}，
 *       不与缺省 5s 重合，剥 {@code trim()} 亦必红）</li>
 *   <li>剥任一侧夹逼 → {@code backoffIsClampedBothEnds} RED（含<b>负溢出域</b>：
 *       {@code -9223372036854776} 回绕成 9.2e18ms ≈ 2.9 亿年）</li>
 *   <li>删 {@link WikipediaSearchTool.RequestGate} 构造的合法性校验 →
 *       {@code gateRejectsNonPositiveInterval} RED</li>
 *   <li>剥互斥 → {@code gateSerializesConcurrentCallers} RED（已加
 *       {@link CyclicBarrier} 保证线程同时起跑，否则冷启动错峰会让它侥幸绿）</li>
 *   <li>剥 {@code Thread.sleep(waitMs)} → {@code gateSpacesConsecutiveCallers} RED</li>
 * </ul>
 *
 * <p>诚实边界：曾有联网版 {@code concurrentBurstDoesNotStorm}（4 路并发检索断言无
 * transport error），mutation 实测<b>剥掉串行闸后它仍绿</b>——桶未耗尽的轻负载触发不了
 * 惩罚窗口，属「弱断言＝假承重」，已删除。{@code liveSearchSmoke} 是人工冒烟，
 * 显式标为非承重。
 *
 * @since 2026-09-19
 */
// 联网冒烟用例会推进 WikipediaSearchTool 的进程级静态计数器，与其它触碰进程级状态的测试共用同一把锁。
@ResourceLock("smartresearch.process-global-tool-registry")
class WikipediaSearchToolRateLimitTest {
    /** 联网用例的开关——默认关（Mac 侧需代理，GFW 环境会假红）。 */
    private static final String LIVE_FLAG = "WIKI_LIVE_TEST";

    /**
     * 真实 Retry-After（实测值 21s）必须被按秒解析——这是「等待」取代「失败」的核心。
     *
     * <p>空白用例刻意用 {@code " 7 "}（≠ 缺省 5s）：原先用 {@code " 5 "} 时，
     * 期望值与缺省值相同，剥掉 {@code .trim()} 也照样绿——是恒真断言。
     */
    @Test
    void retryAfterIsHonoredInSeconds() {
        assertThat(WikipediaSearchTool.backoffMillis("21"))
                .as("retry-after: 21 → 21000ms（实测 Wikipedia 现场值）")
                .isEqualTo(21_000L);
        assertThat(WikipediaSearchTool.backoffMillis(" 7 "))
                .as("两侧空白应可容忍（且不等于缺省 5s，剥 trim 必红）")
                .isEqualTo(7_000L);
    }

    /**
     * 无头/非法头走缺省退避，绝不抛异常——退避逻辑本身不能成为新的失败点。
     */
    @Test
    void missingOrInvalidRetryAfterFallsBackToDefault() {
        assertThat(WikipediaSearchTool.backoffMillis(null))
                .as("缺 Retry-After 头 → 缺省退避").isEqualTo(5_000L);
        assertThat(WikipediaSearchTool.backoffMillis("soon"))
                .as("非数字头 → 缺省退避而非 NumberFormatException")
                .isEqualTo(5_000L);
    }

    /**
     * 夹逼：超大 Retry-After 不得拖爆外层 LLM 调用超时；0 也要有下限（不空转）；
     * <b>两侧溢出域都必须被夹住</b>。
     *
     * <p>负数溢出这条是承重核心：{@code -9223372036854776 * 1000} 回绕成<b>正</b>的
     * 9.2e18ms，两侧 {@code Math.max/min} 都拦不住，会变成约 2.9 亿年的
     * {@code Thread.sleep} 且发生在闸内（持锁）——进程内后续检索全数永久阻塞。
     */
    @Test
    void backoffIsClampedBothEnds() {
        assertThat(WikipediaSearchTool.backoffMillis("9999"))
                .as("超大值夹到 30s 上限").isEqualTo(30_000L);
        assertThat(WikipediaSearchTool.backoffMillis("0"))
                .as("0 夹到 1s 下限（不空转）").isEqualTo(1_000L);
        assertThat(WikipediaSearchTool.backoffMillis("18446744073709552"))
                .as("正溢出域仍夹到 30s 上限（非回绕成 1s 下限）").isEqualTo(30_000L);
        assertThat(WikipediaSearchTool.backoffMillis("-5"))
                .as("小负值夹到 1s 下限").isEqualTo(1_000L);
        assertThat(WikipediaSearchTool.backoffMillis("-9223372036854776"))
                .as("负溢出域夹到 1s 下限（非回绕成 9.2e18ms≈2.9 亿年）").isEqualTo(1_000L);
        assertThat(WikipediaSearchTool.backoffMillis(String.valueOf(Long.MIN_VALUE)))
                .as("Long.MIN_VALUE 夹到下限").isEqualTo(1_000L);
        assertThat(WikipediaSearchTool.backoffMillis(String.valueOf(Long.MAX_VALUE)))
                .as("Long.MAX_VALUE 夹到上限").isEqualTo(30_000L);
    }

    /**
     * 非法 minIntervalMs 必须 fail-fast——静默接受 0/负值等于无声关掉限流。
     */
    @Test
    void gateRejectsNonPositiveInterval() {
        assertThatThrownBy(() -> new WikipediaSearchTool.RequestGate(0L))
                .as("0 会让限流无声失效").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WikipediaSearchTool.RequestGate(-1L))
                .as("负值同上").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WikipediaSearchTool.RequestGate(3_600_001L))
                .as("超界会在乘法处溢出，夹逼来不及").isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * 分药承重：429 的模型可见文案不得是热重试文案（旧文案「retry the same query」
     * 正是风暴的燃料）；非限流档保持原契约不变。
     */
    @Test
    void rateLimitedTextDoesNotInduceHotRetry() {
        String limited = WikipediaSearchTool.routeTransportError("{\"error\":\"http 429\"}")
                .orElseThrow();
        assertThat(limited)
                .as("429 档须劝「先做别的、稍后再试」而非立刻重试")
                .doesNotContain("do NOT shorten keywords")
                .contains("once later");
        assertThat(WikipediaSearchTool.routeTransportError("{\"error\":\"http 503\"}").orElseThrow())
                .as("非限流档文案保持原契约")
                .contains("do NOT shorten keywords");
        assertThat(WikipediaSearchTool.routeTransportError("[\"GDP\",[\"Economy\"]]"))
                .as("正常响应不判为 transport error").isEmpty();
    }

    /**
     * 串行承重：并发调用者不得同时在闸内（区间不重叠）——这是「不发突发」的直接断言。
     *
     * @throws Exception 线程池／future 异常
     */
    @Test
    void gateSerializesConcurrentCallers() throws Exception {
        List<long[]> intervals = runConcurrently(4, 30L, 60L);

        for (int i = 0; i < intervals.size(); i++) {
            for (int j = 0; j < intervals.size(); j++) {
                if (i == j) {
                    continue;
                }
                long[] a = intervals.get(i);
                long[] b = intervals.get(j);
                assertThat(a[1] <= b[0] || b[1] <= a[0])
                        .as("调用者 %d[%d,%d] 与 %d[%d,%d] 的执行区间重叠——串行闸失效",
                                i, a[0], a[1], j, b[0], b[1])
                        .isTrue();
            }
        }
    }

    /**
     * 限频承重：相邻两次「进入」的间隔不小于 minIntervalMs——这是「不连打」的直接断言。
     *
     * <p>容差取 10ms（原为 20ms）：实测该间隔下界由 {@code hold + floor(minInterval)}
     * 钉住（负载只会把它推大，不会缩小），抖动 ≤1ms，故 20ms 容差没有防抖价值，
     * 却让「把间隔削掉 20ms」这种侵蚀完全隐形（实测削 20ms→绿、削 25ms→红）。
     * minInterval 取 400ms 使 10ms 占比仅 2.5%，既锐利又不 flaky。
     *
     * @throws Exception 线程池／future 异常
     */
    @Test
    void gateSpacesConsecutiveCallers() throws Exception {
        long minIntervalMs = 400L;
        long toleranceMs = 10L;
        List<long[]> intervals = runConcurrently(4, 5L, minIntervalMs);
        List<Long> starts = new ArrayList<>();
        for (long[] interval : intervals) {
            starts.add(interval[0]);
        }
        Collections.sort(starts);

        for (int i = 1; i < starts.size(); i++) {
            long gapMs = (starts.get(i) - starts.get(i - 1)) / 1_000_000L;
            assertThat(gapMs)
                    .as("第 %d 次进入距上次仅 %dms，低于 minInterval=%dms(容差%dms)——限频闸失效",
                            i, gapMs, minIntervalMs, toleranceMs)
                    .isGreaterThanOrEqualTo(minIntervalMs - toleranceMs);
        }
    }

    /**
     * 联网冒烟：单次检索应拿到真实摘要（不依赖桶状态，仅证通路）。
     *
     * <p>需 {@code WIKI_LIVE_TEST=1} 显式开启（Mac 侧 GFW 环境会假红；aws-claw
     * 上直连可用）。<b>非承重</b>——只作人工冒烟，见类级「诚实边界」。
     */
    @Test
    void liveSearchSmoke() {
        Assumptions.assumeTrue("1".equals(System.getenv(LIVE_FLAG)),
                "需 " + LIVE_FLAG + "=1 开启联网用例（GFW 环境会假红）");

        Object outcome = new WikipediaSearchTool().invoke(Map.of("query", "renewable energy"), Map.of());
        String text = String.valueOf(outcome);
        assertThat(text)
                .as("单次检索应拿到摘要而非 transport error").contains("Summary:");
        assertThat(text).doesNotContain("transport error");
    }

    /**
     * 在 {@code threads} 个线程上并发跑同一闸，记录每次「进入/退出」的单调时刻
     * （纳秒）。
     *
     * <p>用 {@link CyclicBarrier} 让所有工作线程<b>同时</b>发起：否则线程冷启动的
     * 错峰（可达数十 ms）会让「剥掉互斥」这种 mutation 在 60ms 持有时长内侥幸不重叠，
     * 于是一个守恒的断言在删掉守恒本身之后仍然绿——承重测试反而失效。
     *
     * @param threads 并发线程数
     * @param holdMs 闸内持有时长（放大重叠窗口，便于判定）
     * @param minIntervalMs 闸的最小间隔
     * @return 每次调用的 [进入时刻, 退出时刻]
     * @throws Exception 线程池／future 异常
     */
    private static List<long[]> runConcurrently(int threads, long holdMs, long minIntervalMs)
            throws Exception {
        WikipediaSearchTool.RequestGate gate = new WikipediaSearchTool.RequestGate(minIntervalMs);
        List<long[]> intervals = Collections.synchronizedList(new ArrayList<>());
        CyclicBarrier startTogether = new CyclicBarrier(threads);
        ExecutorService pool = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Callable<Void> task = () -> {
                    startTogether.await(30, TimeUnit.SECONDS);
                    return gate.run(() -> {
                        long startNs = System.nanoTime();
                        Thread.sleep(holdMs);
                        intervals.add(new long[] {startNs, System.nanoTime()});
                        return null;
                    });
                };
                futures.add(pool.submit(task));
            }
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        // 注：这条 hasSize 是守卫（任务抛异常时上面 future.get 先抛），非独立承重。
        assertThat(intervals).as("所有并发调用者都应完成").hasSize(threads);
        return intervals;
    }
}