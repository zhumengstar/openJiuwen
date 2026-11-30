/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.search;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Wikipedia 搜索工具——opensearch 找标题 + summary 取摘要（graph-loop e2e 用）。
 *
 * <p>两步查询：① opensearch 定位文章 ② REST summary 获取正文摘要。
 * 搜索质量远超 DDG Instant Answer；需代理（GFW）——SEARCH_PROXY_HOST 环境变量。
 *
 * @since 2026-08
 */
public class WikipediaSearchTool extends Tool {
    /** 工具名——ToolCard 的 id/name 与 agent 侧引用共用的统一标识。 */
    public static final String TOOL_NAME = "web_search";

    private static final String SEARCH_ENDPOINT = "https://en.wikipedia.org/w/api.php";
    private static final String SUMMARY_ENDPOINT = "https://en.wikipedia.org/api/rest_v1/page/summary/";
    private static final int MAX_ATTEMPTS = 3;
    private static final long MIN_INTERVAL_MILLIS = 1_000L;
    private static final long MAX_RETRY_AFTER_MILLIS = 30_000L;
    private static final RequestGate SHARED_GATE = new RequestGate(MIN_INTERVAL_MILLIS);

    private final HttpClient httpClient;
    private final URI searchEndpoint;
    private final URI summaryEndpoint;
    private final RequestGate requestGate;
    private final Sleeper sleeper;
    private final AtomicLong totalRequests = new AtomicLong();
    private final AtomicLong retryAttempts = new AtomicLong();
    private final AtomicLong rateLimited429 = new AtomicLong();
    private final AtomicLong terminalFailures = new AtomicLong();
    private final AtomicLong parseFailures = new AtomicLong();
    private final AtomicLong successfulSearches = new AtomicLong();

    /**
     * 构造搜索工具（代理设置见类级 SEARCH_PROXY_HOST 说明）。
     */
    public WikipediaSearchTool() {
        this(defaultHttpClient(), URI.create(SEARCH_ENDPOINT), URI.create(SUMMARY_ENDPOINT), SHARED_GATE,
                Thread::sleep);
    }

    WikipediaSearchTool(HttpClient httpClient, URI searchEndpoint, URI summaryEndpoint,
            RequestGate requestGate, Sleeper sleeper) {
        super(ToolCard.builder().id(TOOL_NAME).name(TOOL_NAME).description("Search Wikipedia for factual information. "
                + "Input a search query (short keywords work best, "
                + "e.g. 'Guido van Rossum' not 'who created Python'). " + "Returns matching articles with summaries.")
                .inputParams(Map.of("type", "object", "properties",
                        Map.of("query",
                                Map.of("type", "string", "description", "Search keywords (2-5 words works best)")),
                        "required", List.of("query")))
                .build());
        this.httpClient = httpClient;
        this.searchEndpoint = searchEndpoint;
        this.summaryEndpoint = summaryEndpoint;
        this.requestGate = requestGate;
        this.sleeper = sleeper;
    }

