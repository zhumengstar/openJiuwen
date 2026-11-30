/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.mcp;

import com.github.benmanes.caffeine.cache.Ticker;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.mcp.transport.McpToolCaller;
import com.wealthpilot.mcp.transport.McpToolException;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WealthMcpClient 语义单测（对齐 Python mcp_client.py）：
 * Caffeine fake Ticker 验 TTL、同 key 并发合并为一次外呼、search=null/空 省略键、
 * envelope 解包结果透传、detail ok=false → empty（404）、products ok=false → {products:[]}。
 *
 * <p>用 {@link FakeToolCaller} 替换真实传输层——envelope 解包/错误映射由
 * {@link McpToolCallerStubTest} 覆盖，本测试聚焦缓存与错误语义。</p>
 */
class WealthMcpClientTest {
    /**
     * 可手动推进的 Ticker，用于验证 TTL 过期而无需真实等待。
     */
    static class FakeTicker implements Ticker {
        private final AtomicLong nanos = new AtomicLong();

        /**
         * read.
         *
         * @return result
         */
        @Override
        public long read() {
            return nanos.get();
        }

        void advance(Duration d) {
            nanos.addAndGet(d.toNanos());
        }
    }

    /**
     * 替换真实 McpToolCaller：记录调用次数/入参，按 responder 返回可控 Mono。
     */
    static class FakeToolCaller extends McpToolCaller {
        final AtomicInteger calls = new AtomicInteger();
        final List<Map<String, Object>> capturedArgs = Collections.synchronizedList(new ArrayList<>());
        final List<String> capturedTools = Collections.synchronizedList(new ArrayList<>());
        volatile BiFunction<String, Map<String, Object>, Mono<Map<String, Object>>> responder =
                (tool, args) -> Mono.just(Map.of());

        void succeedWith(Map<String, Object> data) {
            this.responder = (tool, args) -> Mono.just(data);
        }

        void failWith(RuntimeException e) {
            this.responder = (tool, args) -> Mono.error(e);
        }

        /**
         * callTool.
         *
         * @param url url
         * @param toolName toolName
         * @param args args
         * @return result
         */
        @Override
        public Mono<Map<String, Object>> callTool(String url, String toolName, Map<String, Object> args) {
            calls.incrementAndGet();
            capturedTools.add(toolName);
            capturedArgs.add(args);
            return responder.apply(toolName, args);
        }
    }

    private WealthMcpClient newClient(FakeToolCaller caller, Ticker ticker) {
        return new WealthMcpClient(caller, new WealthpilotProperties(), ticker);
    }

    // ---------- search 省略键 ----------

    @Test
    void listCustomers_omitsSearchKey_whenNullEmpty_keepsWhenPresent() {
        FakeToolCaller caller = new FakeToolCaller();
        caller.succeedWith(Map.of("customers", List.of()));

        // 每次新建 client（空缓存）：search=null 与 "" 生成同一缓存键（都省略 search），
        // 复用同一 client 时第二次会命中缓存不再外呼——这本身即 Python 语义
        newClient(caller, Ticker.systemTicker()).listCustomers(null, 1, 50).block();
        assertThat(caller.capturedArgs.get(0)).doesNotContainKey("search");
        assertThat(caller.capturedArgs.get(0)).containsEntry("page", 1).containsEntry("page_size", 50);

        newClient(caller, Ticker.systemTicker()).listCustomers("", 1, 50).block();   // Python `if search:` → 空串也省略
        assertThat(caller.capturedArgs.get(1)).doesNotContainKey("search");

        newClient(caller, Ticker.systemTicker()).listCustomers("客户", 1, 50).block();
        assertThat(caller.capturedArgs.get(2)).containsEntry("search", "客户");

        // 工具名正确
        assertThat(caller.capturedTools).containsOnly("wealth_assistant_customer_list");
    }

    @Test
    void listProducts_omitsOptionalKeys_whenNullEmpty() {
        FakeToolCaller caller = new FakeToolCaller();
        caller.succeedWith(Map.of("products", List.of()));

        newClient(caller, Ticker.systemTicker()).listProducts(null, "", null, 1, 50).block();
        Map<String, Object> args = caller.capturedArgs.get(0);
        assertThat(args).doesNotContainKeys("keyword", "product_type", "risk_rating");
        assertThat(args).containsEntry("page", 1).containsEntry("page_size", 50);

        newClient(caller, Ticker.systemTicker()).listProducts("基金", "fund", "R3", 1, 50).block();
        Map<String, Object> args2 = caller.capturedArgs.get(1);
        assertThat(args2).containsEntry("keyword", "基金")
                .containsEntry("product_type", "fund")
                .containsEntry("risk_rating", "R3");
        assertThat(caller.capturedTools).containsOnly("wealth_assistant_product_search");
    }

    // ---------- envelope 解包结果透传 ----------

    @Test
    void getCustomerFull_passesThroughUnwrappedData() {
        FakeToolCaller caller = new FakeToolCaller();
        Map<String, Object> data = Map.of(
                "customer", Map.of("CUST_NAME", "客户B"),
                "heldProducts", List.of(Map.of("id", 1)),
                "recommendations", List.of());
        caller.succeedWith(data);
        WealthMcpClient client = newClient(caller, Ticker.systemTicker());

        Map<String, Object> result = client.getCustomerFull(7).block();
        assertThat(result).isEqualTo(data);
        assertThat(caller.capturedArgs.get(0)).containsEntry("customer_id", 7);
    }

