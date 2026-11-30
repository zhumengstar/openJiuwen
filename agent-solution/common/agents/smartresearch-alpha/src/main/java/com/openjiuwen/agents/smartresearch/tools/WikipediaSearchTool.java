/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * Wikipedia 搜索工具——opensearch 找标题 + summary 取摘要。
 *
 * <p>两步查询：① opensearch 定位文章 ② REST summary 获取正文摘要。
 * 搜索质量远超 DDG Instant Answer；需代理（GFW）——SEARCH_PROXY_HOST 环境变量。
 *
 * <p><b>限流纪律（实测）</b>：en.wikipedia.org 对 <b>检索</b> 端点
 * （opensearch 与 {@code w/rest.php/v1/search}）施加每 IP 突发预算，超限返回
 * {@code 429 + retry-after: 21}（{@code x-envoy-ratelimited: true}）。
 * 触发条件是<b>并发突发</b>而非速率：实测 5 连发全 429、1.5s 间隔连发仍全 429，
 * 而入窗后连宽松间隔也照拒——故治本是「不发突发」（串行闸），退避只是入窗后的恢复。
 *
 * <p><b>两级端点都过闸</b>。{@code /api/rest_v1/page/summary} 曾被认为「不限流」，
 * 但那条证据是<b>顺序单发</b>（连打 10 次全 200），而本限流的触发维度恰恰是<b>并发</b>
 * ——用顺序探测去证并发安全是测错了轴，故该豁免<b>未被证实</b>。更实际的顾虑是：
 * 摘要请求若不过闸，K 个并发工具调用会同时发出摘要请求；一旦它们同时吃 429，
 * 就退化成「各自睡同一个 Retry-After 后同时醒来重打」——正是本类注释反复警告的
 * 风暴形态。所以摘要请求同样过闸（代价是闸内两次请求，收益是进程内对
 * en.wikipedia.org 的<b>在途请求数恒为 1</b>）。
 *
 * <p>原实现把 429 当终态交给模型，而文案又让人「retry the same query」——
 * agent 并发工具调用同时打爆预算后陷入热重试。修复前实测（按
 * {@code Tool result: } <b>事件</b>计数）：
 * <b>398 个工具结果 = 341 transport error + 32 成功检索 + 3 未找到条目 + 22 文件工具</b>
 * —— 即 <b>86% 的工具结果（341/398）是 transport error</b>，而报告仍照常产出（模型凭记忆写），
 * 所以「报告非空」根本发现不了这一失败局面。
 *
 * <p><b>度量口径警告（实测）</b>：同一份日志里子串计数会报出
 * 「8483 次 transport error、8501 条 429」，比事件数虚高约 <b>25 倍</b>——
 * 因为错误文本进了消息历史，而框架在<b>每次</b>后续 LLM 请求前重打全表。
 * 且曾据「{@code Tool result: } 后紧跟 {@code query=} 键」的 grep 模式报「0 次成功检索」，那纯属度量缺陷：
 * 工具返回值是 {@code Map.of(query, result)} 而 {@code Map.of} 的迭代顺序
 * <b>每个 JVM 随机</b>（进程内固定、跨进程随机），该模式在「result 在前」的 JVM 里恒为 0，
 * 于是把 32 次成功读成 0。<b>结论：判断检索是否落地要读 {@link #successfulSearches()}
 * 计数器，不要 grep 日志文本的形状。</b>
 *
 * <p>修法：<b>Wikipedia 请求进程内串行 + 最小间隔 + 按 Retry-After 有界退避</b>，
 * 把「失败」换成「等待」，并暴露 {@link #successfulSearches()} /
 * {@link #rateLimitedResponses()} 遥测供下游断言「检索真落地」。
 * 重试耗尽后仍返回 {@code {"error":"http NNN"}} 这一<b>形状</b>（下游
 * {@link #routeTransportError} 据此识别）；其中 429 的<b>建议文案</b>已改为
 * 「先做别的、稍后再试」，不再是热重试文案。
 *
 * <p><b>实测（4 格 real-LLM e2e）</b>：修复后 0 transport error、
 * 0 次 429 耗尽，4/4 格绿。
 *
 * <p><b>来源与收敛计划</b>：本类源自 {@code agent-core-ext-react-rails} 的
 * {@code loopforest.search.WikipediaSearchTool}。上游已部分合入同款机制（间隔闸 /
 * 有界退避 / 实例级遥测）——本副本与上游的<b>真实剩余差异</b>：① 进程级**静态**计数器
 * （e2e 按增量断言的口径；上游是实例级）；② <b>SOURCES_KEY 结构化契约</b>与
 * {@code Source:} 文本投影——上游返回面不含任何可归档 URL，直接换上游会让
 * WfdPinRail 归档恒空、引用证据门只剩逃生门（**最不可平替的一项**）；③ 形状守卫族
 * 与「在途恒为 1」的闸语义（上游间隔闸不覆盖请求本身）。装配走
 * {@code LoopForestSuite} 的公开钩子 {@code searchEnabled(false)} +
 * {@code extraTool(...)}，不修改 react-rails。
 * 收敛条件：上游同时补齐 ①静态计数器口径与 ②sources 契约后，才可删除本副本、
 * 改回引用上游（类名与包内 API 刻意保持一致）。③（闸语义/形状守卫）**不构成删除
 * 前提**——收敛时接受其回归风险的裁决依据：上游间隔闸已串行化请求开始时刻（防
 * 并发突发的主体面），残余差异（在途可 >1）由 e2e 的 transportErrors==0 断言
 * 事后兜底；此裁决须在删除 MR 中显式重申。
 * 随本类复制的还有包级私有的 {@link JsonStringScan}。
 *
 * @since 2026-08
 */
public class WikipediaSearchTool extends Tool {
    /** 工具名——ToolCard 的 id/name 与 agent 侧引用共用的统一标识。 */
    public static final String TOOL_NAME = "web_search";

    /**
     * 结果 Map 里的结构化来源键：{@code List<String>} 规范 URL。这是检索工具与会话级引用门之间的
     * <b>契约</b>——门优先读它，不再从散文里抓 URL；模型面文本（{@code result}）是它的投影。
     * 结构化字段是契约、文本是投影，方向不能反（否则换一个不在文本里带 URL 的后端，门就静默失效）。
     */
    public static final String SOURCES_KEY = "sources";

    /** 检索端点基底（生产值；测试注入本地 stub 时替换）。 */
    static final String WIKI_API_BASE = "https://en.wikipedia.org/w/api.php?action=opensearch";

    /** 摘要端点基底（生产值；同上）。 */
    static final String WIKI_REST_BASE = "https://en.wikipedia.org/api/rest_v1/page/summary/";

    /** 条目规范 URL 前缀——交付给模型的 {@code Source:} 行用它拼出可引用、可归档的来源链接。 */
    static final String WIKI_ARTICLE_BASE = "https://en.wikipedia.org/wiki/";

    /** 日志——限流/重试路径必须留痕，否则「卡住 vs 慢 vs 死」在日志上不可分辨。 */
    private static final System.Logger LOG = System.getLogger(WikipediaSearchTool.class.getName());

    /** 串行闸：同一进程内的 Wikipedia 请求排队，避免并发打爆突发预算。 */
    private static final RequestGate REQUEST_GATE = new RequestGate(1200L);

    /** 成功取回正文摘要的次数（遥测——下游据此断言「检索真落地」）。 */
    private static final java.util.concurrent.atomic.AtomicLong SEARCHES_OK =
            new java.util.concurrent.atomic.AtomicLong();

    /** 观测到的 429 响应次数（遥测——>0 说明闸外仍有突发或预算被他人耗尽）。 */
    private static final java.util.concurrent.atomic.AtomicLong RATE_LIMITED =
            new java.util.concurrent.atomic.AtomicLong();

    /** 交付给模型的终态检索失败次数（429 耗尽 / 网络异常 / 中断）——遥测，>0 即检索真的失败了。 */
    private static final java.util.concurrent.atomic.AtomicLong TRANSPORT_ERRORS =
            new java.util.concurrent.atomic.AtomicLong();

    /** 「HTTP 200 但响应体不是 opensearch 载荷」的次数（代理劫持页/空体/截断）——单列，不与前者混算。 */
    private static final java.util.concurrent.atomic.AtomicLong UNPARSEABLE =
            new java.util.concurrent.atomic.AtomicLong();

    /** 单次 httpGet 的最大尝试次数（首次 + 重试）。 */
    private static final int MAX_ATTEMPTS = 3;

    /** 退避上限（毫秒）——防止异常大的 Retry-After 拖爆外层 LLM 调用超时。 */
    private static final long MAX_BACKOFF_MS = 30_000L;

    /** 退避下限（毫秒）——0/负值不得变成空转或（经溢出）超长睡眠。 */
    private static final long MIN_BACKOFF_MS = 1_000L;

    /** 无 Retry-After 头（或非法头）的 429 缺省退避（毫秒）。 */
    private static final long DEFAULT_BACKOFF_MS = 5_000L;

    private final HttpClient httpClient;

    /** 检索端点基底（可注入——测试指向本地 stub）。 */
    private final String searchBase;

    /** 摘要端点基底（可注入——测试指向本地 stub）。 */
    private final String summaryBase;

    /**
     * 构造搜索工具（生产端点 + 代理设置见类级 SEARCH_PROXY_HOST 说明）。
     */
    public WikipediaSearchTool() {
        this(WIKI_API_BASE, WIKI_REST_BASE);
    }

    /**
     * 端点可注入构造（测试用——指向本地 stub server 才能在无网络下承重测闸）。
     *
     * @param searchBase 检索端点基底
     * @param summaryBase 摘要端点基底
     */
    WikipediaSearchTool(final String searchBase, final String summaryBase) {
        super(ToolCard.builder().id(TOOL_NAME).name(TOOL_NAME).description("Search Wikipedia for factual information. "
                + "Input a search query (short keywords work best, "
                + "e.g. 'Guido van Rossum' not 'who created Python'). " + "Returns matching articles with summaries.")
                .inputParams(Map.of("type", "object", "properties",
                        Map.of("query",
                                Map.of("type", "string", "description", "Search keywords (2-5 words works best)")),
                        "required", List.of("query")))
                .build());
        this.searchBase = searchBase;
        this.summaryBase = summaryBase;
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15));
        String proxyHost = System.getenv("SEARCH_PROXY_HOST");
        if (proxyHost != null && !proxyHost.isBlank()) {
            builder.proxy(ProxySelector.of(new InetSocketAddress(proxyHost, proxyPort())));
        }
        this.httpClient = builder.build();
    }

    /**
     * 累计成功取回摘要的次数（进程级）。
     *
     * <p>承重用：e2e 在每格前后取差值断言「≥1」——检索全灭时该值为 0，而报告照样产出，
     * 只看「报告非空」查不出来；grep 日志文本也不行（见类级「度量口径警告」）。
     *
     * <p><b>但它单独不具判别性</b>：修复前的故障局面同样有
     * <b>32 次成功</b>，所以「≥1」在故障下照样绿。真正区分修复前后的是
     * {@link #transportErrors()} 增量 == 0（实测 341 → 0），本类两个计数器须<b>配对使用</b>。
     *
     * <p><b>语义更正</b>：原先在 {@code extractSummary} **之前**自增，于是
     * 「摘要端点返回 200 但载荷没有 extract/description」也被计成一次成功检索——名不副实。
     * 现在改为**先验内容再自增**（见 {@link #hasSummaryContent}）。
     *
     * <p><b>精确语义（勿夸大）</b>：该计数等价于「{@code extract} 或 {@code description}
     * **至少一个非空白**」。注意它**不等于**「拿到了正文摘要」——只有 {@code description}
     * 时交付文本是 {@code Title: …\nType: …}（**没有 Summary 行**），仍计入本计数。
     * 这与判据的用途一致（区分「有可用内容」与「什么都没有」），但不要把读数读成「都有摘要」。
     *
     * @return 成功取回摘要的累计次数
     */
    public static long successfulSearches() {
        return SEARCHES_OK.get();
    }

    /**
     * 累计观测到的 429 响应次数（进程级）。
     *
     * @return 429 次数
     */
    public static long rateLimitedResponses() {
        return RATE_LIMITED.get();
    }

    /**
     * 累计<b>交付给模型</b>的终态 transport 错误次数（进程级）。
     *
     * <p>判别性：这是「检索真的失败了」的直接观测。修复前风暴单格实测 <b>341</b> 次，
     * 修复后 4 格全 <b>0</b> 次——所以 e2e 断言「增量 == 0」<b>能区分修复前后</b>，
     * 而 {@link #successfulSearches()} 增量「≥1」<b>不能</b>（修复前的故障局面同样有 32 次成功，
     * 那个阈值在故障下照样绿）。
     *
     * <p>计数点在「失败文本真的要返回给调用方」的**全部四条**路径，<b>不是</b>每次尝试
     * ——否则计数会随重试次数膨胀，失去判别力。四条**每条都有独立的 mutation-RED 锁**
     * （①③ 一度零覆盖却被记成「已锁定」= 假承重，已补齐）：
     * <ol>
     *   <li>{@code searchAndSummarize} 里检索端点的 {@code routeTransportError} 早返回
     *       ——锁：{@code exhaustedSearchEndpointIsCountedAsDeliveredFailure}</li>
     *   <li>同上、摘要端点的早返回 ——锁：{@code summaryFailureDoesNotCountAsSuccessfulRetrieval}</li>
     *   <li>{@code invoke} 的 {@code InterruptedException} 分支（"search interrupted"）
     *       ——锁：{@code interruptedRetrievalIsCountedAndDelivered}</li>
     *   <li>{@code invoke} 的 {@code Exception} 分支（"search failed: …"，即网络级失败）
     *       ——锁：{@code networkFailureIsCountedAsDeliveredFailure}</li>
     * </ol>
     *
     * <p><b>不包含</b>「HTTP 200 但载荷不可解析」——那一类单列在
     * {@link #unparseableResponses()}（理由见该处：先测发生率再决定是否并入判据）。
     *
     * <p><b>为什么必须有后两条</b>（防假承重）：初版只在 1/2 计数，
     * 于是「每次检索都抛 IOException（连接被拒/TLS 失败/超时）」这一路——失败文本照样
     * 交付给模型、报告照样凭记忆产出——却<b>一次都不计入</b>，e2e 的 {@code == 0} 断言
     * 会<b>照样绿</b>。那正是本类要治的「失败路径对度量不可见」的同款缺陷，只是换到了网络层。
     *
     * @return 已交付的检索失败累计次数
     */
    public static long transportErrors() {
        return TRANSPORT_ERRORS.get();
    }

    /**
     * 累计「HTTP 200 但响应体不是 opensearch 载荷」的次数（进程级）。
     *
     * <p><b>为什么要单列</b>：{@code extractFirstTitle}
     * 把<b>五类</b>互不相同的情形压成同一个 {@code Optional.empty()}——「不是数组」「JSON 畸形」
     * 「没有 titles 数组」「titles 数组里没有字符串」以及<b>合法的零结果</b>——调用方于是把
     * <b>全部五类</b>都交付成「No Wikipedia articles found …（try shorter keywords）」。
     * 但前四类是<b>传输/中间盒故障</b>（代理劫持页、空体、截断），给模型的却是「换个短关键词再搜」
     * ——<b>与 429 风暴那条「retry the same query」同款误导性建议</b>（本类要治的病根），
     * 且两个计数器都不动 ⇒ 对 e2e 的唯一判别量不可见。
     *
     * <p><b>为什么不并入 {@link #transportErrors()}</b>：并入会让「判别量 == 0」这个判据
     * 把一种<b>此前不可见</b>的情形变成 run 失败，而我们对它的真实发生率<b>尚无测量</b>。
     * 故先单列并打印（下一轮 run 即可读出发生率），测得为 0 后可提升为断言。
     *
     * @return 200 但载荷不可解析的累计次数
     */
    public static long unparseableResponses() {
        return UNPARSEABLE.get();
    }

    /**
     * 解析代理端口，非法值 fail-fast 且报错点名变量（原先 {@code Integer.parseInt}
     * 对 blank/非数字直接抛 {@code NumberFormatException}，且不提是哪个变量；
     * {@code InetSocketAddress} 对越界端口抛 {@code IllegalArgumentException}）。
     *
     * @return 代理端口（1..65535）
     */
    private static int proxyPort() {
        String raw = System.getenv().getOrDefault("SEARCH_PROXY_PORT", "7897");
        int port;
        try {
            port = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                    "SEARCH_PROXY_PORT 不是合法整数: '" + raw.trim() + "'（0..65535）", e);
        }
        if (port < 1 || port > 65535) {
            throw new IllegalStateException("SEARCH_PROXY_PORT 越界: " + port + "（1..65535）");
        }
        return port;
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
        // 与文件四件套同口径：instanceof 判型取值——String.valueOf 会把 null 值物化为
        // 字面 "null" 照常检索（浪费一次限流闸配额），非字符串类型也被静默字符串化。
        Object raw = args.get("query");
        String query = raw instanceof String s ? s : "";
        if (query.isBlank()) {
            return Map.of("error", "query is required", SOURCES_KEY, List.of());
        }
        try {
            SearchOutcome outcome = searchAndSummarize(query);
            return Map.of("query", query, "result", outcome.text(), SOURCES_KEY, outcome.sources());
        } catch (InterruptedException e) {
            // 不恢复中断标志（编码规约 G.CON.10 禁止 Thread.interrupt）；中断作为一次交付失败计数并返回。
            TRANSPORT_ERRORS.incrementAndGet();
            return Map.of("error", "search interrupted", SOURCES_KEY, List.of());
        } catch (Exception e) {
            // 网络级失败（IOException/ConnectException/TLS…）也**交付给模型**了失败文本，
            // 必须计入——否则 e2e 的 transportErrors()==0 会在「每次检索都抛异常」时照样绿
            // （这正是本类要治的「失败路径对度量不可见」同款缺陷）。
            // 失败路径同样履行 sources 契约（空列表，不编造）：结果里没有该键会让归档 rail
            // 走文本回退并落 [srpin] scrape——把本工具的失败误记成「有工具未履约」。
            TRANSPORT_ERRORS.incrementAndGet();
            return Map.of("error", "search failed: " + e.getMessage(), SOURCES_KEY, List.of());
        }
    }

    @Override
    public java.util.Iterator<Object> stream(Map<String, Object> args, Map<String, Object> kwargs) throws Exception {
        return List.of((Object) invoke(args, kwargs)).iterator();
    }

    /**
     * 一次检索的交付：模型面文本 + 结构化来源（文本是来源的投影）。
     *
     * @param text 交付给模型的文本
     * @param sources 规范 URL 列表（失败路径为空列表，不编造）
     */
    record SearchOutcome(String text, List<String> sources) {
        static SearchOutcome failure(final String text) {
            return new SearchOutcome(text, List.of());
        }
    }

    private SearchOutcome searchAndSummarize(String query) throws Exception {
        // Step 1: opensearch 找标题——检索端点受限流预算约束，走串行闸
        String searchUrl = searchBase + "&search="
                + URLEncoder.encode(query, StandardCharsets.UTF_8) + "&format=json&limit=3";
        String searchBody = httpGet(searchUrl);
        Optional<String> transportError = routeTransportError(searchBody);
        if (transportError.isPresent()) {
            TRANSPORT_ERRORS.incrementAndGet();
            return SearchOutcome.failure(transportError.get());
        }
        Optional<String> firstTitle = extractFirstTitle(searchBody);
        if (firstTitle.isEmpty()) {
            // 五类情形里只有「合法零结果」才该给「换个短关键词」的建议；其余四类是传输/中间盒
            // 故障（代理劫持页、空体、截断），给「换关键词」是**同款误导性建议**（见
            // unparseableResponses 的 javadoc）。故先分形状，再给药方。
            if (!isOpensearchPayload(searchBody)) {
                UNPARSEABLE.incrementAndGet();
                return SearchOutcome.failure("{\"error\":\"http 200 but body is not an opensearch payload\"}");
            }
            if (!zeroResultIsWellFormed(searchBody)) {
                // 前缀保持型截断：opensearch 前缀形状在（isOpensearchPayload 过）、但 titles
                // 首元素字符串未闭合（extractFirstTitle 空）——不是零结果，是断在半路的载荷
                UNPARSEABLE.incrementAndGet();
                return SearchOutcome.failure("{\"error\":\"http 200 but body is a truncated opensearch payload\"}");
            }
            return SearchOutcome.failure("No Wikipedia articles found for: " + query + " (try shorter keywords)");
        }
        // Step 2: 获取摘要——同过闸（见类级：摘要「不限流」只有顺序证据，而触发维度是并发）
        String title = firstTitle.orElseThrow();
        String summaryUrl = summaryBase
                + URLEncoder.encode(title.replace(" ", "_"), StandardCharsets.UTF_8);
        String summaryBody = httpGet(summaryUrl);
        Optional<String> step2Error = routeTransportError(summaryBody);
        if (step2Error.isPresent()) {
            TRANSPORT_ERRORS.incrementAndGet();
            return SearchOutcome.failure(step2Error.get());
        }
        // 第二步也要形状守卫（第一次只补了**第一步** —— 那就是「半成品防线」）。
        // 同一族问题：`extractSummary` 在缺 extract/description 时仍会交付**看似正常的裸标题**
        // （"Title: X"），而 `SEARCHES_OK` 若在此前自增就等于把「200 但是中间盒/空体」**计成一次成功检索**
        // —— 又一条「失败对度量不可见」。故先验载荷真有内容，再计数、再交付。
        if (!hasSummaryContent(summaryBody)) {
            UNPARSEABLE.incrementAndGet();
            return SearchOutcome.failure("{\"error\":\"http 200 but summary payload has no content\"}");
        }
        SEARCHES_OK.incrementAndGet();
        return new SearchOutcome(extractSummary(summaryBody, title), List.of(articleUrl(title)));
    }

    /**
     * 摘要载荷里**是否真有内容**（{@code extract} 或 {@code description} 至少一个**非空白**）。
     *
     * <p>边界如实说明：判据是 {@link String#isBlank()}，它按 {@code Character.isWhitespace}
     * 定义空白，故 NBSP（U+00A0）、省略号、单个句点这类「视觉上空、字面非空」的值会通过。
     * 真端点实测（{@code Category:Physics} / {@code Talk:Main_Page} / {@code Wikipedia:Sandbox}
     * 三个 no-extract 页）返回的都是 {@code "extract":""}，不是上述占位符，故判据不再收紧——
     * 若将来观测到占位符形态，应改为「至少含一个 {@code Character.isLetterOrDigit}」并加对照用例。
     *
     * <p>与 {@link #isOpensearchPayload} 同族、用在同一根链条的**第二步**：把
     * 「200 但载荷不可用」从「合法摘要」里分出来。没有它时 {@code extractSummary} 会交付
     * 一个只有 {@code Title:} 的裸标题，而调用方无从分辨那到底是「摘要端点坏了」还是「真没摘要」。
     *
     * @param json 摘要端点响应体
     * @return 含可用内容则 true
     */
    static boolean hasSummaryContent(final String json) {
        // 修正：原先只判 `!= null`，于是 `"extract":""`（空串）也**通过**守卫、
        // SEARCHES_OK 照样 +1，而交付给模型的文本是**空的 `Summary:` 行**（短标题时更字面写着
        // `No summary available for: X`）—— 判据名（成功取回**有内容的**摘要）与事实相反。
        // 这不是理论边界：实测真端点 `/page/summary/Category%3APhysics` 等就返回 `"extract":""`。
        // 改为**非空白**判定（`isBlank()` 同时盖住 null 与纯空白）。
        String extract = JsonStringScan.stringValueOf(json, "extract");
        if (extract != null && !extract.isBlank()) {
            return true;
        }
        String description = JsonStringScan.stringValueOf(json, "description");
        return description != null && !description.isBlank();
    }

    /**
     * 路由搜索响应（transport error 全链交付——两步请求的非 200 都走
     * 模型可见 transport 文案，不再静默降级为裸标题/假无结果）。
     *
     * <p>G.MET.06 处置：缺省返回值 null→{@link Optional}（缺失语义不再用 null 表达）。
     *
     * @param body HTTP 响应体（可能是正常 JSON / error JSON / null）
     * @return 模型可见的路由结果文本；无 transport 错误返回 {@link Optional#empty()}
     */
    static Optional<String> routeTransportError(String body) {
        if (body == null || !body.startsWith("{\"error\"")) {
            return Optional.empty();
        }
        // 分药：429 不能劝「立刻重试同一查询」——那正是风暴文案（旧实现对
        // 429/403/503 一张药方）。限流档对齐同包兄弟工具 ZhipuWebSearchTool 的
        // web-search-error-rate-limited.txt 口径：先做别的、稍后再试一次、
        // 仍失败就用已有材料收束并声明缺口。
        String advice = body.contains("http 429")
                ? " — rate limited; continue with other steps first, then retry this same"
                        + " query once later; if it still fails, finish with what you already"
                        + " have and state what is missing."
                : " — do NOT shorten keywords; retry the same query or switch source.";
        return Optional.of("Wikipedia search transport error: " + body + advice);
    }

    /**
     * 发起 GET——整段（限频等待 + 请求 + 退避重试）都在闸内。
     *
     * <p>退避若放在闸外，并发线程会各自睡同一个 Retry-After 后同时醒来重打，风暴照旧。
     * 串行化让 429 变成排队，收益是进程内对 en.wikipedia.org 的在途请求数恒为 1。
     *
     * <p><b>代价要说准</b>：睡眠在闸内（持锁），故一次 429 头阻后续调用的时长是
     * <b>至多 2 个退避窗口</b>（{@code MAX_ATTEMPTS=3} ⇒ attempt 1、2 各睡一次，
     * 各 ≤ {@code MAX_BACKOFF_MS}=30s），再加 3 次尝试各自的 15s 请求超时
     * ⇒ 单次 {@code httpGet} <b>最坏 ≈105s 全程持锁</b>；而一次工具调用含两次
     * {@code httpGet}（检索 + 摘要）⇒ <b>最坏 ≈212s</b>，K 路并发时队尾等 (K−1)×该值。
     * 睡眠时长由端点给的 {@code retry-after} 决定（实测 Wikipedia 自己就会发
     * 27s/≥30s 的头），故这是<b>远端可控的本地持锁时长</b>。
     * 闸只保证「不并发」，<b>不给排队上界</b>（{@code lockInterruptibly} 只让等待可取消）。
     * 已知并挂账：改法（给出单次调用总预算，或用 {@code min(backoff, deadline−now)} 夹逼）
     * 会改变 real-LLM 实验的行为，须先经裁决——<b>切勿</b>图省事把睡眠挪到闸外，
     * 那正是本类要治的风暴（见类级注释）。
     *
     * @param url 目标 URL
     * @return 响应体原文，或 {@code {"error":"http NNN"}} 形态的 transport 错误
     * @throws Exception 网络/中断异常
     */
    private String httpGet(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder().uri(URI.create(url))
                .header("User-Agent", "graph-loop-e2e/1.0 (research)").header("Accept", "application/json")
                .timeout(Duration.ofSeconds(15)).GET().build();
        return REQUEST_GATE.run(() -> sendWithRetry(request));
    }

    /**
     * 发送请求并对 429 做有界退避重试。
     *
     * @param request 已构造的请求
     * @return 响应体原文，或 transport 错误文案
     * @throws Exception 网络/中断异常
     */
    private String sendWithRetry(HttpRequest request) throws Exception {
        for (int attempt = 1; ; attempt++) {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                return response.body();
            }
            if (response.statusCode() == 429) {
                RATE_LIMITED.incrementAndGet();
                if (attempt < MAX_ATTEMPTS) {
                    // 429 是「等一下」不是「失败」——按 Retry-After 退避后重试。
                    long backoff = backoffMillis(response.headers().firstValue("retry-after").orElse(null));
                    int nextAttempt = attempt + 1;
                    LOG.log(System.Logger.Level.INFO, () -> "Wikipedia 429，退避 " + backoff
                            + "ms 后第 " + nextAttempt + " 次尝试: " + request.uri());
                    Thread.sleep(backoff);
                    continue;
                }
                LOG.log(System.Logger.Level.WARNING, () -> "Wikipedia 429 重试耗尽（" + MAX_ATTEMPTS
                        + " 次）: " + request.uri());
            } else {
                LOG.log(System.Logger.Level.WARNING, () -> "Wikipedia 非 200: " + response.statusCode()
                        + " " + request.uri());
            }
            // 非 200 显式 error（旧写法静默吞成 "{}" 被下游读作
            // "无结果，建议缩短关键词"——传输失败与真无结果语义分离，对齐 Zhipu 分药）
            return "{\"error\":\"http " + response.statusCode() + "\"}";
        }
    }

    /**
     * 进程内串行限频闸——把 Wikipedia 请求排队。
     *
     * <p>为什么需要它（实测）：429 惩罚窗口由<b>并发突发</b>触发，
     * 一旦进入该窗口 {@code retry-after: 21} 期间连宽松间隔的请求也照拒
     * （实测：窗口内 10 连打全 429，1.5s 间隔仍是 429；而窗口外的顺序请求
     * 即使 0 间隔也全通——故触发维度是<b>并发突发</b>，不是速率）。
     * 所以治本是「不发突发」，退避重试只是进入窗口后的恢复路径。
     *
     * <p>注意间隔的<b>真实语义</b>：{@code lastAtNs} 在 action <b>结束后</b>打点，
     * 故保证的是「上次结束 + minInterval」，相邻两次<b>开始</b>的实际间隔 =
     * minInterval + 上次耗时（正常 3s 的 opensearch ⇒ 约 4.2s 一次）。这不是上限，
     * 是下限——慢操作会把后续调用一起推后。
     *
     * <p>用 {@link java.util.concurrent.locks.ReentrantLock} 而非
     * {@code synchronized}：monitor 的<b>入口等待不可中断</b>（JLS），排队线程一旦
     * 被取消也只能等拿到锁再发出请求（最坏 ≈212s：见 {@code httpGet} 的持锁算式），
     * 操作者唯一的杠杆是 kill -9；{@code lockInterruptibly()} 让排队可被取消。
     * 承重（各自独立、剥→RED）：剥掉互斥 →
     * {@code WikipediaSearchToolWiringTest#concurrentSearchesDoNotOverlap} RED；
     * 剥掉间隔睡眠 → {@code WikipediaSearchToolRateLimitTest#gateSpacesConsecutiveCallers}
     * 与 {@code WikipediaSearchToolWiringTest#concurrentSearchesDoNotOverlap} 的间隔断言 RED。
     *
     * @since 2026-09
     */
    static final class RequestGate {
        /** 闸本体——可中断锁（见类级说明：monitor 入口等待不可中断）。 */
        private final java.util.concurrent.locks.ReentrantLock lock =
                new java.util.concurrent.locks.ReentrantLock();

        /** 两次通过之间的最小间隔（毫秒）。 */
        private final long minIntervalMs;

        /** 上次通过时刻（纳秒，单调钟）——受 {@link #lock} 保护。 */
        private long lastAtNs;

        /**
         * 构造闸。
         *
         * @param minIntervalMs 两次通过之间的最小间隔（毫秒，1..3600000）
         */
        RequestGate(final long minIntervalMs) {
            if (minIntervalMs < 1L || minIntervalMs > 3_600_000L) {
                // 原先静默接受 0/负值 → 限流被无声关掉（无日志）；超界还会在
                // minIntervalMs * 1_000_000L 处溢出，夹逼在乘法之后已来不及。
                throw new IllegalArgumentException("minIntervalMs 越界（1..3600000）: " + minIntervalMs);
            }
            this.minIntervalMs = minIntervalMs;
        }

        /**
         * 串行执行 {@code action}，并保证与上一次执行的间隔不小于
         * {@code minIntervalMs}。
         *
         * @param action 待执行动作
         * @param <T> 返回值类型
         * @return {@code action} 的返回值
         * @throws Exception {@code action} 抛出的异常（含排队等待期间的中断）
         */
        <T> T run(final Callable<T> action) throws Exception {
            lock.lockInterruptibly();
            boolean actionStarted = false;
            try {
                // 单调钟（nanoTime）——currentTimeMillis 会被 NTP 回拨，回拨会让 waitMs 虚增。
                // 防御性夹逼：nanoTime 单调 ⇒ 正常路径下 waitMs ≤ minIntervalMs 恒成立，
                // 该分支只在时钟回绕时可达。真正的放大器是上面说的「间隔含上次耗时」。
                long waitMs = (lastAtNs + minIntervalMs * 1_000_000L - System.nanoTime()) / 1_000_000L;
                if (waitMs > minIntervalMs) {
                    waitMs = minIntervalMs;
                }
                if (waitMs > 0) {
                    Thread.sleep(waitMs);
                }
                actionStarted = true;
                return action.call();
            } finally {
                if (actionStarted) {
                    lastAtNs = System.nanoTime();
                }
                lock.unlock();
            }
        }
    }

    /**
     * 解析 Retry-After 头为退避毫秒数（秒数形式；缺失/非法走缺省；结果<b>全定义</b>地
     * 落在 [{@value #MIN_BACKOFF_MS}, {@value #MAX_BACKOFF_MS}]）。
     *
     * <p>夹逼必须在<b>乘法之前</b>完成，且必须对<b>两侧</b>夹：
     * <ul>
     *   <li>先乘后夹：{@code Long.parseLong} 接受 {@code Long.MAX_VALUE} 量级输入，
     *       {@code 18446744073709552 * 1000} 回绕成 384ms——本该夹到 30s 上限反而
     *       变成最短退避；</li>
     *   <li>只夹上侧：大<b>负</b>数（如 {@code -9223372036854776}）乘 1000 回绕成
     *       <b>正</b>的 9.2e18ms，> 1000 故两侧 Math.max/min 都不拦 —— 会变成
     *       约 2.9 亿年的 {@code Thread.sleep}，且发生在闸内（持锁）。</li>
     * </ul>
     *
     * <p>诚实边界：RFC 7231 允许 {@code Retry-After} 用 HTTP-date 形式，本实现按非数字
     * 走缺省 5s；实测 Wikipedia 现场用的是秒数形式（{@code retry-after: 21}），
     * date 形式若出现会退避不足，未覆盖。
     *
     * @param retryAfter Retry-After 头原文（可为 null）
     * @return 退避毫秒，恒在 [1000, 30000]
     */
    static long backoffMillis(String retryAfter) {
        long seconds = DEFAULT_BACKOFF_MS / 1000L;
        if (retryAfter != null) {
            try {
                seconds = Long.parseLong(retryAfter.trim());
            } catch (NumberFormatException e) {
                seconds = DEFAULT_BACKOFF_MS / 1000L;
            }
        }
        long maxSeconds = MAX_BACKOFF_MS / 1000L;
        long minSeconds = MIN_BACKOFF_MS / 1000L;
        if (seconds > maxSeconds) {
            return MAX_BACKOFF_MS;
        }
        if (seconds < minSeconds) {
            return MIN_BACKOFF_MS;
        }
        return seconds * 1000L;
    }

    /**
     * 响应体**结构上**是不是一个 opensearch 载荷（{@code [query, [titles], [descs], [urls]]}）。
     *
     * <p>与 {@link #extractFirstTitle} 的分工：后者把「结构畸形」与「合法但零结果」都返回
     * {@code Optional.empty()}；本方法只回答「结构对不对」，用来把<b>中间盒故障</b>从
     * <b>真·无此条目</b>里分出来——两者对模型的正确建议完全不同（前者该说传输有问题，
     * 后者才该说换个关键词）。titles 数组允许为空（那是合法零结果）。
     *
     * @param body 响应体
     * @return 结构上是 opensearch 载荷则 true
     */
    static boolean isOpensearchPayload(final String body) {
        return titlesArrayOpen(body) >= 0;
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
        int i = titlesArrayOpen(body);
        if (i < 0) {
            return Optional.empty();
        }
        i = JsonStringScan.skipWs(body, i);
        if (i >= body.length() || body.charAt(i) != '"') {
            return Optional.empty();
        }
        return JsonStringScan.decode(body, i).map(JsonStringScan.Decoded::value);
    }

    /**
     * {@code extractFirstTitle} 为空时的二分：titles 数组是**闭合的空数组且其后 descs/
     * urls 数组与外层括号完整**（合法零结果）还是**截断/畸形**。
     *
     * <p>与 {@link #extractFirstTitle} 共用 {@link #titlesArrayOpen} 的同一段游走。终点
     * 判据分两层：① titles 首位是 {@code ]}（真端点无此条目的形态）；② 其后剩余形状
     * {@code ,[],[],]} 完整（字符串感知 + 嵌套感知）——只看 titles 闭括号会把断在
     * 空 titles 之后的载荷（{@code ["q",[]}）也误判成合法零结果，对 UNPARSEABLE 不可见。
     *
     * @param body opensearch JSON 响应
     * @return true = 完整闭合的空 titles（合法零结果）；false = 截断/畸形（走 unparseable）
     */
    static boolean zeroResultIsWellFormed(String body) {
        int i = titlesArrayOpen(body);
        if (i < 0) {
            return false;
        }
        i = JsonStringScan.skipWs(body, i);
        if (i >= body.length() || body.charAt(i) != ']') {
            return false;   // 非空 titles（含未闭合的首标题串）——extractFirstTitle 空即截断
        }
        // 剩余形状：, <descs 数组> , <urls 数组> ] 尾
        // expect 返回命中字符的<b>位</b>；expectArray 的起点在分隔符之后一位
        int rest = expect(body, i + 1, ',');
        if (rest < 0) {
            return false;
        }
        int descs = expectArray(body, rest + 1);
        if (descs < 0) {
            return false;
        }
        rest = expect(body, descs, ',');
        if (rest < 0) {
            return false;
        }
        int urls = expectArray(body, rest + 1);
        if (urls < 0) {
            return false;
        }
        rest = expect(body, urls, ']');
        return rest >= 0 && JsonStringScan.skipWs(body, rest + 1) >= body.length();
    }

    /**
     * 游走到 titles 数组开括号<b>之后</b>的首个元素位（opensearch 前缀形状：
     * {@code ["query", [}). isOpensearchPayload / extractFirstTitle /
     * zeroResultIsWellFormed 三个分类器共用这一段——此前三份手维护拷贝会静默分叉。
     *
     * @param body 响应体
     * @return titles 开括号后的扫描位（未 skipWs）；前缀形状不合法返回 -1
     */
    static int titlesArrayOpen(String body) {
        if (body == null || body.isEmpty() || body.charAt(0) != '[') {
            return -1;
        }
        Optional<JsonStringScan.Decoded> query = JsonStringScan.decode(body, 1);
        if (query.isEmpty()) {
            return -1;
        }
        int i = JsonStringScan.skipWs(body, query.get().endQuoteIdx() + 1);
        if (i >= body.length() || body.charAt(i) != ',') {
            return -1;
        }
        i = JsonStringScan.skipWs(body, i + 1);
        if (i >= body.length() || body.charAt(i) != '[') {
            return -1;
        }
        return i + 1;
    }

    /**
     * 跳过空白后期望指定字符。
     *
     * @param s JSON 文本
     * @param from 起始索引
     * @param expected 期望字符
     * @return 命中位（含该字符）；不匹配/越界返回 -1
     */
    private static int expect(String s, int from, char expected) {
        int i = JsonStringScan.skipWs(s, from);
        return i < s.length() && s.charAt(i) == expected ? i : -1;
    }

    /**
     * 跳过空白后期望一个<b>完整闭合</b>的数组（字符串感知、嵌套感知）。
     *
     * @param s JSON 文本
     * @param from 起始索引
     * @return 数组闭括号<b>之后</b>的位；不存在/未闭合返回 -1
     */
    private static int expectArray(String s, int from) {
        int open = expect(s, from, '[');
        if (open < 0) {
            return -1;
        }
        int depth = 1;
        int i = open + 1;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '"') {
                Optional<JsonStringScan.Decoded> str = JsonStringScan.decode(s, i);
                if (str.isEmpty()) {
                    return -1;   // 字符串未闭合——截断
                }
                i = str.get().endQuoteIdx() + 1;
                continue;
            }
            if (c == '[') {
                depth++;
            } else if (c == ']') {
                depth--;
                if (depth == 0) {
                    return i + 1;
                }
            } else {
                LOG.log(System.Logger.Level.DEBUG, () -> "[expectArray] 普通字符位：" + c);
            }
            i++;
        }
        return -1;
    }

    /**
     * 从搜索响应 JSON 提取条目摘要（标题行 + 来源 URL 行 + extract + description 拼装；
     * 总长不足回退 "No summary available for: {title}"——title 参与输出与回退文案）。
     *
     * <p><b>来源行是结构化 {@code sources} 的文本投影</b>：会话级引用门（WfdPinRail →
     * ResearchCitationVeto）归档的真源是结果 Map 的 {@link #SOURCES_KEY} 字段，不是这行文本；
     * 这里同时把条目的规范 URL（{@code https://en.wikipedia.org/wiki/<Title_with_underscores>}）
     * 写进模型面文本，是让模型能在笔记里引用它——结构化字段是契约、文本是投影，两者由同一个
     * {@link #articleUrl(String)} 生成，不会分叉。
     *
     * @param json 搜索响应原文
     * @param title 条目标题（进 Title 行、来源 URL 与回退文案）
     * @return 格式化摘要文本（永非 null——短结果走回退分支）
     */
    static String extractSummary(String json, String title) {
        StringBuilder sb = new StringBuilder();
        sb.append("Title: ").append(title).append("\n");
        sb.append("Source: ").append(articleUrl(title)).append("\n");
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

    /**
     * 条目的规范 URL（纯函数，供单测锁定）：空格→下划线后按 URL 规则编码，
     * 与 opensearch 响应第四个数组给出的链接同形。
     *
     * @param title 条目标题
     * @return 规范文章 URL
     */
    static String articleUrl(final String title) {
        return WIKI_ARTICLE_BASE + URLEncoder.encode(title.replace(' ', '_'), StandardCharsets.UTF_8);
    }
}