/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * WikipediaSearchTool <b>生产接线</b>承重测试——用本地 stub server 在无网络下钉住
 * 「检索端点真的过闸」「429 真的退避重试」「在途请求数恒为 1」。
 *
 * <p><b>为什么必须另开一类</b>：{@link WikipediaSearchToolRateLimitTest} 测的是
 * 闸<b>类</b>与退避算术，它自建 {@code RequestGate} 实例，因此对生产接线是盲的。
 * 实测（mutation）：把 {@code REQUEST_GATE.run(...)} 整个换成直连、把闸间隔从
 * 1200 改成 1、把 429 改回终态、把退避睡眠改成 {@code sleep(0)}——四者在原测试集下
 * <b>全部保持绿</b>。而其中「429 回终态」正是修复前「341 次 transport error」（事件口径）
 * 那次失败形态的原样回归。故本类把断言直接压在生产 {@code invoke} 路径上。
 *
 * <p>手段：{@code com.sun.net.httpserver}（JDK 自带）启在 127.0.0.1 随机端口，
 * 通过包私有构造注入端点基底；stub 记录每个请求的 [进入, 退出] 单调时刻，
 * 于是「是否并发」与「间隔多少」都可直接判定，不依赖外网与真实桶状态。
 *
 * <p><b>另外两条遥测语义锁</b>（成功计数是下游 e2e「检索真落地」的唯一消费者）：
 * 429→重试→成功须<b>恰好计 1</b>（计数塞进尝试循环 → 红）；摘要恒 429 须<b>计 0</b>
 * （计数挪到「拿到标题就 +1」→ 红）。没有这两条，成功路径的两个用例对
 * 「计数语义被放宽到失败路径」是全盲的。
 *
 * @since 2026-09-20
 */
// 本类读写 WikipediaSearchTool 的进程级静态计数器（与真 LLM e2e 按增量断言的是同一组），
// 与触碰进程级工具表的测试共用同一把 @ResourceLock——JUnit 开并行时仍串行。
@ResourceLock("smartresearch.process-global-tool-registry")
class WikipediaSearchToolWiringTest {
    /** 生产闸的最小间隔（{@code REQUEST_GATE = new RequestGate(1200L)}）。 */
    private static final long GATE_INTERVAL_MS = 1200L;

    /** stub 内的人为持有时长——放大重叠窗口，让「没串行」无处可藏。 */
    private static final long STUB_HOLD_MS = 25L;

    private HttpServer server;

    private ThreadPoolExecutor stubExecutor;

    private String searchBase;

    private String summaryBase;

    /** 每个请求的 [进入, 退出] 纳秒时刻 + 是否检索端点。 */
    private final List<Request> requests = Collections.synchronizedList(new ArrayList<>());

    /** 检索端点前 N 次返回 429（N = 该计数值），其后返回 200。 */
    private final AtomicInteger search429Budget = new AtomicInteger();

    /** 摘要端点前 N 次返回 429（同上）——用于钉「摘要失败不得计成功」。 */
    private final AtomicInteger summary429Budget = new AtomicInteger();

    /** stub 在 429 上回的 retry-after（秒）。 */
    private volatile int retryAfterSeconds = 2;

    /**
     * 非 null 时，**摘要端点**的 200 响应体改用此值（模拟「200 但载荷无内容」：
     * 中间盒截断 / 只回了 title 没有 extract）。默认 null = 用正常摘要载荷。
     */
    private volatile String summaryBodyOverride;

    /**
     * 非 null 时，检索端点的 200 响应体改用此值（模拟「200 但不是 opensearch 载荷」：
     * 代理劫持页 / 空体 / 截断）。默认 null = 用正常的 opensearch 载荷。
     */
    private volatile String searchBodyOverride;

    /**
     * 一次 stub 请求的记录。
     *
     * @param enterNs 进入时刻（纳秒）
     * @param exitNs 退出时刻（纳秒）
     * @param search 是否检索端点（否则为摘要端点）
     */
    private record Request(long enterNs, long exitNs, boolean search) {
    }