    // ---------- 错误语义 ----------

    @Test
    void getCustomerFull_okFalse_returnsEmpty_404semantics() {
        FakeToolCaller caller = new FakeToolCaller();
        caller.failWith(new McpToolException("CUSTOMER_NOT_FOUND", "wealth_assistant_customer_detail: 客户不存在"));
        WealthMcpClient client = newClient(caller, Ticker.systemTicker());

        assertThat(client.getCustomerFull(999).blockOptional()).isEmpty();
    }

    @Test
    void getCustomerFull_infraError_propagates_notSwallowedAs404() {
        // 对齐 Python：网络/无文本等非 RuntimeError 在 try 之外 → 向上传播（500），不吞成 None
        FakeToolCaller caller = new FakeToolCaller();
        caller.failWith(new IllegalStateException("MCP 工具 x 未返回文本结果"));
        WealthMcpClient client = newClient(caller, Ticker.systemTicker());

        assertThatThrownBy(() -> client.getCustomerFull(1).block())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void listProducts_okFalse_returnsEmptyProducts() {
        FakeToolCaller caller = new FakeToolCaller();
        caller.failWith(new McpToolException("PRODUCT_ERR", "wealth_assistant_product_search: 检索失败"));
        WealthMcpClient client = newClient(caller, Ticker.systemTicker());

        Map<String, Object> result = client.listProducts(null, null, null, 1, 50).block();
        assertThat(result).isEqualTo(Map.of("products", List.of()));
    }

    @Test
    void listCustomers_errorPropagates_noFallback() {
        // 对齐 Python list_customers：无 try/except，任何错误向上传播（500），不再兜底 {customers:[]}
        FakeToolCaller caller = new FakeToolCaller();
        caller.failWith(new McpToolException("ERR", "wealth_assistant_customer_list: 调用失败"));
        WealthMcpClient client = newClient(caller, Ticker.systemTicker());

        assertThatThrownBy(() -> client.listCustomers(null, 1, 50).block())
                .isInstanceOf(McpToolException.class);
    }

    // ---------- TTL（fake Ticker）----------

    @Test
    void cache_listTtl_30s() {
        FakeToolCaller caller = new FakeToolCaller();
        caller.succeedWith(Map.of("customers", List.of()));
        FakeTicker ticker = new FakeTicker();
        WealthMcpClient client = newClient(caller, ticker);

        client.listCustomers(null, 1, 50).block();
        assertThat(caller.calls).hasValue(1);

        ticker.advance(Duration.ofSeconds(29));   // 未过期 → 命中缓存
        client.listCustomers(null, 1, 50).block();
        assertThat(caller.calls).hasValue(1);

        ticker.advance(Duration.ofSeconds(2));      // 累计 31s ≥ 30s → 过期重取
        client.listCustomers(null, 1, 50).block();
        assertThat(caller.calls).hasValue(2);
    }

    @Test
    void cache_detailTtl_300s() {
        FakeToolCaller caller = new FakeToolCaller();
        caller.succeedWith(Map.of("customer", Map.of("id", 1)));
        FakeTicker ticker = new FakeTicker();
        WealthMcpClient client = newClient(caller, ticker);

        client.getCustomerFull(1).block();
        assertThat(caller.calls).hasValue(1);

        ticker.advance(Duration.ofSeconds(299));
        client.getCustomerFull(1).block();
        assertThat(caller.calls).hasValue(1);

        ticker.advance(Duration.ofSeconds(2));      // 301s ≥ 300s
        client.getCustomerFull(1).block();
        assertThat(caller.calls).hasValue(2);
    }

    // ---------- 同 key 并发合并 ----------

    @Test
    void concurrentSameKey_mergesIntoSingleOutboundCall() throws Exception {
        FakeToolCaller caller = new FakeToolCaller();
        CompletableFuture<Map<String, Object>> gate = new CompletableFuture<>();
        caller.responder = (tool, args) -> Mono.fromFuture(gate);
        WealthMcpClient client = newClient(caller, Ticker.systemTicker());

        int n = 10;

        // G.CON.12：禁 Executors.newFixedThreadPool——显式 ThreadPoolExecutor 等价构造
        ExecutorService pool = new ThreadPoolExecutor(n, n, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Map<String, Object>>> results = new ArrayList<>();
        try {
            for (int i = 0; i < n; i++) {
                results.add(CompletableFuture.supplyAsync(() -> {
                    // G.CON.10：start.await() 的中断恢复惯用法被禁 → 非中断轮询门闩
                    while (start.getCount() > 0) {
                        LockSupport.parkNanos(1_000_000L);
                    }
                    return client.getCustomerFull(42).block(Duration.ofSeconds(10));
                }, pool));
            }
            start.countDown();                       // 10 个线程同时发起

            // gate 未完成：全部挂起在同一个 in-flight future 上，此时必须只有 1 次外呼
            Thread.sleep(300);
            assertThat(caller.calls).hasValue(1);
            assertThat(gate.complete(Map.of("customer", Map.of("id", 42)))).isTrue();
            for (CompletableFuture<Map<String, Object>> f : results) {
                assertThat(f.get(10, TimeUnit.SECONDS)).isEqualTo(Map.of("customer", Map.of("id", 42)));
            }
        } finally {
            pool.shutdownNow();
        }

        // 同 key 并发 10 次仅 1 次外呼（对齐 Python _inflight 合并）
        assertThat(caller.calls).hasValue(1);
    }
}
