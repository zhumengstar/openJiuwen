/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.smartresearch.tools.WikipediaSearchTool;
import com.openjiuwen.agents.smartresearch.SmartResearch;
import com.openjiuwen.agents.smartresearch.SmartResearchThinkingDialectProbeTest;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * SmartResearch Real LLM E2E —— thinking on/off 对照 × 厂商原生端点。
 *
 * <p><b>本测试实际跑的是什么</b>：{@link SmartResearch} 的<b>默认装配</b>
 * （见其类级 javadoc：LoopForestSuite + web_search 双角色真搜索 + WfdPinRail
 * 共享归档 + 引擎迭代上限 120/60 + 上下文窗 200/60；researcher → verifier → writer 顺序管道；
 * ResearchCitationVeto 引用证据门 + 畸形调用防御），只把<b>端点/模型/
 * thinking 开关</b>作为自变量做 A/B。
 *
 * <p><b>不宣称的</b>：本测试<b>不</b>验证「推荐配置」。SmartResearch 的
 * builder 没有 ReAnchorRail / tombstone / verify_window / anchor 这些旋钮，
 * 且其类级 javadoc 说明以 rail 执法 + 简报纪律替代 GoalContract
 * 硬校验（MD 报告下 requiredFields 硬校验不可用）——非运行时完成门。旧版 javadoc 声称
 * 「ReAnchorRail 必开（+62pp）」并引用本仓不存在的 {@code task-config-reference.md}
 * —— 会让人以为本测试在验证一件它没验证的事，已删。
 *
 * <p><b>对照意图</b>：外部 loop-forest bench 给出 deepseek off 3/4、on 4/4，qwen off 3/4、
 * on 4/4（外部基准，仅供参考）。本测试用<b>同族模型 +
 * 厂商原生端点</b>跑 thinking on/off 两档，使结果<b>可与之对照</b>；
 * 不把外部基准数字当作本仓的断言。
 *
 * <p><b>端点纪律</b>（实测）：<b>厂商原生，不用聚合网关</b>——
 * <ul>
 *   <li>DeepSeek 原生 {@code api.deepseek.com}（OpenAI 格式，模型名
 *       {@code deepseek-flash}）</li>
 *   <li>百炼原生 maas（模型名 {@code qwen3.8-flash}）</li>
 * </ul>
 * 教训：volcano 聚合网关的 {@code /compatible} 路径是 <b>Anthropic Messages
 * 格式</b>（框架无对应 client），只有 {@code /v1} 才是 OpenAI 格式——曾因
 * 误用 {@code /compatible} 导致 tools/tool_choice 全线 400。聚合网关的格式歧义不可用于结论级实验。
 *
 * <p><b>工件契约</b>（与 {@link SmartResearch} 对齐）：{@code research()} 返回
 * <b>报告全文</b>（非路径）；工件落在 {@code work/out/notes.md} 与
 * {@code work/out/rpt1.md}。
 *
 * <p><b>两臂异题是有意设计</b>：on/off 档使用不同主题（镜像外部对照面、防题目记忆）——
 * 跨格不构成 thinking 配对比较（on/off 差值混入主题难度；纯净 on/off 配对见
 * SmartResearchSearchBackendCompareE2eTest 的同题四臂）。
 *
 * <p><b>Env</b>：{@code DEEPSEEK_API_KEY}、{@code BAILIAN_API_KEY}；
 * 可选 {@code BAILIAN_BASE_URL} 覆盖默认百炼端点。缺 key 的档自动 skip
 * （{@link Assumptions}）——所以「全 skip 绿」不等于验证通过，看 surefire
 * 的 Skipped 计数。
 */
// 各格顺序执行是「按格取计数器增量」的前提（WikipediaSearchTool 的计数器是进程级静态量）。
// 用注解把前提变成代码层的强制，而不是一句注释：将来有人在 pom/-D 里打开 junit 并行，本类仍串行。
// 第二个理由与 SmartResearchRailsTest 相同：每格 buildRoleAgent 改动**进程级** ResourceMgr 工具表，并发会互相摘工具而炸。
// 两类各自 SAME_THREAD 仍挡不住 classes.default=concurrent 下的跨类并发——runner 把两类放在两次独立 `mvn -Dtest=` 里才是真保证。
@Execution(ExecutionMode.SAME_THREAD)
// 进程级共享状态（LoopForestSuite.install → ResourceMgr 工具表）：@ResourceLock 在同一 JVM 内**跨类**互斥（JUnit 原生，
// 6.0.1），@Execution(SAME_THREAD) 只管本类内部——runner 分两次 mvn -Dtest= 仍是最外层保证，这里是脱离 runner 直接 mvn test 时的结构性防线。
@ResourceLock("smartresearch.process-global-tool-registry")
class SmartResearchS2X3RecommendedE2eTest {
    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(SmartResearchS2X3RecommendedE2eTest.class.getName());

