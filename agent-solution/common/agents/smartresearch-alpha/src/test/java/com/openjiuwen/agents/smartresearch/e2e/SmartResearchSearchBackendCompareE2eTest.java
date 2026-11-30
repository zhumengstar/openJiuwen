/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.smartresearch.SmartResearch;
import com.openjiuwen.agents.smartresearch.tools.WikipediaSearchTool;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * 搜索后端对照 e2e（冒烟专用，gated）：同题同模型，<b>Wikipedia 限流版 vs Zhipu 内建</b>
 * × thinking on/off 四臂——目标不是比谁检索多，而是找出「<b>弱模型（thinking-off 档）
 * 也不容易失败的 research 路径</b>」（用户 2026-09-27 指令）。
 *
 * <p><b>为什么不能复用 S2X3</b>：S2X3 的检索断言读 {@code WikipediaSearchTool} 的静态
 * 计数器——Zhipu 臂不走该工具、计数器恒 0，断言必红。本类按后端取各自<b>最强可用口径</b>：
 * <ul>
 *   <li>Wikipedia 臂：计数器增量（successfulSearches ≥ 1、transportErrors == 0——判别量）；</li>
 *   <li>Zhipu 臂：{@code [srpin]} 事件行（归档 rail 对两后端都开火——scrape 通道是 Zhipu
 *       未履约 {@code sources} 契约的预期形态，L2 §1.3⑤）；Zhipu 失败面 = 模型可见错误文本交付（非异常穿出）；
 *       实例级遥测经注册表快照读（zhipuFallbacks 判回退洪水、scrape-urls 判 4xx 洪水）。</li>
 * </ul>
 *
 * <p><b>观测面（比对核心，先采集后断言）</b>：每臂落一行 {@code [cmp]} 观测——
 * {@code [srpin]} 总数与 structured/scrape 分通道（预期：wikipedia 全 structured、
 * zhipu 全 scrape——后者即「sources 契约未上提」的实测证据）、pin 终值、工件字节数。
 * 全部臂跑完后由冒烟脚本聚合打印比对表。
 *
 * <p><b>Env</b>：{@code DEEPSEEK_API_KEY} + {@code ZHIPU_SEARCH_API_KEY}（双 key 必——
 * 缺任一本类整体 skip：对照实验缺臂无意义，fail 由冒烟脚本的双 key 检查承担）；
 * {@code CMP_MODEL}（模型覆盖，缺省 deepseek-flash @ 原生端点；含 qwen 时另需
 * BAILIAN_API_KEY/BAILIAN_BASE_URL 走百炼端点）；{@code CMP_BACKENDS}（后端过滤，
 * 支持单一后端冒烟）。
 */
// 进程级共享状态（ResourceMgr 工具表 + [srpin] 日志流）：跨类互斥且本类内串行——
// 多臂串行是对照数据的前提（并行会让 [srpin] capture 与计数器增量互相污染）。
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock("smartresearch.process-global-tool-registry")
class SmartResearchSearchBackendCompareE2eTest {
    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(
                    SmartResearchSearchBackendCompareE2eTest.class.getName());

    private static final Pattern CITATION_MARK = Pattern.compile("\\[\\d+\\]");

    /**
     * 环境卫兵（S2X3 的 ambientThinkingMustNotOverride 同款，P69g-L1 补）：
     * {@code LLM_THINKING} 的 kwargs 合并在 extraFields 之后——ambient 注入值会把
     * on/off 对照轴静默跑成同档且全绿（S2X3 javadoc 记载的已踩坑）。本类以
     * thinking 为第二轴，必须 fail-fast。
     */
    @org.junit.jupiter.api.BeforeAll
    static void ambientThinkingMustNotOverride() {
        // S2X3 的 THINKING_OVERRIDING_VALUES 同款语义：只有「真会注入的四个取值」才红；
        // null/空串/none/glm-off 等无害取值不误报（P69g 自抓：首稿条件式把空串写成假红）。
        String ambient = System.getenv("LLM_THINKING");
        assertThat(ambient != null && com.openjiuwen.agents.smartresearch
                .SmartResearchThinkingDialectProbeTest.THINKING_OVERRIDING_VALUES.contains(ambient))
                .as("LLM_THINKING=%s 会经 kwargs 覆盖本对照的 on/off 轴（S2X3 同款坑）"
                        + "——跑本类前 unset", ambient)
                .isFalse();
    }