    /**
     * 失败路径的 sources 契约：<b>声明为空、不编造、不缺键</b>。缺键会让归档 rail 走文本回退并落
     * {@code [srpin] scrape}——把本工具自己的失败误记成「有工具未履约」；编造（例如按 query 拼一个条目 URL）
     * 会让门放行一条从未检索到的来源。把某条失败分支改成 {@code List.of(articleUrl(query))} → 这里红。
     *
     * @param outcome invoke 的返回值
     */
    private static void assertNoSourcesDeclared(final Object outcome) {
        assertThat(outcome).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) outcome).get(WikipediaSearchTool.SOURCES_KEY))
                .as("失败路径 sources 必须是空列表（键在、值空）")
                .isEqualTo(List.of());
    }

    @BeforeEach
    void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubExecutor = new ThreadPoolExecutor(8, 8, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        server.setExecutor(stubExecutor);
        server.createContext("/w/api.php", exchange -> respond(exchange, opensearch()));
        server.createContext("/api/rest_v1/page/summary/", exchange -> respond(exchange, summaryJson()));
        server.start();
        int port = server.getAddress().getPort();
        searchBase = "http://127.0.0.1:" + port + "/w/api.php?action=opensearch";
        summaryBase = "http://127.0.0.1:" + port + "/api/rest_v1/page/summary/";
    }

    @AfterEach
    void stopStub() {
        if (server != null) {
            server.stop(0);
        }
        if (stubExecutor != null) {
            stubExecutor.shutdownNow();
        }
    }

    /**
     * stub 处理：记录区间 → 按脚本作答 → 响应发出前记录区间。
     *
     * @param exchange 请求
     * @param body 正常响应体
     * @throws IOException 写响应失败
     */
    private void respond(HttpExchange exchange, String body) throws IOException {
        long enterNs = System.nanoTime();
        try {
            boolean isSearch = exchange.getRequestURI().getPath().startsWith("/w/api.php");
            AtomicInteger budget = isSearch ? search429Budget : summary429Budget;
            boolean rateLimited = budget.getAndUpdate(n -> Math.max(0, n - 1)) > 0;
            Thread.sleep(STUB_HOLD_MS);
            long exitNs = System.nanoTime();
            requests.add(new Request(enterNs, exitNs, isSearch));
            String effective = body;
            if (!rateLimited && isSearch && searchBodyOverride != null) {
                effective = searchBodyOverride;
            }
            if (!rateLimited && !isSearch && summaryBodyOverride != null) {
                effective = summaryBodyOverride;
            }
            byte[] payload = (rateLimited ? "{\"error\":\"429\"}" : effective)
                    .getBytes(StandardCharsets.UTF_8);
            if (rateLimited) {
                exchange.getResponseHeaders().add("retry-after", String.valueOf(retryAfterSeconds));
                exchange.sendResponseHeaders(429, payload.length);
            } else {
                exchange.getResponseHeaders().add("content-type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
            }
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        } catch (InterruptedException e) {
            throw new IOException("stub interrupted", e);
        } finally {
            exchange.close();
        }
    }

    /**
     * opensearch 响应形态（[query, [titles], [descs], [urls]]——与真实端点同形）。
     *
     * @return JSON 文本
     */
    private static String opensearch() {
        return "[\"renewable energy\",[\"Renewable energy\"],[\"\"],"
                + "[\"https://en.wikipedia.org/wiki/Renewable_energy\"]]";
    }

    /**
     * summary 响应形态（含 extract，供 {@code extractSummary} 解析出 "Summary:"）。
     *
     * @return JSON 文本
     */
    private static String summaryJson() {
        return "{\"type\":\"standard\",\"title\":\"Renewable energy\","
                + "\"description\":\"Energy from renewable resources\","
                + "\"extract\":\"Renewable energy is energy from renewable natural resources.\"}";
    }

    /**
     * 接线承重①：检索端点必须过闸——多路并发下 stub 看到的<b>任意两个请求区间不得重叠</b>。
     *
     * <p>这条断言同时钉住两件事：闸<b>被使用</b>（把 {@code REQUEST_GATE.run} 换成直连
     * 必红）；闸覆盖<b>两类端点</b>（类级「在途请求数恒为 1」——若只有检索过闸，
     * 摘要请求会与下一次检索并发出现在 stub 记录里）。
     *
     * @throws Exception 线程池/future 异常
     */
    @Test
    void concurrentSearchesDoNotOverlap() throws Exception {
        WikipediaSearchTool tool = new WikipediaSearchTool(searchBase, summaryBase);
        int callers = 2;
        CyclicBarrier together = new CyclicBarrier(callers);
        ExecutorService pool = new ThreadPoolExecutor(callers, callers, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                Callable<Object> task = () -> {
                    together.await(30, TimeUnit.SECONDS);
                    return tool.invoke(Map.of("query", "renewable energy"), Map.of());
                };
                futures.add(pool.submit(task));
            }
            for (Future<Object> future : futures) {
                assertThat(String.valueOf(future.get(60, TimeUnit.SECONDS)))
                        .as("并发调用都应拿到摘要").contains("Summary:");
            }
        } finally {
            pool.shutdownNow();
        }

        List<Request> observed = new ArrayList<>(this.requests);
        assertThat(observed)
                .as("2 次检索 + 2 次摘要：都应到达 stub").hasSize(callers * 2);
        for (int i = 0; i < observed.size(); i++) {
            for (int j = i + 1; j < observed.size(); j++) {
                Request a = observed.get(i);
                Request b = observed.get(j);
                assertThat(a.exitNs() <= b.enterNs() || b.exitNs() <= a.enterNs())
                        .as("stub 请求区间重叠 [%d,%d]×[%d,%d]——串行闸未生效或未覆盖该端点",
                                a.enterNs(), a.exitNs(), b.enterNs(), b.exitNs())
                        .isTrue();
            }
        }

        // 间隔断言：钉住闸的<b>最小间隔真的被应用</b>——只断言「不重叠」查不出
        // 把 REQUEST_GATE(1200) 改成 REQUEST_GATE(1)（仍然串行，但退化成连打，
        // 正是 429 惩罚窗口的触发条件）。
        List<Long> starts = new ArrayList<>();
        for (Request request : observed) {
            starts.add(request.enterNs());
        }
        Collections.sort(starts);
        for (int i = 1; i < starts.size(); i++) {
            long gapMs = (starts.get(i) - starts.get(i - 1)) / 1_000_000L;
            assertThat(gapMs)
                    .as("第 %d 次请求距上次仅 %dms，低于闸间隔 %dms——闸的间隔配置失效（退化成连打）",
                            i, gapMs, GATE_INTERVAL_MS)
                    // 容差与 RateLimitTest 的防抖哲学同款：本地 stub 抖动 ms 级，宽容差
                    // 只会让「把 1200 削到 1000」这类侵蚀隐形（300ms 容差放过 25% 侵蚀）
                    .isGreaterThanOrEqualTo(GATE_INTERVAL_MS - 50L);
        }
    }

    /**
     * 接线承重②：429 必须被退避重试，且退避<b>真的按 Retry-After 睡够</b>。
     *
     * <p>判别器是<b>两次检索请求到达 stub 的间隔</b>，而非整段耗时——整段耗时会被
     * 闸自身的最小间隔（1200ms/次）淹没：实测把退避改成 {@code sleep(0)} 后整段耗时
     * 断言仍绿。取 retry-after = 2s（2000ms）落在闸间隔(1200)与缺省退避(5000)之间，
     * 于是三侧可分：正确 ≈2.0s；{@code sleep(0)} ≈0s；丢了 Retry-After 解析 ≈5.0s。
     *
     * <p>故三条独立 mutation 各自必红：429 改回终态（断言 Summary 红）；退避改
     * {@code sleep(0)}（间隔下界红）；删 Retry-After 解析（间隔上界红）。
     *
     * @throws Exception 中断
     */
    @Test
    void rateLimitedSearchIsRetriedAfterHonoringRetryAfter() throws Exception {
        search429Budget.set(1);
        retryAfterSeconds = 2;
        long limitedBefore = WikipediaSearchTool.rateLimitedResponses();
        long searchesBefore = WikipediaSearchTool.successfulSearches();
        WikipediaSearchTool tool = new WikipediaSearchTool(searchBase, summaryBase);

        Object outcome = tool.invoke(Map.of("query", "renewable energy"), Map.of());

        assertThat(String.valueOf(outcome))
                .as("429 后重试应成功——429 是「等一下」不是「失败」")
                .contains("Summary:");
        assertThat(WikipediaSearchTool.rateLimitedResponses() - limitedBefore)
                .as("遥测应记录到 1 次 429").isEqualTo(1L);
        // 成功计数在<b>重试路径</b>上必须恰好推进 1（而不是每次尝试各 +1）。
        // 这条是 e2e「检索真落地」断言的语义锁：计数的唯一消费者是 e2e 的
        // successfulSearches() 增量 ≥1，若计数被放到重试循环里「每次尝试都加」，
        // 429 风暴下计数照样涨 → e2e 报「检索真落地」而实际全灭。
        assertThat(WikipediaSearchTool.successfulSearches() - searchesBefore)
                .as("429→重试→成功 应恰好计 1 次成功（计数在尝试循环里 → 这里红）")
                .isEqualTo(1L);

        List<Long> searchStarts = new ArrayList<>();
        for (Request request : new ArrayList<>(requests)) {
            if (request.search()) {
                searchStarts.add(request.enterNs());
            }
        }
        Collections.sort(searchStarts);
        assertThat(searchStarts).as("应观测到 2 次检索（首次 429 + 重试）").hasSize(2);
        long gapMs = (searchStarts.get(1) - searchStarts.get(0)) / 1_000_000L;
        assertThat(gapMs)
                .as("两次检索间隔 %dms 低于 retry-after(2000ms)——退避没真睡（被改成 sleep(0)?）",
                        gapMs)
                .isGreaterThanOrEqualTo(1_800L);
        assertThat(gapMs)
                .as("两次检索间隔 %dms 远超 retry-after(2000ms)——Retry-After 解析失效"
                        + "（回落缺省 5000ms）", gapMs)
                .isLessThan(3_500L);
    }

    /**
     * 接线承重⑤：<b>网络级失败也必须计入</b> {@link WikipediaSearchTool#transportErrors()}。
     *
     * <p>为什么单列一条（此前的假承重）：初版只在两个
     * {@code routeTransportError} 早返回处计数，而 {@code invoke} 的
     * {@code catch (Exception)} 分支（连接被拒 / TLS 失败 / 超时 → "search failed: …"）
     * <b>同样把失败文本交付给模型</b>，却不计数。于是「每次检索都抛异常」这一路
     * ——检索全灭、报告凭记忆产出——下游 e2e 的 {@code transportErrors() == 0}
     * 仍然绿。本用例把端点指向一个**必然拒绝连接**的端口来钉死这条路径。
     *
     * @throws Exception 中断
     */
    @Test
    void networkFailureIsCountedAsDeliveredFailure() throws Exception {
        long errorsBefore = WikipediaSearchTool.transportErrors();
        long okBefore = WikipediaSearchTool.successfulSearches();
        // 端口 1 上不会有监听者 → httpGet 抛 ConnectException（网络层，非 429）
        WikipediaSearchTool broken =
                new WikipediaSearchTool("http://127.0.0.1:1/w/api.php?action=opensearch",
                        "http://127.0.0.1:1/api/rest_v1/page/summary/");

        Object outcome = broken.invoke(Map.of("query", "renewable energy"), Map.of());

        assertThat(String.valueOf(outcome))
                .as("网络层失败应交付「search failed」文本给模型（而非静默空结果）")
                .contains("search failed");
        assertNoSourcesDeclared(outcome);
        assertThat(WikipediaSearchTool.transportErrors() - errorsBefore)
                .as("网络级失败**必须**计入交付失败数（只数 429 早返回 → 这里读到 0）")
                .isEqualTo(1L);
        assertThat(WikipediaSearchTool.successfulSearches() - okBefore)
                .as("网络失败不得计成功").isZero();
    }

    /**
     * 接线承重③：遥测计数必须随真实检索推进——这是下游 e2e 断言
     * 「检索真落地」的唯一依据（只断言「报告非空」查不出检索全灭）。
     *
     * @throws Exception 中断
     */
    @Test
    void successfulSearchesCounterTracksRealRetrievals() throws Exception {
        long before = WikipediaSearchTool.successfulSearches();
        WikipediaSearchTool tool = new WikipediaSearchTool(searchBase, summaryBase);

        Object outcome = tool.invoke(Map.of("query", "renewable energy"), Map.of());
        assertThat(WikipediaSearchTool.successfulSearches() - before)
                .as("成功取回摘要应 +1").isEqualTo(1L);
        // sources 契约：成功交付必须同时声明规范来源 URL（结构化，不靠文本）；
        // 文本里也带 Source 行（文本是结构化的投影）。删掉 SOURCES_KEY 或 articleUrl → 这里红。
        assertThat(outcome).isInstanceOf(Map.class);
        Object sources = ((Map<?, ?>) outcome).get(WikipediaSearchTool.SOURCES_KEY);
        assertThat(sources).as("结果 Map 携带结构化 sources")
                .isEqualTo(List.of("https://en.wikipedia.org/wiki/Renewable_energy"));
        assertThat(String.valueOf(((Map<?, ?>) outcome).get("result")))
                .as("模型面文本含 Source 行（结构化的投影）")
                .contains("Source: https://en.wikipedia.org/wiki/Renewable_energy");

        Object missing = tool.invoke(Map.of("query", ""), Map.of());
        assertThat(String.valueOf(missing)).as("空 query 不该计成功").contains("query is required");
        assertNoSourcesDeclared(missing);
        assertThat(WikipediaSearchTool.successfulSearches() - before)
                .as("空 query 未发生检索，计数不得推进").isEqualTo(1L);
    }

    /**
     * 接线承重④：<b>失败路径不得计成功</b>——检索端点 200 而摘要端点恒 429 时，
     * 成功计数必须原地不动、终态 transport 错误计数恰好 +1，
     * 且交付给模型的文本里不得出现 {@code Summary:}。
     *
     * <p>为什么单列一条：成功计数是 e2e「检索真落地」断言的消费者之一，
     * 而成功路径的两个用例都走 happy path——把计数挪到「拿到标题就 +1」
     * （即 opensearch 成功即算成功）时，那两例仍全绿，于是「摘要从未取回」
     * 的一轮会被 e2e 判成「检索真落地」（检索全灭那类失败重新变假绿）。
     *
     * <p>本条同时钉住 {@link WikipediaSearchTool#transportErrors()} 的语义：
     * 摘要恒 429 ⇒ 重试 {@code MAX_ATTEMPTS}(3) 次后放弃，但只<b>交付</b> 1 条错误文本，
     * 故计数必须是 1 而非 3（把 increment 挪进尝试循环 → 这里读到 3 → 红）。
     *
     * @throws Exception 中断
     */
    @Test
    void summaryFailureDoesNotCountAsSuccessfulRetrieval() throws Exception {
        summary429Budget.set(Integer.MAX_VALUE);
        retryAfterSeconds = 2;
        long before = WikipediaSearchTool.successfulSearches();
        long errorsBefore = WikipediaSearchTool.transportErrors();
        WikipediaSearchTool tool = new WikipediaSearchTool(searchBase, summaryBase);

        Object outcome = tool.invoke(Map.of("query", "renewable energy"), Map.of());

        assertThat(String.valueOf(outcome))
                .as("摘要始终 429，交付文本里不得出现摘要")
                .doesNotContain("Summary:");
        assertNoSourcesDeclared(outcome);
        assertThat(WikipediaSearchTool.successfulSearches() - before)
                .as("摘要从未取回，成功计数不得推进（计数挪到拿到标题处 → 这里红）")
                .isZero();
        // 终态 transport 错误：**每次交付** +1，而非每次尝试 +1。
        assertThat(WikipediaSearchTool.transportErrors() - errorsBefore)
                .as("重试 3 次后只交付 1 条终态错误（计数塞进尝试循环 → 这里读到 3）")
                .isEqualTo(1L);
    }

    /**
     * 接线承重⑥：**检索端点的终态早返回**（自增点 ①）必须计入交付失败。
     *
     * <p>为什么单列：四个自增点里 ① 与 ③ 此前**零测试覆盖**——
     * 删掉任一行，全部 13 个用例照样绿；而生产类 javadoc 却宣称「计数点在全部四条路径……
     * 该语义由 WiringTest 锁定」。**声称被锁住而实际没锁 = 假承重**，本用例补上 ①。
     *
     * @throws Exception 中断
     */
    @Test
    void exhaustedSearchEndpointIsCountedAsDeliveredFailure() throws Exception {
        search429Budget.set(Integer.MAX_VALUE);   // 检索端点恒 429 → 3 次尝试后耗尽
        retryAfterSeconds = 1;                    // 缩短退避，用例别跑太久
        long errorsBefore = WikipediaSearchTool.transportErrors();
        WikipediaSearchTool tool = new WikipediaSearchTool(searchBase, summaryBase);

        Object outcome = tool.invoke(Map.of("query", "renewable energy"), Map.of());

        assertThat(String.valueOf(outcome))
                .as("检索端点耗尽，不得交付摘要").doesNotContain("Summary:");
        assertNoSourcesDeclared(outcome);
        assertThat(WikipediaSearchTool.transportErrors() - errorsBefore)
                .as("检索端点终态早返回（自增点 ①）必须计入交付失败（删掉该自增 → 这里读到 0）")
                .isEqualTo(1L);
    }

    /**
     * 接线承重⑦：**InterruptedException 分支**（自增点 ③）必须计入交付失败。
     *
     * <p>触发方式：让检索端点恒 429 且 retry-after=30s（退避落在闸内的睡眠里），
     * 在工作线程睡着时对其 {@code Future} 调用 {@code cancel(true)} 中断它 →
     * {@code Thread.sleep} 抛 {@code InterruptedException} → 穿透到 {@code invoke}
     * 的 catch 分支 → 交付 "search interrupted" 并计数。
     *
     * @throws Exception 线程池/中断
     */
    @Test
    void interruptedRetrievalIsCountedAndDelivered() throws Exception {
        search429Budget.set(Integer.MAX_VALUE);
        retryAfterSeconds = 30;                   // 退避 30s → 有充裕窗口在 sleep 里被中断
        long errorsBefore = WikipediaSearchTool.transportErrors();
        WikipediaSearchTool tool = new WikipediaSearchTool(searchBase, summaryBase);
        AtomicReference<Object> out = new AtomicReference<>();
        ThreadPoolExecutor worker =
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        try {
            Future<?> probe = worker.submit(
                    () -> out.set(tool.invoke(Map.of("query", "renewable energy"), Map.of())));
            Thread.sleep(1_000);                      // 让它进入闸内退避睡眠
            probe.cancel(true);                       // 取消并中断正在执行的任务（等价于中断工作线程）
            worker.shutdown();
            boolean finished = worker.awaitTermination(30, TimeUnit.SECONDS);
            assertThat(finished).as("中断后应尽快返回（未被吞掉）").isTrue();
        } finally {
            worker.shutdownNow();
        }

        assertThat(String.valueOf(out.get()))
                .as("中断应交付「search interrupted」").contains("search interrupted");
        assertNoSourcesDeclared(out.get());
        assertThat(WikipediaSearchTool.transportErrors() - errorsBefore)
                .as("InterruptedException 分支（自增点 ③）必须计入（删掉该自增 → 这里读到 0）")
                .isEqualTo(1L);
    }

    /**
     * 入参口径与文件四件套一致：query 非 String（null/数字）→ 按缺失报错，
     * 不得 String.valueOf 物化成字面 {@code "null"} 真去检索（白烧一次限流闸配额）。
     */
    @Test
    void nonStringQueryIsRejectedNotStringified() {
        WikipediaSearchTool tool = new WikipediaSearchTool(
                "http://127.0.0.1:1/w/api.php?action=opensearch",
                "http://127.0.0.1:1/api/rest_v1/page/summary/");
        java.util.Map<String, Object> withNull = new java.util.HashMap<>();
        withNull.put("query", null);
        assertThat(String.valueOf(tool.invoke(withNull, java.util.Map.of())))
                .contains("query is required");
        assertThat(String.valueOf(tool.invoke(
                java.util.Map.of("query", 123), java.util.Map.of())))
                .as("数字也不得被静默字符串化成 \"123\"")
                .contains("query is required");
    }

    /**
     * 接线承重⑧：**「200 但载荷不是 opensearch」不得冒充「无此条目」**。
     *
     * <p>为什么单列：{@code extractFirstTitle} 把
     * 「结构畸形」与「合法零结果」压成同一个 empty，调用方于是给<b>全部</b>情形都回
     * 「No Wikipedia articles found …（try shorter keywords）」——对代理劫持页/空体/截断而言，
     * 这是<b>与 429 风暴那条「retry the same query」同款的误导性建议</b>，且两个计数器都不动。
     *
     * <p>本条同时钉住「单列计数」的语义：它<b>不得</b>混进 {@code transportErrors()}
     * （否则会改变既有判据「== 0」的语义、把一种此前不可见的情形变成 run 失败）。
     *
     * @throws Exception 中断
     */
    @Test
    void unparseable200IsNotReportedAsNoResults() throws Exception {
        searchBodyOverride = "<html><body>proxy interstitial</body></html>";   // 200 但非 opensearch
        long before = WikipediaSearchTool.unparseableResponses();
        long errBefore = WikipediaSearchTool.transportErrors();
        WikipediaSearchTool tool = new WikipediaSearchTool(searchBase, summaryBase);

        Object outcome = tool.invoke(Map.of("query", "renewable energy"), Map.of());

        assertThat(String.valueOf(outcome))
                .as("结构畸形必须说「载荷不是 opensearch」，而**不得**劝「换个短关键词」"
                        + "（对中间盒故障给换关键词的建议 = 同款误导）")
                .doesNotContain("try shorter keywords")
                .contains("not an opensearch payload");
        assertNoSourcesDeclared(outcome);
        assertThat(WikipediaSearchTool.unparseableResponses() - before)
                .as("该情形必须计入 unparseable（删掉自增 → 这里读到 0）").isEqualTo(1L);
        assertThat(WikipediaSearchTool.transportErrors() - errBefore)
                .as("单列计数：不得混入 transportErrors（会改变既有判据语义）").isZero();
    }

    /**
     * 接线承重⑧b：**前缀保持型截断**（opensearch 前缀形状在、titles 首元素字符串未闭合）
     * 不得冒充「合法零结果」——此前 isOpensearchPayload 只验前缀，截断载荷走到
     * 「No Wikipedia articles found（try shorter keywords）」分支且两个计数器都不动。
     *
     * @throws Exception 中断
     */
    @Test
    void truncatedOpensearchPrefixIsNotZeroResult() throws Exception {
        searchBodyOverride = "[\"GDP\",[\"Eco";   // 断在标题串中途：前缀形状完整、titles 未闭合
        long before = WikipediaSearchTool.unparseableResponses();
        WikipediaSearchTool tool = new WikipediaSearchTool(searchBase, summaryBase);

        Object outcome = tool.invoke(Map.of("query", "GDP"), Map.of());

        assertThat(String.valueOf(outcome))
                .as("截断载荷必须按中间盒故障报「truncated」，不得劝「换个短关键词」")
                .doesNotContain("try shorter keywords")
                .contains("truncated opensearch payload");
        assertNoSourcesDeclared(outcome);
        assertThat(WikipediaSearchTool.unparseableResponses() - before)
                .as("截断必须计入 unparseable（此前两计数器都不动——对遥测不可见）").isEqualTo(1L);
    }

    /**
     * 接线承重⑧b2：**合法零结果**（闭合空 titles 数组——真端点无此条目的形态）的
     * 正路径对照组：交付「无此条目」而非 truncated/unparseable，且两个故障计数器
     * 增量均为 0。缺这条对照组时，把 zeroResultIsWellFormed 恒返 false（把一切零结果
     * 当截断）全套件照绿——判别器只锁了单侧。
     *
     * @throws Exception 中断
     */
    @Test
    void wellFormedEmptyTitlesIsDeliveredAsLegitZeroResult() throws Exception {
        searchBodyOverride = "[\"renewable energy\",[],[],[]]";
        long unpBefore = WikipediaSearchTool.unparseableResponses();
        long errBefore = WikipediaSearchTool.transportErrors();
        WikipediaSearchTool tool = new WikipediaSearchTool(searchBase, summaryBase);

        Object outcome = tool.invoke(Map.of("query", "renewable energy"), Map.of());

        assertThat(String.valueOf(outcome))
                .as("闭合空 titles 是合法零结果——必须如实告知无条目（可给换短关键词建议）")
                .contains("No Wikipedia articles found");
        assertNoSourcesDeclared(outcome);
        assertThat(WikipediaSearchTool.unparseableResponses() - unpBefore)
                .as("合法零结果不得计入 unparseable（恒 false 的二分器会把它当截断）").isZero();
        assertThat(WikipediaSearchTool.transportErrors() - errBefore).isZero();
    }

    /**
     * 接线承重⑧c：**查询回显含转义引号**（C-012 真实形态）必须照常解析出标题并计一次
     * 成功检索——旧正则年代这形态被假报为无结果；转义感知解码（JsonStringScan）修复后
     * 此前无任何含 {@code \"} 的接线载荷锁住它。
     *
     * @throws Exception 中断
     */
    @Test
    void escapedQuotesInEchoStillYieldTitleAndSuccessCount() throws Exception {
        searchBodyOverride = "[\"5\\\" floppy\",[\"5\\\" floppy disk\"],[\"\"],"
                + "[\"https://en.wikipedia.org/wiki/Floppy_disk\"]]";
        long okBefore = WikipediaSearchTool.successfulSearches();
        WikipediaSearchTool tool = new WikipediaSearchTool(searchBase, summaryBase);

        Object outcome = tool.invoke(Map.of("query", "5\" floppy"), Map.of());

        assertThat(String.valueOf(outcome))
                .as("转义引号回显下标题应照常解析并取得摘要")
                .contains("Summary:");
        assertThat(WikipediaSearchTool.successfulSearches() - okBefore)
                .as("转义感知解码退化（退回见引号即闭）→ 此处读到 0").isEqualTo(1L);
    }

    /**
     * 接线承重⑨：**第二步（摘要端点）也要形状守卫**——「200 但载荷无内容」不得被
     * 交付成看似正常的裸标题，也不得计成一次成功检索。
     *
     * <p>为什么单列：`isOpensearchPayload` 第一次只补了**第一步**，
     * 第二步没有对应守卫 —— 那就是「半成品防线」。缺守卫时 `extractSummary` 会交付
     * 只有 `Title: X` 的裸标题（无 Summary/Type），而 `SEARCHES_OK` 已经自增，
     * 于是 **e2e 的「成功检索 ≥1」会被这种载荷满足**，而模型其实一个摘要都没拿到。
     *
     * @throws Exception 中断
     */
    @Test
    void contentlessSummaryIsNotCountedAsSuccessfulRetrieval() throws Exception {
        // 200 + 合法 JSON，但 extract/description 都没有（模拟中间盒只回了骨架）
        summaryBodyOverride = "{\"type\":\"standard\",\"title\":\"Renewable energy\"}";
        long okBefore = WikipediaSearchTool.successfulSearches();
        long unpBefore = WikipediaSearchTool.unparseableResponses();
        WikipediaSearchTool tool = new WikipediaSearchTool(searchBase, summaryBase);

        Object outcome = tool.invoke(Map.of("query", "renewable energy"), Map.of());

        assertThat(String.valueOf(outcome))
                .as("无内容的 200 不得被交付成看似正常的裸标题（也不得给「换关键词」建议）")
                .doesNotContain("Summary:")
                .contains("summary payload has no content");
        assertNoSourcesDeclared(outcome);
        assertThat(WikipediaSearchTool.successfulSearches() - okBefore)
                .as("内容判定之前就自增 → 这里读到 1（半成品防线）")
                .isZero();
        assertThat(WikipediaSearchTool.unparseableResponses() - unpBefore)
                .as("该情形应计入 unparseable（删掉守卫 → 这里读到 0）").isEqualTo(1L);
    }

    /**
     * 接线承重⑩：**空串** {@code extract} 也算「无内容」（必须失败侧）。
     *
     * <p>为什么单列：`hasSummaryContent` 原先只判 {@code != null}，
     * 于是 {@code "extract":""} **通过**守卫、{@code SEARCHES_OK} 照样 +1，而
     * `extractSummary` 交付的是**空的 `Summary:` 行**（短标题时更字面写着
     * {@code No summary available for: X}）——判据名（「有内容的摘要」）与事实相反。
     * **这不是理论边界**：真端点 {@code /page/summary/Category%3APhysics} 等就返回 {@code "extract":""}。
     *
     * @throws Exception 中断
     */
    @Test
    void emptyExtractIsNotCountedAsSuccessfulRetrieval() throws Exception {
        summaryBodyOverride = "{\"type\":\"standard\",\"title\":\"Renewable energy\",\"extract\":\"\"}";
        long okBefore = WikipediaSearchTool.successfulSearches();
        long unpBefore = WikipediaSearchTool.unparseableResponses();
        WikipediaSearchTool tool = new WikipediaSearchTool(searchBase, summaryBase);

        Object outcome = tool.invoke(Map.of("query", "renewable energy"), Map.of());

        assertThat(String.valueOf(outcome))
                .as("空 extract 不得被交付成空的 Summary 行").doesNotContain("Summary:");
        assertNoSourcesDeclared(outcome);
        assertThat(WikipediaSearchTool.successfulSearches() - okBefore)
                .as("原先只判 != null → 这里读到 1（空串被当成有内容）").isZero();
        assertThat(WikipediaSearchTool.unparseableResponses() - unpBefore)
                .as("空 extract 应计入 unparseable").isEqualTo(1L);
    }

    /**
     * 接线承重⑪（**必须通过的对照组**）：{@code description} 非空白 = 有可用内容 ⇒ 计入成功。
     *
     * <p>为什么必须有这一条（双向验证）：⑩ 只证了「空 extract 不该计」，
     * 若不配一条对照组，就无法区分「判据正确地放行」与「判据把所有东西都拦下」——
     * 而「恒红的闸在单向测试下表现完美」。本条的边界是**有意**的（模型确实拿到了 {@code Type:} 行），
     * 见 {@code successfulSearches()} javadoc 的「精确语义（勿夸大）」段。
     *
     * @throws Exception 中断
     */
    @Test
    void descriptionOnlyStillCountsAsUsableContent() throws Exception {
        summaryBodyOverride = "{\"type\":\"standard\",\"title\":\"Renewable energy\","
                + "\"description\":\"Energy from renewable resources\"}";
        long okBefore = WikipediaSearchTool.successfulSearches();
        WikipediaSearchTool tool = new WikipediaSearchTool(searchBase, summaryBase);

        Object outcome = tool.invoke(Map.of("query", "renewable energy"), Map.of());

        assertThat(String.valueOf(outcome))
                .as("description-only 仍应交付（Type 行）").contains("Type:");
        assertThat(WikipediaSearchTool.successfulSearches() - okBefore)
                .as("description 非空白 ⇒ 计入成功（对照组：若判据过严把这也拦了，这里红）")
                .isEqualTo(1L);
    }
}