    /**
     * 模型 → (端点, key 环境变量) 映射（单一真源）。
     */
    private static final Map<String, Endpoint> ENDPOINTS = new LinkedHashMap<>();

    /** 引用协议的形状：正文 {@code [n]} 标记（与 writerPrompt「全部断言仍须 [n] 引用」对齐）。 */
    private static final java.util.regex.Pattern CITATION_MARK =
            java.util.regex.Pattern.compile("\\[\\d+\\]");

    /**
     * 真会注入 thinking 的 {@code LLM_THINKING} 取值集——**单一真源**：直接引用探针测试里
     * 那份定义（避免多份拷贝各自漂移）。
     *
     * <p>该集须与 {@code ToolCallingEnforcingModel} 的 withThinkingKwargs 实际分派保持一致；
     * 生产分派若变更，只改 {@link SmartResearchThinkingDialectProbeTest#THINKING_OVERRIDING_VALUES} 一处。
     */
    private static final java.util.Set<String> THINKING_OVERRIDING_VALUES =
            SmartResearchThinkingDialectProbeTest.THINKING_OVERRIDING_VALUES;

    static {
        ENDPOINTS.put("deepseek-flash",
                new Endpoint(E2eTestSupport.DEEPSEEK_BASE_URL, "DEEPSEEK_API_KEY"));
        ENDPOINTS.put("qwen3.8-flash",
                new Endpoint(E2eTestSupport.envOr("BAILIAN_BASE_URL", E2eTestSupport.DEFAULT_BAILIAN_BASE_URL),
                        "BAILIAN_API_KEY"));
    }

    /**
     * 端点配置。
     *
     * @param base API base（OpenAI 兼容）
     * @param keyEnv 承载 API key 的环境变量名
     */
    private record Endpoint(String base, String keyEnv) {
    }

    /**
     * 计数器快照（避免 assertArtifactsAndContent 参数超限）。
     *
     * @param searches 成功检索计数
     * @param limited 429 计数
     * @param errors transport error 计数
     * @param unparseable 「200 但载荷不可解析」计数
     */
    private record CounterSnapshot(long searches, long limited, long errors, long unparseable) {
        static CounterSnapshot take() {
            return new CounterSnapshot(
                    WikipediaSearchTool.successfulSearches(),
                    WikipediaSearchTool.rateLimitedResponses(),
                    WikipediaSearchTool.transportErrors(),
                    WikipediaSearchTool.unparseableResponses());
        }
    }

    /**
     * 环境前置：{@code LLM_THINKING} 不得取<b>会真的注入</b>的那几个值。
     *
     * <p>为什么 fail-fast 而非忽略：{@link com.openjiuwen.agents.reactrails.enforcing.ToolCallingEnforcingModel}
     * 在<b>调用时</b>读 {@code LLM_THINKING} 并塞进 kwargs，而 kwargs 的合并顺序在
     * {@code extraFields} <b>之后</b>（实测）——环境变量会静默覆盖本测试
     * 用 {@code thinkingBudget} 设的 extraFields，使 on/off 两档实际跑成同一档，
     * 对照实验<b>静默失效且照样全绿</b>。所以宁可 fail 也不能让它绿。
     *
     * <p><b>判别集必须精确到「真会注入的取值」</b>（避免过宽守卫）：
     * 源码实测只有 {@link #THINKING_OVERRIDING_VALUES} 四个值会注入；
     * {@code null}/空串/{@code none} 按实现明确<b>不注入</b>，无关取值同样不注入——
     * 用 {@code isNull()} 一刀切会对这些<b>无害</b>取值造成<b>假 RED</b>。
     */
    @org.junit.jupiter.api.BeforeAll
    static void ambientThinkingMustNotOverride() {
        String ambient = System.getenv("LLM_THINKING");
        assertThat(ambient != null && THINKING_OVERRIDING_VALUES.contains(ambient))
                .as("LLM_THINKING=%s 会经 kwargs 覆盖 extraFields，静默销毁 on/off 对照；"
                        + "无害取值（none/空串等）不注入，不应误报", ambient)
                .isFalse();
    }

