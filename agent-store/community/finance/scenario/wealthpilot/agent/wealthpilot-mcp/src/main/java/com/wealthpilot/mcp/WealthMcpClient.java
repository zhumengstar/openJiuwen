/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.mcp;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Ticker;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.mcp.transport.McpToolCaller;
import com.wealthpilot.mcp.transport.McpToolException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 财富数据 MCP 客户端：客户/产品数据统一经 MCP 工具获取（与 Agent 同源）。
 *
 * <p>语义逐条对齐 Python backend/app/api/mcp_client.py 的 WealthMcpClient：</p>
 * <ul>
 * <li>短 TTL 缓存（远端单次 ~2s）：list 30s / detail 300s / product 300s（Python 三常量）。</li>
 * <li>同 key 并发合并为一次外呼：Caffeine {@link AsyncCache#get} 天然去重（Python 手写 _inflight future）。
 * 失败的 future 由 Caffeine 自动移除，不缓存错误（对齐 Python except 路径 pop inflight）。</li>
 * <li>listCustomers 在 search 为 null/空 时<b>省略</b>该键（对齐 Python {@code if search:}，不再传 ""）。</li>
 * <li>getCustomerFull：工具对不存在客户返回 ok=false → {@link McpToolException} → {@link Mono#empty()}
 * （empty=404 语义，对齐 Python get_customer_full 的 except RuntimeError → None）。</li>
 * <li>listProducts：ok=false → {@code {products:[]}}（对齐 Python except RuntimeError）。</li>
 * <li>网络/超时/无文本结果等基础设施异常（非 McpToolException）向上传播为 500（对齐 Python：
 * 这些异常在 try 块之外抛出，不被 404/空结果分支吞掉）。</li>
 * </ul>
 *
 * <p>envelope 解包 {ok,data} 下沉到 {@link McpToolCaller}，本类只处理缓存与错误语义。</p>
 *
 * @since 0.1.0
 */
@Component
@Slf4j
public class WealthMcpClient implements McpClient {
    /**
     * Python: LIST_CACHE_TTL = 30.0
     */
    static final long LIST_TTL_SECONDS = 30;

    /**
     * Python: FULL_CACHE_TTL = 300.0（演示数据变化少，拉长让客户切换命中缓存）
     */
    static final long FULL_TTL_SECONDS = 300;

    /**
     * Python: PRODUCT_CACHE_TTL = 300.0
     */
    static final long PRODUCT_TTL_SECONDS = 300;

    // key 前缀（对齐 Python f"customer_list ..." / "customer_detail ..." / "product_search ..."）
    private static final String PREFIX_LIST = "customer_list ";
    private static final String PREFIX_DETAIL = "customer_detail ";
    private static final String PREFIX_PRODUCT = "product_search ";

    private final McpToolCaller toolCaller;
    private final WealthpilotProperties properties;

    /**
     * 值类型统一为解包后的 data（Map）。AsyncCache.get(key, loader) 天然合并同 key 并发，
     * 删除旧实现手写的 inFlight map 与双 subscribe 竞态。自定义 {@link Expiry} 按 key 前缀定 TTL。
     */
    private final AsyncCache<String, Map<String, Object>> cache;

    /**
     * WealthMcpClient.
     *
     * @param toolCaller toolCaller
     * @param properties properties
     */
    @Autowired
    public WealthMcpClient(McpToolCaller toolCaller, WealthpilotProperties properties) {
        this(toolCaller, properties, Ticker.systemTicker());
    }

    /**
     * 测试可注入 fake Ticker 验证 TTL 过期。
     */
    WealthMcpClient(McpToolCaller toolCaller, WealthpilotProperties properties, Ticker ticker) {
        this.toolCaller = toolCaller;
        this.properties = properties;
        this.cache = Caffeine.newBuilder()
                .maximumSize(1000)
                .ticker(ticker)
                .expireAfter(new KeyPrefixExpiry())
                .buildAsync();
    }

    // ---------- 客户（wealth-assistant-customer :3101）----------

    /**
     * listCustomers.
     *
     * @param search search
     * @param page page
     * @param pageSize pageSize
     * @return result
     */
    @Override
    public Mono<Map<String, Object>> listCustomers(String search, Integer page, Integer pageSize) {
        // 对齐 Python list_customers：args={page,page_size}，`if search:` 才带 search（空串也省略）
        Map<String, Object> args = new TreeMap<>();
        args.put("page", page);
        args.put("page_size", pageSize);
        if (search != null && !search.isEmpty()) {
            args.put("search", search);
        }
        String key = PREFIX_LIST + args;   // TreeMap.toString 按 key 排序 → 稳定去重键

        // Python list_customers 无错误兜底：异常向上传播（500）
        return cachedMap(key, () -> toolCaller.callTool(customerUrl(), "wealth_assistant_customer_list", args));
    }

    /**
     * getCustomerFull.
     *
     * @param customerId customerId
     * @return result
     */
    @Override
    public Mono<Map<String, Object>> getCustomerFull(Integer customerId) {
        // 对齐 Python customer_detail：args={customer_id}，key="customer_detail {id}"
        Map<String, Object> args = new TreeMap<>();
        args.put("customer_id", customerId);
        String key = PREFIX_DETAIL + args;
        return cachedMap(key, () -> toolCaller.callTool(customerUrl(), "wealth_assistant_customer_detail", args))

                // ok=false → McpToolException → empty（404 语义，对齐 Python except RuntimeError → None）
                .onErrorResume(McpToolException.class, e -> {
                    log.debug("MCP customer_detail {} 返回 ok=false，按 404 处理: {}", customerId, e.getMessage());
                    return Mono.empty();
                });
    }

    // ---------- 产品（wealth-assistant-product :3102）----------

    @Override
    public Mono<Map<String, Object>> listProducts(String keyword, String type, String riskRating,
                                                  Integer page, Integer pageSize) {
        // 对齐 Python product_search：keyword/product_type/risk_rating 各自 `if truthy:` 才带（空串省略）
        // product_type 对应原契约字段 type（Python 侧避免遮蔽内置名）
        Map<String, Object> args = new TreeMap<>();
        args.put("page", page);
        args.put("page_size", pageSize);
        if (keyword != null && !keyword.isEmpty()) {
            args.put("keyword", keyword);
        }
        if (type != null && !type.isEmpty()) {
            args.put("product_type", type);
        }
        if (riskRating != null && !riskRating.isEmpty()) {
            args.put("risk_rating", riskRating);
        }
        String key = PREFIX_PRODUCT + args;
        return cachedMap(key, () -> toolCaller.callTool(productUrl(), "wealth_assistant_product_search", args))

                // ok=false → McpToolException → 空结果（对齐 Python except RuntimeError → {products:[]}）
                .onErrorResume(McpToolException.class, e -> {
                    log.debug("MCP product_search 返回 ok=false，按空结果处理: {}", e.getMessage());
                    return Mono.just(Map.of("products", List.of()));
                });
    }

    /**
     * 缓存读取 + 同 key 并发合并。loader 仅在 miss 时执行一次（Caffeine AsyncCache 语义），
     * 并发同 key 共享同一个 CompletableFuture；future 异常完成时 Caffeine 自动移除条目（不缓存失败）。
     */
    private Mono<Map<String, Object>> cachedMap(String key, java.util.function.Supplier<Mono<Map<String, Object>>> loader) {
        CompletableFuture<Map<String, Object>> future =
                cache.get(key, (k, executor) -> loader.get().toFuture());
        return Mono.fromFuture(future);
    }

    private String customerUrl() {
        return properties.getMcp().getCustomerUrl();
    }

    private String productUrl() {
        return properties.getMcp().getProductUrl();
    }

    /**
     * 按 key 前缀返回 TTL 纳秒（供 Expiry 与测试复用）。
     */
    static long ttlNanosForKey(String key) {
        if (key.startsWith(PREFIX_LIST)) {
            return TimeUnit.SECONDS.toNanos(LIST_TTL_SECONDS);
        }
        if (key.startsWith(PREFIX_PRODUCT)) {
            return TimeUnit.SECONDS.toNanos(PRODUCT_TTL_SECONDS);
        }

        // customer_detail 及其它默认按 detail TTL（300s）
        return TimeUnit.SECONDS.toNanos(FULL_TTL_SECONDS);
    }

    /**
     * 自定义 Expiry：create/update 时按 key 前缀定 TTL；read 不重置（返回当前剩余时长），
     * 对齐 Python "写入时记录 monotonic 时间戳、读命中不续期" 的语义。
     */
    private static final class KeyPrefixExpiry implements Expiry<String, Map<String, Object>> {
        /**
         * expireAfterCreate.
         *
         * @param key key
         * @param value value
         * @param currentTime currentTime
         * @return result
         */
        @Override
        public long expireAfterCreate(String key, Map<String, Object> value, long currentTime) {
            return ttlNanosForKey(key);
        }

        @Override
        public long expireAfterUpdate(String key, Map<String, Object> value, long currentTime,
                                      long currentDuration) {
            return ttlNanosForKey(key);
        }

        @Override
        public long expireAfterRead(String key, Map<String, Object> value, long currentTime,
                                    long currentDuration) {
            return currentDuration;   // 读命中不续期
        }
    }
}