    private static HttpClient defaultHttpClient() {
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15));
        String proxyHost = System.getenv("SEARCH_PROXY_HOST");
        if (proxyHost != null && !proxyHost.isBlank()) {
            builder.proxy(ProxySelector.of(new InetSocketAddress(proxyHost,
                    Integer.parseInt(System.getenv().getOrDefault("SEARCH_PROXY_PORT", "7897")))));
        }
        return builder.build();
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) throws InterruptedException {
        String query = String.valueOf(args.getOrDefault("query", ""));
        if (query.isBlank()) {
            return Map.of("error", "query is required");
        }
        return Map.of("query", query, "result", searchAndSummarize(query));
    }

    @Override
    public java.util.Iterator<Object> stream(Map<String, Object> args, Map<String, Object> kwargs) throws Exception {
        return List.of((Object) invoke(args, kwargs)).iterator();
    }

    private String searchAndSummarize(String query) throws InterruptedException {
        // Step 1: opensearch 找标题
        String searchUrl = searchEndpoint + "?action=opensearch" + "&search="
                + URLEncoder.encode(query, StandardCharsets.UTF_8) + "&format=json&limit=3";
        String searchBody = httpGetWithRetry(searchUrl);
        Optional<String> transportError = routeTransportError(searchBody);
        if (transportError.isPresent()) {
            return transportError.get();
        }
        if (searchBody == null || searchBody.isBlank() || searchBody.charAt(0) != '[') {
            parseFailures.incrementAndGet();
            return "Wikipedia search response could not be parsed; use another source.";
        }
        Optional<String> firstTitle = extractFirstTitle(searchBody);
        if (firstTitle.isEmpty()) {
            return "No Wikipedia articles found for: " + query + " (try shorter keywords)";
        }
        // Step 2: 获取摘要
        String summaryUrl = summaryEndpoint
                + URLEncoder.encode(firstTitle.orElseThrow().replace(" ", "_"), StandardCharsets.UTF_8);
        String summaryBody = httpGetWithRetry(summaryUrl);
        Optional<String> step2Error = routeTransportError(summaryBody);
        if (step2Error.isPresent()) {
            return step2Error.get();
        }
        if (summaryBody == null || summaryBody.isBlank() || summaryBody.charAt(0) != '{') {
            parseFailures.incrementAndGet();
            return "Wikipedia summary response could not be parsed; use another source.";
        }
        String summary = extractSummary(summaryBody, firstTitle.orElseThrow());
        successfulSearches.incrementAndGet();
        return summary;
    }

    /**
     * 路由搜索响应（R11 M1/M6：transport error 全链交付——两步请求的非 200 都走
     * 模型可见 transport 文案，不再静默降级为裸标题/假无结果）。
     *
     * <p>缺省返回值以 {@link Optional} 表达（缺失语义不用 null）。
     *
     * @param body HTTP 响应体（可能是正常 JSON / error JSON / null）
     * @return 模型可见的路由结果文本；无 transport 错误返回 {@link Optional#empty()}
     */
    static Optional<String> routeTransportError(String body) {
        if (body != null && body.startsWith("{\"error\"")) {
            if (body.contains("http 429")) {
                return Optional.of("Wikipedia search was rate limited; automatic backoff retries were exhausted. "
                        + "Use another source or wait before trying again.");
            }
            return Optional.of("Wikipedia search transport error: " + body
                    + " — automatic retries were exhausted; use another source.");
        }
        return Optional.empty();
    }

    private String httpGetWithRetry(String url) throws InterruptedException {
        String lastError = null;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            requestGate.acquire();
            totalRequests.incrementAndGet();
            HttpResponse<String> response;
            try {
                response = sendRequest(url);
            } catch (IOException e) {
                lastError = "Wikipedia search transport error: " + e.getMessage();
                if (attempt + 1 >= MAX_ATTEMPTS) {
                    terminalFailures.incrementAndGet();
                    return errorResponse(lastError + " — automatic retries exhausted; use another source.");
                }
                waitBeforeRetry(attempt, 0L);
                continue;
            }

            int status = response.statusCode();
            if (status == 200) {
                return response.body();
            }
            if (status == 429) {
                rateLimited429.incrementAndGet();
                long retryAfter = retryAfterMillis(response.headers().firstValue("Retry-After").orElse(null));
                lastError = "Wikipedia search rate limited (http 429)";
                if (attempt + 1 >= MAX_ATTEMPTS) {
                    terminalFailures.incrementAndGet();
                    return errorResponse(lastError
                            + "; automatic backoff retries exhausted; use another source.");
                }
                waitBeforeRetry(attempt, retryAfter);
                continue;
            }
            if (status >= 500) {
                lastError = "Wikipedia search transport error: http " + status;
                if (attempt + 1 >= MAX_ATTEMPTS) {
                    terminalFailures.incrementAndGet();
                    return errorResponse(lastError + "; automatic retries exhausted; use another source.");
                }
                waitBeforeRetry(attempt, 0L);
                continue;
            }
            terminalFailures.incrementAndGet();
            return errorResponse("Wikipedia search request rejected: http " + status
                    + "; do not retry unchanged request.");
        }
        terminalFailures.incrementAndGet();
        return errorResponse("Wikipedia search transport error: retry loop exhausted.");
    }

    private HttpResponse<String> sendRequest(String url) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder().uri(URI.create(url))
                .header("User-Agent", "graph-loop-e2e/1.0 (research)")
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(15)).GET().build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String errorResponse(String message) {
        String escaped = message.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"error\":\"" + escaped + "\"}";
    }

    private void waitBeforeRetry(int attempt, long retryAfterMillis) throws InterruptedException {
        retryAttempts.incrementAndGet();
        long backoff = retryAfterMillis > 0 ? retryAfterMillis : Math.min(8_000L, 1_000L << attempt);
        long jitter = retryAfterMillis > 0 ? 0L : ThreadLocalRandom.current().nextLong(0L, 251L);
        long delay = Math.min(MAX_RETRY_AFTER_MILLIS, backoff + jitter);
        requestGate.coolDown(delay);
        sleeper.sleep(delay);
    }

    static long retryAfterMillis(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            long seconds = Long.parseLong(value.trim());
            long boundedSeconds = Math.min(MAX_RETRY_AFTER_MILLIS / 1_000L, Math.max(0L, seconds));
            return boundedSeconds * 1_000L;
        } catch (NumberFormatException ignored) {
            try {
                long delta = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli() - Instant.now().toEpochMilli();
                return Math.max(0L, Math.min(MAX_RETRY_AFTER_MILLIS, delta));
            } catch (DateTimeParseException ignoredDate) {
                return 0L;
            }
        }
    }

    /**
     * Returns the number of HTTP requests sent, including retries.
     *
     * @return HTTP request count
     */
    public long totalRequests() {
        return totalRequests.get();
    }

    /**
     * Returns the number of searches with a retrieved summary.
     *
     * @return successful search count
     */
    public long successfulSearches() {
        return successfulSearches.get();
    }

    /**
     * Returns the number of retry attempts scheduled.
     *
     * @return retry count
     */
    public long retryAttempts() {
        return retryAttempts.get();
    }

    /**
     * Returns the number of HTTP 429 responses observed.
     *
     * @return rate limit response count
     */
    public long rateLimited429() {
        return rateLimited429.get();
    }

    /**
     * Returns the number of HTTP and transport requests that failed terminally.
     *
     * @return terminal request failure count
     */
    public long terminalFailures() {
        return terminalFailures.get();
    }

    /**
     * Returns the number of responses rejected as unparseable.
     *
     * @return parse failure count
     */
    public long parseFailures() {
        return parseFailures.get();
    }

    static final class RequestGate {
        private final long minIntervalMillis;
        private long nextAllowedNanos;

        RequestGate(long minIntervalMillis) {
            this.minIntervalMillis = minIntervalMillis;
        }

        synchronized void acquire() throws InterruptedException {
            long now;
            while ((now = System.nanoTime()) < nextAllowedNanos) {
                long waitNanos = nextAllowedNanos - now;
                long millis = waitNanos / 1_000_000L;
                int nanos = (int) (waitNanos % 1_000_000L);
                wait(Math.max(1L, millis), nanos);
            }
            nextAllowedNanos = System.nanoTime() + minIntervalMillis * 1_000_000L;
        }

        synchronized void coolDown(long delayMillis) {
            long candidate = System.nanoTime() + delayMillis * 1_000_000L;
            nextAllowedNanos = Math.max(nextAllowedNanos, candidate);
            notifyAll();
        }
    }

    @FunctionalInterface
    interface Sleeper {
        /**
         * Waits before a retry.
         *
         * @param millis delay in milliseconds
         * @throws InterruptedException if the wait is interrupted
         */
        void sleep(long millis) throws InterruptedException;
    }

    /**
     * 从 opensearch 响应提取首个标题。
     *
     * <p>opensearch 结构 {@code [query, [titles], [descs], [urls]]}——结构化解析
     * （JsonStringScan 字符串感知状态机，非正则）。旧正则 {@code [^"]*} 遇查询含
     * 双引号时的回显转义 {@code \"} 提前止步，对真实存在的标题假报无结果（C-012）；
     * 转义感知正则 {@code (?:[^"\\]|\\.)*} 又引入递归匹配 StackOverflowError（见
     * JsonStringScan javadoc）。本实现：decode 首串（query，转义感知）→ 跳 {@code ,[}
     * → decode 首标题。精确命中（单元素数组）与模糊命中（多元素）同样生效。
     *
     * @param body opensearch JSON 响应
     * @return 首标题；无结果返回 {@link Optional#empty()}
     */
    static Optional<String> extractFirstTitle(String body) {
        if (body == null || body.isEmpty() || body.charAt(0) != '[') {
            return Optional.empty();
        }
        Optional<JsonStringScan.Decoded> query = JsonStringScan.decode(body, 1);
        if (query.isEmpty()) {
            return Optional.empty();
        }
        int i = JsonStringScan.skipWs(body, query.get().endQuoteIdx() + 1);
        if (i >= body.length() || body.charAt(i) != ',') {
            return Optional.empty();
        }
        i = JsonStringScan.skipWs(body, i + 1);
        if (i >= body.length() || body.charAt(i) != '[') {
            return Optional.empty();
        }
        i = JsonStringScan.skipWs(body, i + 1);
        if (i >= body.length() || body.charAt(i) != '"') {
            return Optional.empty();
        }
        return JsonStringScan.decode(body, i).map(JsonStringScan.Decoded::value);
    }

    /**
     * 从搜索响应 JSON 提取条目摘要（标题行+extract+description 拼装；总长不足回退
     * "No summary available for: {title}"——title 参与输出与回退文案）。
     *
     * @param json 搜索响应原文
     * @param title 条目标题（进 Title 行与回退文案）
     * @return 格式化摘要文本（永非 null——短结果走回退分支）
     */
    static String extractSummary(String json, String title) {
        StringBuilder sb = new StringBuilder();
        sb.append("Title: ").append(title).append("\n");
        // 线性扫描提取（长 extract 不再触发正则递归 StackOverflowError）
        String extract = JsonStringScan.stringValueOf(json, "extract");
        if (extract != null) {
            sb.append("Summary: ").append(extract).append("\n");
        }
        String description = JsonStringScan.stringValueOf(json, "description");
        if (description != null) {
            sb.append("Type: ").append(description).append("\n");
        }
        return sb.length() > 20 ? sb.toString() : "No summary available for: " + title;
    }
}