    /**
     * 解析模型的 API key（缺失则 skip 该格）。
     *
     * @param model 模型名
     * @return API key
     */
    private static String apiKeyFor(final String model) {
        Endpoint ep = ENDPOINTS.get(model);
        Assumptions.assumeTrue(ep != null, "未登记的模型: " + model);
        String key = System.getenv(ep.keyEnv());
        Assumptions.assumeTrue(key != null && !key.isBlank(),
                ep.keyEnv() + " 未设置，跳过 " + model);
        return key;
    }

    /**
     * thinking-on 档（推荐：两模型均 4/4）。
     *
     * @param model 模型名
     * @throws Exception 执行失败（env-gated 真 LLM 路径）
     */
    @ParameterizedTest(name = "{0} + thinking-on (S2-X3 recommended)")
    @CsvSource({"deepseek-flash", "qwen3.8-flash"})
    void smartResearchWithThinkingOn(final String model) throws Exception {
        String key = apiKeyFor(model);
        Path work = E2eTestSupport.newWorkDir("sr-e2x3-" + model + "-on");
        CounterSnapshot before = CounterSnapshot.take();

        String content = SmartResearch.builder()
                .apiKey(key)
                .apiBase(ENDPOINTS.get(model).base())
                .model(model)
                .thinkingBudget(1000)
                .work(work)
                .build()
                .research("可再生能源技术的最新进展");

        assertArtifactsAndContent(model, work, content, "thinking-on", before);
        E2eTestSupport.cleanupOnSuccess(work);
    }

    /**
     * thinking-off 对照档（基线：两模型均 3/4）。
     *
     * @param model 模型名
     * @throws Exception 执行失败（env-gated 真 LLM 路径）
     */
    @ParameterizedTest(name = "{0} + thinking-off (S2-X3 baseline)")
    @CsvSource({"deepseek-flash", "qwen3.8-flash"})
    void smartResearchWithThinkingOff(final String model) throws Exception {
        String key = apiKeyFor(model);
        Path work = E2eTestSupport.newWorkDir("sr-e2x3-" + model + "-off");
        CounterSnapshot before = CounterSnapshot.take();

        String content = SmartResearch.builder()
                .apiKey(key)
                .apiBase(ENDPOINTS.get(model).base())
                .model(model)
                .thinkingBudget(0)
                .work(work)
                .build()
                .research("人工智能在医疗领域的应用");

        assertArtifactsAndContent(model, work, content, "thinking-off", before);
        E2eTestSupport.cleanupOnSuccess(work);
    }