    /**
     * 四臂对照：backend（wikipedia / zhipu）× thinking（on / off）。
     * 模型经 CMP_MODEL 覆盖（缺省 deepseek-flash @ 原生端点；含 qwen 时切
     * BAILIAN_API_KEY/BAILIAN_BASE_URL 的百炼端点）。
     *
     * @param backend 搜索后端
     * @param thinking on / off
     * @throws Exception 真 LLM 调用或工件读取失败（env-gated，缺 key 时 skip）
     */
    @ParameterizedTest(name = "{0} thinking-{1}")
    @CsvSource({
        "wikipedia, on",
        "wikipedia, off",
        "zhipu, on",
        "zhipu, off"
    })
    void searchBackendCompare(String backend, String thinking) throws Exception {
        ArmEnv env = armEnvironment(backend, thinking);
        ArmCapture capture = new ArmCapture();
        ArmRun run = runResearch(env, thinking, capture);
        CmpObservation obs = collectObservation(env, thinking, run, capture);
        assertArtifactFace(env, thinking, run, obs);
        if (env.zhipu()) {
            assertZhipuFace(env, thinking, obs, capture);
        } else {
            assertWikipediaFace(env, thinking, obs, capture);
        }
        LOG.info(String.format(Locale.ROOT,
                "✅ %s + %s thinking-%s: 对照臂通过 (srpin=%d, %s)%n",
                env.backend(), env.cmpModel(), thinking, obs.srpinTotal(),
                env.zhipu() ? "scrape 通道" : "计数器 " + obs.wikiSearches() + " 次"));
        E2eTestSupport.cleanupOnSuccess(run.work());
    }

    /**
     * 臂环境（CodeCheck G.MET.01：环境字段总是一起走，收敛为参数对象）。
     *
     * @param backend 搜索后端
     * @param thinking on / off
     * @return 读好 env 并过了三道 assumeTrue 门的臂环境
     */
    private static ArmEnv armEnvironment(String backend, String thinking) {
        String cmpModel = System.getenv().getOrDefault("CMP_MODEL", "deepseek-flash");
        boolean isQf = cmpModel.toLowerCase(Locale.ROOT).contains("qwen");  // 与生产 requestConfigFor 方言谓词同构（小写比对）
        String modelKey = System.getenv(isQf ? "BAILIAN_API_KEY" : "DEEPSEEK_API_KEY");
        String zhipuKey = System.getenv("ZHIPU_SEARCH_API_KEY");
        Assumptions.assumeTrue(modelKey != null && !modelKey.isBlank(),
                "DEEPSEEK/BAILIAN_API_KEY 未设置，跳过对照 e2e");
        Assumptions.assumeTrue(zhipuKey != null && !zhipuKey.isBlank(),
                "ZHIPU_SEARCH_API_KEY 未设置，跳过对照 e2e（缺臂对照无意义）");

        // 臂过滤（zhipu 单一冒烟用，2026-09-27）：CMP_BACKENDS=all（默认，四臂全跑）或
        // 逗号分隔的后端名单（如 "zhipu" / "wikipedia" / "zhipu,wikipedia"）——名单外
        // 的臂按 Assumptions skip。skip 臂计入 Tests run 的 Skipped，脚本闸须相应适配。
        String backends = System.getenv().getOrDefault("CMP_BACKENDS", "all");
        Assumptions.assumeTrue("all".equals(backends) || java.util.Arrays
                .asList(backends.split(",")).contains(backend),
                backend + " 臂被 CMP_BACKENDS=" + backends + " 过滤（单一后端冒烟）");
        return new ArmEnv(backend, cmpModel, isQf, modelKey, zhipuKey,
                "zhipu".equals(backend), "on".equals(thinking) ? 1000 : 0);
    }

