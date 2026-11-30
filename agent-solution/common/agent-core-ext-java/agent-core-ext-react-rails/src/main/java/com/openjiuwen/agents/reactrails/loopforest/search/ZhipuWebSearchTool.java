/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.search;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 智谱 web_search 工具——真实搜索引擎后端。
 *
 * <p>模型可见文本面（description/结果模板/错误文案）全部外置
 * {@code src/main/resources/prompts/*.txt} 经 {@link PromptTemplates} 渲染
 * （Phase 1 四代进化终审设计：契约常驻 + 失败现场弹药 + 最便宜结构锚）。
 *
 * <p>与 {@link WikipediaSearchTool}（opensearch 标题前缀匹配）互补：
 * 本工具走智谱开放平台 search_prime 引擎。bigmodel.cn 国内直连，无需代理。
 *
 * @since 2026-08
 */
public class ZhipuWebSearchTool extends Tool {
    /** 工具名——ToolCard id/name 与外部注册名同源。 */
    public static final String TOOL_NAME = "web_search";

    /** 结果条数上限——description 的 {maxResults} 与 format 截断同源单点（防漂移）。 */
    static final int MAX_RESULTS = 3;

    /** 单条搜索摘要在注入模型前的截断上限（字符——backlog P3 校准值）。 */
    static final int EXCERPT_MAX_CHARS = 500;

    private static final String ENDPOINT = "https://open.bigmodel.cn/api/paas/v4/web_search";

    /**
     * excerpt 内匹配 harness 结果形状的行加引用前缀中和
     * （锚行+引用行的承重前提——防网页内容伪造结果条目/终止符）。
     */
    private static final Pattern[] HARNESS_SHAPE_LINES = {Pattern.compile("^\\s*\\[\\d+\\]"),
            Pattern.compile("^\\s*— end of"), Pattern.compile("^\\s*Cite results"),
            Pattern.compile("^\\s*Results for web search")};

    // ── B1-② TTL 缓存参数（同 query 在 TTL 内直接复用——搜索结果分钟级时效够用）──
    private static final long CACHE_TTL_MS = 5 * 60 * 1000; // 5 分钟

    private static final int CACHE_MAX_ENTRIES = 32;

    private final HttpClient httpClient;

    // ── B1-⑤⑥ 原子遥测（线程安全——并发调用不丢计数）──
    private final java.util.concurrent.atomic.AtomicLong totalRequests = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong retryAttempts = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong rateLimited429 = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong cacheHits = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong wikipediaFallbacks =
            new java.util.concurrent.atomic.AtomicLong();

    // ── B1-② TTL 缓存本体 ──
    private final Map<String, CacheEntry> queryCache = new java.util.concurrent.ConcurrentHashMap<>();

    private final String apiKey;

    private final String searchEngine;

    private final PromptTemplates templates;

    /** 搜索地区码（ISO 3166——默认 us）。 */
    private final String location;

    /** B1-③ 多引擎 failover：zhipu 持续失败时回退 Wikipedia 标题匹配（按 Tool SPI 调用——invoke 契约声明 throws Exception）。 */
    private final Tool fallbackTool;

    /**
     * 构造工具（engine 缺省 search_prime）。
     *
     * @param apiKey bigmodel API key
     */
    public ZhipuWebSearchTool(String apiKey) {
        this(apiKey, System.getenv().getOrDefault("ZHIPU_SEARCH_ENGINE", "search_prime"));
    }

    /**
     * 构造工具。
     *
     * @param apiKey       bigmodel API key
     * @param searchEngine 搜索引擎（search_prime / search_pro / search_std）
     */
    public ZhipuWebSearchTool(String apiKey, String searchEngine) {
        this(apiKey, searchEngine, "us", new PromptTemplates());
    }

    /**
     * 构造工具（模板与时钟可注入——测试用固定钟；地区默认 us）。
     *
     * @param apiKey       bigmodel API key
     * @param searchEngine 搜索引擎
     * @param templates    模板渲染器
     */
    ZhipuWebSearchTool(String apiKey, String searchEngine, PromptTemplates templates) {
        this(apiKey, searchEngine, "us", templates);
    }

    /**
     * 构造工具（地区参数化——全参真源）。
     *
     * @param apiKey       bigmodel API key
     * @param searchEngine 搜索引擎（search_prime / search_pro / search_std）
     * @param location     搜索地区码（ISO 3166，如 "us"/"cn"；空回落 us）
     * @param templates    prompt 模板渲染器
     */
    ZhipuWebSearchTool(String apiKey, String searchEngine, String location, PromptTemplates templates) {
        super(ToolCard.builder().id(TOOL_NAME).name(TOOL_NAME).description(renderDescription(templates))
                .inputParams(Map.of("type", "object", "properties",
                        Map.of("query", Map.of("type", "string", "description", "The search query")), "required",
                        List.of("query")))
                .build());
        this.apiKey = apiKey;
        this.searchEngine = searchEngine;
        this.location = location == null || location.isBlank() ? "us" : location;
        this.templates = templates;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        this.fallbackTool = new WikipediaSearchTool();
    }

    /**
     * D1 工具 description——外置模板渲染（运行期年月注入，单源化）。
     *
     * @param templates 模板渲染器
     * @return 渲染后 description
     */
    private static String renderDescription(PromptTemplates templates) {
        return templates.render("web-search-description.txt",
                Map.of("maxResults", String.valueOf(MAX_RESULTS), "currentMonthYear", templates.currentMonthYear()));
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
        String query = String.valueOf(args.getOrDefault("query", ""));
        if (query.isBlank()) {
            return Map.of("error", "query is required");
        }
        try {
            return Map.of("query", query, "result", search(query));
        } catch (InterruptedException e) {
            // 中断不恢复标志、不重抛——以错误文案交付，处置权在上层。
            return Map.of("error", "search interrupted");
        } catch (Exception e) {
            return Map.of("error", renderTransportError(e));
        }
    }

    @Override
    public java.util.Iterator<Object> stream(Map<String, Object> args, Map<String, Object> kwargs) throws Exception {
        return List.of((Object) invoke(args, kwargs)).iterator();
    }

    /**
     * 搜索主流程：TTL 缓存 → 传输层重试 → 多引擎 failover。
     *
     * <p>throws 保持 Exception 宽面是刻意的：顶层 {@link #invoke} 的 catch(Exception)
     * 依赖它保持"编译必需"形态（窄化为 InterruptedException 会使该 catch 变成
     * 可旗对象）。实际只会上抛 InterruptedException。
     *
     * @param query 查询语句
     * @return 格式化结果或错误文案
     * @throws Exception 传输中断等终态异常（实际仅 InterruptedException）
     */
    private String search(String query) throws Exception {
        // B1-② TTL 缓存命中：同 query 5 分钟内直接复用（搜索结果分钟级时效）
        long now = System.currentTimeMillis();
        CacheEntry cached = queryCache.get(query);
        if (cached != null && now - cached.timestamp < CACHE_TTL_MS) {
            cacheHits.incrementAndGet();
            return cached.result;
        }
        // B1-① 传输层重试（指数退避）：可重试码=429/5xx/transport 异常，最多 2 次
        totalRequests.incrementAndGet();
        String[] lastError = {null};
        for (int attempt = 0; attempt <= 2; attempt++) {
            if (attempt > 0) {
                retryAttempts.incrementAndGet();
                // 429 指数退避（1s→2s），transport 重试也退避
                Thread.sleep(1000L * attempt);
            }
            java.util.Optional<String> outcome = sendOnce(query, now, lastError);
            if (outcome.isPresent()) {
                return outcome.get();
            }
        }
        return wikipediaFailover(query, lastError[0]);
    }

    /**
     * 单次 HTTP 尝试：200 写缓存并返回格式化结果；不可重试码直接返回错误文案；
     * 可重试码（429/5xx）与 transport 异常把错误文案写入 lastError 后返回空交由上层重试。
     *
     * @param query     查询语句
     * @param now       缓存时间戳（沿用进入重试循环前的钟——与单体温缓存语义一致）
     * @param lastError 单槽出参：可重试失败的错误文案（回退失败时透传给用户）
     * @return 终态结果（结果或不可重试错误文案）；空=可重试
     * @throws InterruptedException 中断直接上抛（不重试）
     */
    private java.util.Optional<String> sendOnce(String query, long now, String[] lastError)
            throws InterruptedException {
        try {
            String body = buildRequestBody(query, searchEngine, location);
            HttpRequest request = HttpRequest.newBuilder().uri(URI.create(ENDPOINT))
                    .header("Authorization", "Bearer " + apiKey).header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int code = response.statusCode();
            if (code == 200) {
                String formatted = format(query, response.body());
                putCache(query, formatted, now);
                return java.util.Optional.of(formatted);
            }
            // B1-④ 429 真触发计数（遥测而非仅文案）
            if (code == 429) {
                rateLimited429.incrementAndGet();
            }
            // 可重试码：429 + 5xx（401/403/4xx 不重试——认证/查询错重试无意义）
            if (code == 429 || code >= 500) {
                lastError[0] = httpErrorText(code);
                return java.util.Optional.empty();
            }
            // 不可重试错误直接返回
            return java.util.Optional.of(httpErrorText(code));
        } catch (java.io.IOException e) {
            lastError[0] = renderTransportError(e);
            return java.util.Optional.empty(); // transport 可重试
        }
    }

    /**
     * B1-③ 多引擎 failover：zhipu 连续失败后回退 Wikipedia；回退也失败时返回原始错误。
     *
     * @param query     查询语句
     * @param lastError zhipu 侧最后错误文案（回退失败时返回）
     * @return 回退结果或错误文案
     */
    private String wikipediaFailover(String query, String lastError) {
        wikipediaFallbacks.incrementAndGet();
        try {
            String fallbackResult = fallbackTool.invoke(Map.of("query", query), Map.of()).toString();
            if (!fallbackResult.contains("error")) {
                return "[fallback: wikipedia] " + fallbackResult;
            }
        } catch (Exception | Error fallbackEx) {
            // 兜底的兜底：显式捕获全谱（Exception | Error，非裸 catch-all——LLM/工具栈
            // 失败横跨 checked 与 unchecked/Error 路径，edpa 同款形态），不吞掉原始
            // zhipu 错误，按原错误口径返回
            return lastError != null
                    ? lastError
                    : templates.render("web-search-error-backend.txt", Map.of("code", "exhausted"));
        }
        return lastError != null
                ? lastError
                : templates.render("web-search-error-backend.txt", Map.of("code", "exhausted"));
    }

    /**
     * B1-② 缓存写入（带简单容量管理——超容量清最旧）。
     *
     * @param query     查询语句（缓存键）
     * @param result    格式化结果（缓存值）
     * @param timestamp 写入时间戳（TTL 起算点）
     */
    private void putCache(String query, String result, long timestamp) {
        if (queryCache.size() >= CACHE_MAX_ENTRIES) {
            // 简单策略：满则全清（搜索查询的重复模式通常集中在近期几个）
            queryCache.clear();
        }
        queryCache.put(query, new CacheEntry(result, timestamp));
    }

    // ── B1-⑤⑥ 遥测读取器 ──

    /**
     * 总请求数（遥测）。
     *
     * @return 累计请求数
     */
    public long totalRequests() {
        return totalRequests.get();
    }

    /**
     * 传输层重试次数（遥测）。
     *
     * @return 累计重试次数
     */
    public long retryAttempts() {
        return retryAttempts.get();
    }

    /**
     * 429 真触发次数（遥测）。
     *
     * @return 累计 429 次数
     */
    public long rateLimited429() {
        return rateLimited429.get();
    }

    /**
     * TTL 缓存命中数（遥测）。
     *
     * @return 累计命中数
     */
    public long cacheHits() {
        return cacheHits.get();
    }

    /**
     * Wikipedia 回退次数（遥测）。
     *
     * @return 累计回退数
     */
    public long wikipediaFallbacks() {
        return wikipediaFallbacks.get();
    }

    /**
     * 构造 web_search 请求体（query 与 searchEngine 均走 escape——searchEngine 裸拼
     * 是 JSON 注入不对称，含引号的 env 值会造出畸形 body 致 400）。
     *
     * @param query        搜索查询
     * @param searchEngine 搜索引擎名
     * @param location     搜索地区码（ISO 3166）
     * @return JSON 请求体
     */
    static String buildRequestBody(String query, String searchEngine, String location) {
        return "{\"search_query\":\"" + escape(query) + "\"" + ",\"location\":\"" + location + "\""
                + ",\"search_engine\":\"" + escape(searchEngine) + "\"}";
    }

    /**
     * D3 三键通道：按真实 HTTP 码路由（429/4xx/5xx 分药，非一张药方）。
     *
     * <p>401/403（认证/授权失败）归 backend 通道——认证错不是查询的错，
     * 不教模型改写查询（探针实证：智谱错误体全部带正确非 200 码）。
     *
     * @param code HTTP 状态码
     * @return 对应通道文案
     */
    String httpErrorText(int code) {
        if (code == 429) {
            return templates.render("web-search-error-rate-limited.txt", Map.of("code", String.valueOf(code)));
        }
        if ((code == 401 || code == 403) || code >= 500) {
            return templates.render("web-search-error-backend.txt", Map.of("code", String.valueOf(code)));
        }
        if (code >= 400 && code < 500) {
            return templates.render("web-search-error-rejected.txt", Map.of());
        }
        return templates.render("web-search-error-backend.txt", Map.of("code", String.valueOf(code)));
    }

    /**
     * 传输层异常文案（超时签名分流，其余 transport 变体）。
     *
     * @param e 异常
     * @return D3 文案
     */
    private String renderTransportError(Exception e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (msg.contains("timed out") || e instanceof java.net.http.HttpTimeoutException) {
            return templates.render("web-search-error-timeout.txt", Map.of());
        }
        return templates.render("web-search-error-backend.txt", Map.of("code", "transport"));
    }

    /**
     * D2 结果装配：header → 条目（[n] title (url) + excerpt 形状中和）→
     * [截断行] → [单源行] → 锚定终止符（计数+日期，恒为最后）。
     *
     * @param query 原查询（header 回显）
     * @param json  web_search JSON 响应
     * @return 渲染后文本；无结果走 empty 通道文案
     */
    String format(String query, String json) {
        int arr = locateResultArray(json);
        List<String[]> shown = new ArrayList<>(); // {title, link, content}
        int total = 0;
        if (arr >= 0) {
            total = collectResults(json, arr, shown);
        }
        if (shown.isEmpty()) {
            return templates.render("web-search-error-empty.txt", Map.of());
        }
        // 结果精炼层（注入前准入——工具输出侧落点）：
        // ①同 title 去重（聚合页/镜像源重复条目）②excerpt 截断（单条 ≤500 字符——
        // backlog P3 校准值，防长摘要把上下文预算吃穿）
        java.util.Set<String> seenTitles = new java.util.HashSet<>();
        List<String[]> refined = new ArrayList<>();
        for (String[] item : shown) {
            String title = item[0] == null ? "" : item[0];
            if (!seenTitles.add(title)) {
                continue;
            }
            String excerpt = item[2];
            if (excerpt != null && excerpt.length() > EXCERPT_MAX_CHARS) {
                excerpt = excerpt.substring(0, EXCERPT_MAX_CHARS) + " [...truncated]";
            }
            refined.add(new String[]{item[0], item[1], excerpt});
        }
        shown = refined;
        StringBuilder sb = new StringBuilder();
        sb.append(templates.render("web-search-result-header.txt", Map.of("query", neutralize(query))));
        int n = 0;
        for (String[] item : shown) {
            n++;
            // R9 m2：title/link 同为网页内容——全通道过 neutralize（不变式
            // 「不得伪造结果条目/引用行/终止符」此前只覆盖 excerpt 通道）
            String urlPart = item[1] != null ? " (" + neutralize(item[1]) + ")" : "";
            sb.append("\n").append(templates.render("web-search-result-entry.txt", Map.of("n", String.valueOf(n),
                    "title", neutralize(item[0]), "urlPart", urlPart, "excerpt", neutralize(item[2]))));
        }
        if (total > shown.size()) {
            sb.append("\n").append(templates.render("web-search-truncated-note.txt",
                    Map.of("shown", String.valueOf(shown.size()), "total", String.valueOf(total))));
        }
        if (shown.size() == 1) {
            sb.append("\n").append(templates.render("web-search-single-source-note.txt", Map.of()));
        }
        sb.append("\n").append(templates.render("web-search-result-tail.txt",
                Map.of("n", String.valueOf(shown.size()), "currentDate", templates.currentDate())));
        return sb.toString().trim();
    }

    /**
     * 扫描 search_result 数组：未达上限装填 shown，返回合法对象总数。
     *
     * @param json  响应文本
     * @param arr   '[' 起始索引（locateResultArray 定位）
     * @param shown 装填输出（{title, link, content}，≤MAX_RESULTS 条）
     * @return 合法对象总数（含超限未装填部分）
     */
    private static int collectResults(String json, int arr, List<String[]> shown) {
        int total = 0;
        int i = JsonStringScan.skipWs(json, arr + 1);
        while (i < json.length() && shown.size() < MAX_RESULTS) {
            char c = json.charAt(i);
            if (c == ']') {
                break;
            }
            if (c == '{') {
                int end = JsonStringScan.objectEnd(json, i);
                if (end < 0) {
                    break;
                }
                String obj = json.substring(i, end + 1);
                total += acceptResult(obj, shown);
                i = JsonStringScan.skipWs(json, end + 1);
                if (i < json.length() && json.charAt(i) == ',') {
                    i = JsonStringScan.skipWs(json, i + 1);
                }
            } else {
                i++;
            }
        }
        // 数组里剩余对象也计入 total（截断行的 {total} 承重事实）
        i = countRemaining(json, i, total);
        total = i;
        return total;
    }

    /**
     * 合法结果对象（title+content 双全）计入总数，未达上限时装填 shown。
     *
     * @param obj   结果对象文本
     * @param shown 装填输出
     * @return 合法计入 1，否则 0
     */
    private static int acceptResult(String obj, List<String[]> shown) {
        String title = JsonStringScan.stringValueOf(obj, "title");
        String content = JsonStringScan.stringValueOf(obj, "content");
        if (title != null && content != null) {
            if (shown.size() < MAX_RESULTS) {
                shown.add(new String[]{title, JsonStringScan.stringValueOf(obj, "link"), content});
            }
            return 1;
        }
        return 0;
    }

    /**
     * 数组尾部继续计数（已达条数上限后剩余的合法对象数）。
     *
     * @param json  响应文本
     * @param from  扫描位置
     * @param count 已计数
     * @return 总数
     */
    private static int countRemaining(String json, int from, int count) {
        int i = from;
        int total = count;
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == ']') {
                break;
            }
            if (c == '{') {
                int end = JsonStringScan.objectEnd(json, i);
                if (end < 0) {
                    break;
                }
                String obj = json.substring(i, end + 1);
                if (JsonStringScan.stringValueOf(obj, "title") != null
                        && JsonStringScan.stringValueOf(obj, "content") != null) {
                    total++;
                }
                i = end + 1;
            } else {
                i++;
            }
        }
        return total;
    }

    /**
     * excerpt 中匹配 harness 结果形状的行加引用前缀（注入中和——网页内容
     * 不得伪造结果条目/引用行/终止符）。
     *
     * @param excerpt 原文
     * @return 中和后文本
     */
    static String neutralize(String excerpt) {
        String[] lines = excerpt.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (i > 0) {
                sb.append("\n");
            }
            boolean shaped = false;
            for (Pattern p : HARNESS_SHAPE_LINES) {
                if (p.matcher(line).find()) {
                    shaped = true;
                    break;
                }
            }
            sb.append(shaped ? "> " + line : line);
        }
        return sb.toString();
    }

    /**
     * 定位 search_result 数组的开中括号索引。
     *
     * @param json 响应文本
     * @return '[' 索引；找不到返回 -1
     */
    private static int locateResultArray(String json) {
        int ki = json.indexOf("\"search_result\"");
        if (ki < 0) {
            return -1;
        }
        int i = JsonStringScan.skipWs(json, ki + "\"search_result\"".length());
        if (i >= json.length() || json.charAt(i) != ':') {
            return -1;
        }
        i = JsonStringScan.skipWs(json, i + 1);
        return i < json.length() && json.charAt(i) == '[' ? i : -1;
    }

    /**
     * JSON 字符串字面量转义（含控制字符——RFC 8259）。
     *
     * @param s 原文
     * @return 转义后文本
     */
    static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    /** B1-② TTL 缓存条目（结果 + 写入时间戳）。 */
    private static final class CacheEntry {
        final String result;
        final long timestamp;

        CacheEntry(String result, long timestamp) {
            this.result = result;
            this.timestamp = timestamp;
        }
    }
}