    /**
     * 工件 + 内容软观察断言（各档共用唯一真源）。
     *
     * <p><b>先全量采集、后集中断言</b>（4-lens round-P69b 修复）：此前「软断言先行」
     * 的次序意味着第一条断言红（2026-09-26 冒烟红轮实证：报告非空断言在 :264 红）
     * 之后的全部断言与观测永不执行——判别量（transport error）连同数据一起丢失。
     * 现在所有观测先采集完并落一行 {@code [obs]} 观测（任何断言红时数据已在日志），
     * 再集中断言；判定 ✅ 行保持最后（runner 的逐格锚定形态）。
     *
     * <p>断言集：返回值非空且 >100 字 / notes.md 与 rpt1.md 存在 / notes.md 非空白 /
     * 报告含 {@code [n]} 引用标记 / transport error 增量 == 0 / 成功检索增量 ≥ 1。
     *
     * @param model 模型名
     * @param work 工作目录
     * @param content research() 返回的报告全文
     * @param mode 模式标签（仅用于输出）
     * @param before 本格开始前的计数器快照
     */
    private static void assertArtifactsAndContent(final String model,
            final Path work, final String content, final String mode,
            final CounterSnapshot before) {
        // ---- 采集段（零断言）----
        int contentLen = content == null ? 0 : content.length();
        Path notes = work.resolve("out/notes.md");
        Path report = work.resolve("out/rpt1.md");
        boolean notesExists = java.nio.file.Files.exists(notes);
        boolean reportExists = java.nio.file.Files.exists(report);
        // 笔记不能只「存在」：运行时不再有完成门，write_file 也不校验内容，
        // 于是 0 字节的 notes.md 照样 exists()。writer 收到空笔记仍可能凭参数记忆写出报告——
        // 那正是「报告非空」发现不了的失败。与 report 同等对待：非空白。
        String notesText = notesExists ? E2eTestSupport.readQuietly(notes) : "";
        boolean notesNonBlank = !notesText.isBlank();
        // 报告结构：不判语义（那是评分装置的事），只判**引用协议的形状**——writer 简报要求
        // 「全部断言仍须 [n] 引用」（SmartResearch.writerPrompt），故一份真报告必然含 [n] 标记。
        // 阈值取「≥1」而非某个大数：实测 73–195 个标记，但那是软观察量，不钉成基准；
        // 这条只排除「完全没有引用」这一形态，与「长度 >100」互补而不重叠。
        // 诚实边界（沿用基线）：只看「有没有 [n]」；CitationFormatGuard 在生产装配里
        // 拒绝的是【17】/[十七] 这类非标标记，脚注式 [^1] 等替代形状两边都不纠正，
        // 此处判 RED（一段 >100 字、0 个 [n] 的道歉文也落这里）。
        // 注：基线曾有 `Files.readString(report) == content` 断言，判恒真已删
        // （research() 的返回就是读该文件——回显断言假承重）。
        boolean citationFound = content != null && CITATION_MARK.matcher(content).find();
        // 检索落地性：直接读<b>工具自己的计数器</b>，不看笔记里有没有 URL。
        // （实测推翻过原「notes 含 https?://」断言：成功返回不含 URL，笔记里的 URL
        // 只能来自参数记忆——弱断言＝假承重；也不 grep 日志形状——Map.of 迭代序每 JVM
        // 随机，曾把 32 次成功读成 0。计数器的值才是唯一可信口径。）
        // 计数为进程内静态量；本类以 @ResourceLock + @Execution(SAME_THREAD) 强制各格
        // 顺序执行且各自紧邻取快照，故按格取增量可靠。
        long searches = WikipediaSearchTool.successfulSearches() - before.searches();
        long limited = WikipediaSearchTool.rateLimitedResponses() - before.limited();
        long errors = WikipediaSearchTool.transportErrors() - before.errors();
        // 单列观测（只打印不断言）：200 但载荷不是 opensearch（代理劫持页/空体/截断）。
        long unparseable = WikipediaSearchTool.unparseableResponses() - before.unparseable();

        // ---- 观测行（断言之前落日志：断言红时观测不丢）----
        LOG.info(String.format(Locale.ROOT,
                "[obs] %s + %s: report=%dc notesExists=%b reportExists=%b notesNonBlank=%b "
                        + "citation=%b searches=%d limited=%d errors=%d unparseable=%d%n",
                model, mode, contentLen, notesExists, reportExists, notesNonBlank,
                citationFound, searches, limited, errors, unparseable));

        // ---- 断言段（集中）----
        assertThat(content)
                .as("%s 报告全文非空", model)
                .isNotNull().isNotEmpty();
        assertThat(contentLen)
                .as("%s 报告有实质内容", model)
                .isGreaterThan(100);
        assertThat(notesExists)
                .as("%s researcher 笔记已落盘", model).isTrue();
        assertThat(reportExists)
                .as("%s 终稿已落盘", model).isTrue();
        assertThat(notesNonBlank)
                .as("%s researcher 笔记非空白（0 字节/纯空白的笔记 = 素材通道断了）", model)
                .isTrue();
        assertThat(citationFound)
                .as("%s + %s 报告全文不含任何 [n] 引用标记——不是按引用协议写的报告"
                        + "（道歉/拒绝文、纯声明文都会落到这里）", model, mode)
                .isTrue();

        // 判别性断言（避免假承重）：`searches >= 1` <b>不能</b>区分修复前后
        // ——修复前的风暴单格同样有 32 次成功，那个阈值在灾难下照样绿。
        // 能区分的是 transport error：实测 <b>341 → 0</b>（修复后每格都是 0）。
        assertThat(errors)
                .as("%s + %s 交付了 %d 次终态 transport 错误——「429 当终态 + 热重试文案」的"
                        + "风暴回归了（修复前单格 341 次、修复后 0 次；这是能区分修复前后的那个数）",
                        model, mode, errors)
                .isZero();
        assertThat(searches)
                .as("%s + %s 未发生任何成功检索（成功计数增量 0）——报告是凭参数记忆写的，"
                        + "不是检索得来的",
                        model, mode)
                .isGreaterThanOrEqualTo(1L);

        LOG.info(String.format(Locale.ROOT,
                "✅ %s + %s: 报告 %d 字符, notes/report 已落盘, 成功检索 %d 次, 429 %d 次, "
                        + "transport error %d 次, unparseable %d 次%n",
                model, mode, contentLen, searches, limited, errors, unparseable));
    }
}