    /**
     * 运行一臂 research()（事件捕获 handler 装卸在本方法内），返回工件面事实。
     *
     * @param env 臂环境
     * @param thinking on / off
     * @param capture 事件捕获容器
     * @return 工件面事实（work 路径、报告全文、归档终值、笔记/终稿存在性与文本）
     * @throws Exception research 或工件读取失败
     */
    private ArmRun runResearch(ArmEnv env, String thinking, ArmCapture capture) throws Exception {
        capture.searchesBefore = WikipediaSearchTool.successfulSearches();
        capture.transportBefore = WikipediaSearchTool.transportErrors();
        Handler handler = captureHandler(capture);

        // SmartResearchRails 是包私有类（跨包不可引用）——logger 名用字符串常量，
        // 与 pinEvent/probe 内部 getLogger(SmartResearchRails.class.getName()) 同值。
        // 两个兄弟 logger 都要挂：[srpin]/[srveto] 走 SmartResearchRails 的 logger，
        // [srprobe] 走 SmartResearch 的 logger——JUL 兄弟不互传（P69g-L1 实测），
        // 只挂一个会让另一通道静默丢失。
        Logger railsLogger = Logger.getLogger(
                "com.openjiuwen.agents.smartresearch.SmartResearchRails");
        Logger srLogger = Logger.getLogger(
                "com.openjiuwen.agents.smartresearch.SmartResearch");
        railsLogger.addHandler(handler);
        srLogger.addHandler(handler);
        Path work;
        String report;
        int researchPinFinal;
        try {
            work = Files.createTempDirectory("sr-cmp-" + env.backend() + "-" + thinking);
            SmartResearch research = SmartResearch.builder()
                    .apiKey(env.modelKey())
                    .apiBase(env.isQf()
                            ? E2eTestSupport.envOr("BAILIAN_BASE_URL", E2eTestSupport.DEFAULT_BAILIAN_BASE_URL)
                            : E2eTestSupport.DEEPSEEK_BASE_URL)
                    .searchApiKey(env.zhipu() ? env.zhipuKey() : null)
                    .model(env.cmpModel())
                    .thinkingBudget(env.budget())
                    .work(work)
                    .build();
            report = research.research("可再生能源技术");
            researchPinFinal = research.archivedUrls().size();
        } finally {
            railsLogger.removeHandler(handler);
            srLogger.removeHandler(handler);
        }
        Path notes = work.resolve("out/notes.md");
        Path rpt = work.resolve("out/rpt1.md");
        boolean notesExists = Files.exists(notes);
        boolean rptExists = Files.exists(rpt);
        String notesText = notesExists ? E2eTestSupport.readQuietly(notes) : "";
        long notesBytes = notesExists ? readFileSize(notes) : 0L;
        long rptBytes = rptExists ? readFileSize(rpt) : 0L;
        return new ArmRun(work, report, researchPinFinal, notesExists, rptExists, notesText,
                notesBytes, rptBytes);
    }

    /**
     * [srpin]/[srprobe] 事件捕获 handler：本臂期间装/卸，行数即本臂检索/探针事件。
     *
     * @param capture 事件捕获容器
     * @return 装好的 JUL handler
     */
    private static Handler captureHandler(ArmCapture capture) {
        return new Handler() {
            @Override
            public void publish(LogRecord record) {
                String msg = record.getMessage();
                if (msg == null) {
                    // 非目标通道的事件（null）不进观测面——保持两个列表口径纯净
                    return;
                }
                if (msg.startsWith("[srpin] ")) {
                    capture.srpinLines.add(msg);

                    // 401/4xx 洪水判别：错误文本不含 URL ⇒ scrape 事件 urls=0 恒出现；
                    // 健康检索的条目行带 link URL ⇒ 至少一条 scrape urls>0
                    if (msg.contains("\"mode\":\"scrape\"") && java.util.regex.Pattern
                            .compile("\"urls\":[1-9]").matcher(msg).find()) {
                        capture.scrapeWithUrls[0]++;
                    }
                    Object t = com.openjiuwen.core.runner.Runner.resourceMgr()
                            .getTool(com.openjiuwen.agents.smartresearch.SmartResearchBridge.SEARCH_TOOL_ID);
                    if (t instanceof com.openjiuwen.agents.reactrails.loopforest.search.ZhipuWebSearchTool z) {
                        // zhipu 回退探测：ZhipuWebSearchTool 的 wikipediaFallbacks 是**实例**遥测
                        // （react-rails 侧回退走它自带的私有 WikipediaSearchTool 实例计数，与本模块
                        // 静态计数器是两个类——模块 wikiSearches 在 zhipu 臂恒 0，读它探测回退是恒真
                        // 断言）。事件触发时工具在注册期可达（相位重装后实例归零，取 max）。
                        capture.zhipuFallbacks[0] = Math.max(capture.zhipuFallbacks[0], z.wikipediaFallbacks());
                    }
                    return;
                }
                if (msg.startsWith("[srprobe] ")) {
                    capture.srprobeLines.add(msg);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
    }

    /**
     * 采集段（零断言，[cmp] 观测行先落日志）。
     *
     * @param env 臂环境
     * @param thinking on / off
     * @param run 工件面事实
     * @param capture 事件捕获容器
     * @return 本臂完整观测值
     */
    private static CmpObservation collectObservation(ArmEnv env, String thinking, ArmRun run,
            ArmCapture capture) {
        int contentLen = run.report().length();
        boolean citationFound = CITATION_MARK.matcher(run.report()).find();
        long srpinTotal = capture.srpinLines.size();
        long structured = capture.srpinLines.stream()
                .filter(l -> l.contains("\"mode\":\"structured\"")).count();
        long scrape = capture.srpinLines.stream()
                .filter(l -> l.contains("\"mode\":\"scrape\"")).count();
        String writerProbe = capture.srprobeLines.stream()
                .filter(l -> l.contains("WRITER_DONE")).reduce((a, b) -> b).orElse("(none)");

        // pin 终值第二口径：实例 API（与 [srprobe] 行的 pin 字段互证）
        // ——注意 research() 后取的是全实例归档集（含两相位累计）。
        long wikiSearches = WikipediaSearchTool.successfulSearches() - capture.searchesBefore;
        long wikiTransport = WikipediaSearchTool.transportErrors() - capture.transportBefore;

        // [cmp] 观测行经 buildCmpLine 单点构造（发射行存 capture 供对位断言重建比对）
        CmpObservation obs = new CmpObservation(env.backend(), env.cmpModel(), thinking, contentLen,
                run.notesBytes(), run.rptBytes(), citationFound, capture.zhipuFallbacks[0],
                srpinTotal, structured, scrape, wikiSearches, wikiTransport,
                run.researchPinFinal(), writerProbe);
        capture.cmpLine = buildCmpLine(obs);
        LOG.info(capture.cmpLine);
        return obs;
    }

    /**
     * 断言段·工件面（两臂同款）。
     *
     * @param env 臂环境
     * @param thinking on / off
     * @param run 工件面事实
     * @param obs 本臂观测值
     */
    private static void assertArtifactFace(ArmEnv env, String thinking, ArmRun run,
            CmpObservation obs) {
        String b = env.backend();
        String m = env.cmpModel();
        assertThat(run.report())
                .as("%s+%s-%s 报告全文非空", b, m, thinking)
                .isNotNull().isNotEmpty();
        assertThat(obs.contentLen()).as("%s+%s-%s 报告有实质内容", b, m, thinking)
                .isGreaterThan(100);
        assertThat(run.notesExists()).as("%s+%s-%s 笔记落盘", b, m, thinking).isTrue();
        assertThat(run.rptExists()).as("%s+%s-%s 终稿落盘", b, m, thinking).isTrue();
        assertThat(obs.citationFound())
                .as("%s+%s-%s 报告含 [n] 引用标记", b, m, thinking).isTrue();

        // S2X3 同款：0 字节/纯空白 notes 照样 exists()——writer 可凭参数记忆写报告，
        // 工件面全绿掩盖素材通道断裂（P69g-L1 补）。
        assertThat(run.notesText())
                .as("%s+%s-%s 笔记非空白（空白笔记 = 素材通道断了）", b, m, thinking)
                .isNotBlank();
    }

    /**
     * 断言段·zhipu 检索面（[srpin] 事件口径 + 两形态真落地判别）。
     *
     * @param env 臂环境
     * @param thinking on / off
     * @param obs 本臂观测值
     * @param capture 事件捕获容器
     */
    private static void assertZhipuFace(ArmEnv env, String thinking, CmpObservation obs,
            ArmCapture capture) {
        String b = env.backend();
        String m = env.cmpModel();
        // Zhipu 臂：[srpin] 事件口径（scrape 通道 = sources 契约未履约的预期形态）
        assertThat(obs.srpinTotal())
                .as("%s+%s-%s 归档 rail 未观测到任何检索事件（[srpin]=0）"
                        + "——搜索没发生或回退通道断了", b, m, thinking)
                .isGreaterThanOrEqualTo(1);
        assertThat(obs.scrape())
                .as("%s+%s-%s Zhipu 后端的 [srpin] 应走 scrape 回退（未声明 sources 契约）；"
                        + "出现 structured 说明契约已履约（更新 L2 §1.3⑤）", b, m, thinking)
                .isGreaterThanOrEqualTo(1);
        assertThat(capture.cmpLine)
                .as("[cmp] 发射行必须与 buildCmpLine(obs) 重建一致（对位锁——发射侧与断言侧分置）")
                .isEqualTo(buildCmpLine(obs));

        // zhipu 真落地判别（两形态，工件面断言在这两种洪水下都照样绿）：
        // ① 429/5xx/transport 洪水 → 静默回退 Wikipedia——判别量 = 回退实例遥测
        //    wikipediaFallbacks（[srpin] 事件期快照），必须为 0；
        // ② 401/403 等 4xx 不重试也**不回退**（sendOnce 直交错误文本）——判别量 =
        //    scrape 事件中 urls>0 的条数：错误文本不含 URL，洪水下恒 0（69.21 形态）。
        assertThat(capture.zhipuFallbacks[0])
                .as("%s+%s-%s zhipu 臂出现 %d 次 Wikipedia 回退——本臂测的是回退而非 zhipu"
                        + "（限流/端点漂移的静默形态）", b, m, thinking, capture.zhipuFallbacks[0])
                .isZero();
        assertThat(capture.scrapeWithUrls[0])
                .as("%s+%s-%s zhipu 臂 %d 条 scrape 事件全部无 URL——检索交付的全是错误文本"
                        + "（401/403 洪水：不回退、不落 URL，key 失效的静默形态）",
                        b, m, thinking, capture.scrapeWithUrls[0])
                .isGreaterThanOrEqualTo(1);
    }

    /**
     * 断言段·wikipedia 检索面（计数器口径，判别量 transport==0 与 S2X3 同源）。
     *
     * @param env 臂环境
     * @param thinking on / off
     * @param obs 本臂观测值
     * @param capture 事件捕获容器（含发射的 [cmp] 行）
     */
    private static void assertWikipediaFace(ArmEnv env, String thinking, CmpObservation obs,
            ArmCapture capture) {
        String b = env.backend();
        String m = env.cmpModel();
        assertThat(capture.cmpLine)
                .as("wikipedia 臂同样整行重建比对")
                .isEqualTo(buildCmpLine(obs));
        assertThat(obs.wikiSearches())
                .as("%s+%s-%s 成功检索增量为 0——报告凭记忆写的", b, m, thinking)
                .isGreaterThanOrEqualTo(1L);
        assertThat(obs.wikiTransport())
                .as("%s+%s-%s transport 错误增量非 0（判别量）", b, m, thinking)
                .isZero();
        assertThat(obs.structured())
                .as("%s+%s-%s Wikipedia 后端应全走 structured 通道", b, m, thinking)
                .isGreaterThanOrEqualTo(1L);
    }

    /**
     * 臂环境参数对象（CodeCheck G.MET.01）。
     *
     * @param backend 搜索后端
     * @param cmpModel 本臂模型名
     * @param isQf 是否百炼（qwen）档
     * @param modelKey 模型 key（按档取 BAILIAN/DEEPSEEK）
     * @param zhipuKey zhipu 搜索 key
     * @param zhipu 是否 zhipu 后端臂
     * @param budget thinking 预算（on=1000 / off=0）
     */
    private record ArmEnv(String backend, String cmpModel, boolean isQf, String modelKey,
            String zhipuKey, boolean zhipu, int budget) {
    }

    /**
     * 一臂的工件面事实参数对象（CodeCheck G.MET.01）。
     *
     * @param work 工作目录
     * @param report 报告全文
     * @param researchPinFinal 归档终值（实例 API 第二口径）
     * @param notesExists 笔记落盘
     * @param rptExists 终稿落盘
     * @param notesText 笔记文本（缺失为空串）
     * @param notesBytes 笔记字节数（缺失为 0）
     * @param rptBytes 终稿字节数（缺失为 0）
     */
    private record ArmRun(Path work, String report, int researchPinFinal, boolean notesExists,
            boolean rptExists, String notesText, long notesBytes, long rptBytes) {
    }

    /**
     * 一臂的事件捕获容器（handler 写入、采集段读取；臂首快照的两个基线也在此）。
     */
    private static final class ArmCapture {
        private final List<String> srpinLines = new ArrayList<>();
        private final List<String> srprobeLines = new ArrayList<>();
        private final long[] zhipuFallbacks = {0L};
        private final int[] scrapeWithUrls = {0};
        private long searchesBefore;
        private long transportBefore;
        private String cmpLine;
    }

    private static long readFileSize(final Path p) {
        try {
            return Files.size(p);
        } catch (java.io.IOException e) {
            return -1L;
        }
    }

    /**
     * buildCmpLine 的 golden 字面量锁（离线纯函数）：整行与手写字面量逐字符相等——
     * 单点化后发射与对位断言共用同一构造点，format 串内部旋转类回归双侧同变、
     * 重建比对恒绿；本锁的字面量是独立构造面，任何占位符/标签/顺序腐蚀必红。
     */
    @Test
    void buildCmpLineGoldenLiteral() {
        assertThat(buildCmpLine(new CmpObservation("zhipu", "qwen3.8-flash", "on", 1234, 5678L,
                901L, true, 0L, 6, 2, 4, 0L, 0L, 3, "(probe)")))
                .isEqualTo("[cmp] zhipu + qwen3.8-flash thinking-on: report=1234c notes=5678B "
                        + "rpt=901B citation=true zhipuFallbacks=0 "
                        + "srpin=6(structured=2,scrape=4) wikiSearches=0 wikiTransport=0 "
                        + "pin=3 (probe)");
    }

    /**
     * [cmp] 观测行构造（15 个占位符的单点真源：发射与对位断言共用——两处拼写不一致即红）。
     *
     * @param o 本臂完整观测值
     * @return 完整 [cmp] 行（无换行）
     */
    static String buildCmpLine(CmpObservation o) {
        return String.format(Locale.ROOT,
                "[cmp] %s + %s thinking-%s: report=%dc notes=%dB rpt=%dB citation=%b zhipuFallbacks=%d "
                        + "srpin=%d(structured=%d,scrape=%d) wikiSearches=%d wikiTransport=%d "
                        + "pin=%d %s",
                o.backend(), o.model(), o.thinking(), o.contentLen(), o.notesBytes(), o.rptBytes(),
                o.citationFound(), o.zhipuFallbacks(), o.srpinTotal(), o.structured(), o.scrape(),
                o.wikiSearches(), o.wikiTransport(), o.pinFinal(), o.writerProbe());
    }

    /**
     * [cmp] 观测行的全部 15 个字段（CodeCheck G.MET.01：字段总是一起走，收敛为参数对象——
     * ReAnchorRail 回滚管线参数束同款先例）。发射与对位断言共用同一实例。
     *
     * @param backend 搜索后端（wikipedia / zhipu）
     * @param model 本臂模型名
     * @param thinking on / off
     * @param contentLen 报告字符数
     * @param notesBytes 笔记字节数
     * @param rptBytes 终稿字节数
     * @param citationFound 报告含 [n] 引用标记
     * @param zhipuFallbacks zhipu 回退计数（实例遥测快照）
     * @param srpinTotal [srpin] 事件总数
     * @param structured structured 通道数
     * @param scrape scrape 通道数
     * @param wikiSearches 模块 wiki 检索增量
     * @param wikiTransport 模块 wiki transport 增量
     * @param pinFinal 归档终值
     * @param writerProbe writer 相位探针描述
     */
    record CmpObservation(String backend, String model, String thinking, long contentLen,
            long notesBytes, long rptBytes, boolean citationFound, long zhipuFallbacks,
            long srpinTotal, long structured, long scrape, long wikiSearches, long wikiTransport,
            long pinFinal, String writerProbe) {
    }
}