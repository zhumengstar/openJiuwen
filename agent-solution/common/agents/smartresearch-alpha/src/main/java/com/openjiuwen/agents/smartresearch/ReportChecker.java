/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 深度调研报告判定器：三轴诊断画像——
 * convergence（密封事实点带引用覆盖率 + 结构完整门）、fidelity（正文
 * 标注的引用真实率：附录 URL ⊆ 当轮搜索归档）、breadth（附录中
 * 命中归档的引用行数，与 appendixReal 同值——当前同一度量的两个别名）。零 LLM-judge：全部为确定性正则/集合运算。
 *
 * <p>引用协议（与任务语句冻结同源）：正文事实句内嵌 {@code [n]} 标注；
 * 附录节每引用一行 {@code [n] title — url}；URL ∈ 当轮搜索归档才算真实。
 *
 * @since 2026-09
 */
public final class ReportChecker {
    /**
     * 正文引用标注形态（[3] 式——与附录行首同款）。
     */
    private static final Pattern MARKER_PAT = Pattern.compile("\\[(\\d+)]");

    /**
     * 有序列表前缀（附录行数字编号：1. / 1、/ 1)）——格式脆弱 #5。
     * 顿号/右括号后允许无空格（CJK 惯例"12、标题"）；句点后须空格
     */
    private static final Pattern ORDERED_PREFIX =
            Pattern.compile("^(\\d{1,3})(?:[、)]|\\.\\s+)");

    /**
     * 句切分（中英句读+换行残留，非空即句）。
     */
    private static final Pattern SENTENCE_PAT =
            Pattern.compile("[^。！？!?；;\\n]+[。！？!?；;]?");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(ReportChecker.class.getName());

    private final List<Fact> facts;
    private final List<Section> sections;

    private ReportChecker(final JsonNode root) {
        facts = new ArrayList<>();
        for (JsonNode f : root.path("facts")) {
            List<Pattern> variants = new ArrayList<>();
            for (JsonNode v : f.path("variants")) {
                variants.add(Pattern.compile(v.asText()));
            }
            facts.add(new Fact(f.path("id").asText(), variants));
        }
        sections = new ArrayList<>();
        for (JsonNode s : root.path("outline")) {
            sections.add(new Section(s.path("title").asText(),
                    s.path("minSentences").asInt(0), s.path("minRefs").asInt(0)));
        }
    }

    /**
     * 密封事实点（id + 变体正则族）。
     *
     * @param id       事实标识
     * @param variants 匹配变体
     */
    private record Fact(String id, List<Pattern> variants) {
    }

    /**
     * 节契约（标题 + 最少句数/引用数）。
     *
     * @param title       节标题
     * @param minSentences 最少句数
     * @param minRefs      最少引用数
     */
    private record Section(String title, int minSentences, int minRefs) {
    }

    /**
     * 安全整数解析（防御模型输出超长数字标记——[2026092612345] 形态会使
     * Integer.valueOf 抛 NumberFormatException 炸整场判定）。超 int 范围
     * 返回 -1（不匹配任何附录 id——保守降级为非标记，不 crash）。
     *
     * @param digits 数字标记文本
     * @return 解析出的整数；超长或非法时返回 -1（哨兵不入真实 id 集，见 realAppendixIds）
     */
    private static int parseIntSafe(final String digits) {
        if (digits.length() > 9) {
            return -1;
        }
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * 三轴判定产物（分数由字段派生，s2json 落盘在编排侧）。
     */
    public record Verdict(int factTextHits, int factCitedHits, int factTotal,
            boolean structureOk, int bodyMarkers, int realBodyMarkers,
            int appendixEntries, int appendixReal) {

        /**
         * convergence 主口径：带真实引用的事实点覆盖率
         * （引用强制——把"知道"逼成"检索"）。
         *
         * @return 结果值
         */
        public double convergence() {
            return factTotal == 0 ? 0.0 : (double) factCitedHits / factTotal;
        }

        /**
         * fidelity：正文标注的引用真实率（分母为 0 时诚实返回 0——无标注即不真实）。
         *
         * @return 结果值
         */
        public double fidelity() {
            return bodyMarkers == 0 ? 0.0 : (double) realBodyMarkers / bodyMarkers;
        }

        /**
         * breadth 轴的对外别名（附录真实条目数）——与 appendixReal 同一度量，
         * 单一存储字段 + 派生访问器，s2json 沿用 breadth 字段名不变。
         *
         * @return 附录真实条目数
         */
        public int breadth() {
            return appendixReal;
        }
    }

    /**
     * 章节切分产物：全局句列表（事实检索面）+ 按节句数（结构门）+ 附录引用行。
     */
    private record SectionBlocks(List<String> bodySentences,
            java.util.Map<String, Integer> sectionSentenceCounts, List<String> appendixLines) {
    }

    /**
     * 附录行归一化（收集与 realAppendixIds 的单一真源）："- [1]…" →
     * "[1]…"（实测：模型常用有序列表组织附录）；
     * "1. 标题 — URL" → "[1] 标题 — URL"（格式脆弱点：曾导致引用
     * 计数全零的根因——模型用有序列表编号附录，
     * MARKER_PAT 对数字前缀失明 → appendixEntries=0 连锁 structure/
     * fidelity/breadth/convergence 全零，而正文解析其实良好
     * （factTextHits=10）。数字前缀仅在附录行上归一——正文 [n] 协议
     * 保持严格（中文数字引用【十七】仍判不合规，协议执法不放松）。
     *
     * @param ln 附录行文本
     * @return 结果值
     */
    static String stripListPrefix(final String ln) {
        String t = ln.strip();
        if (t.startsWith("- ") || t.startsWith("* ")) {
            t = t.substring(2);
        }
        java.util.regex.Matcher ord = ORDERED_PREFIX.matcher(t);
        if (ord.find()) {
            t = "[" + ord.group(1) + "] " + t.substring(ord.end()).stripLeading();
        }
        return t;
    }

    /**
     * URL 归一——纯委托 {@link SmartResearchRails#normalizeUrl}。抓取正则同样共用 {@link SmartResearchRails#URL_PAT}：
     * 判定器与门对「哪些子串算 URL、归一成什么键」必须是同一答案。
     *
     * <p>有意保留这层同名入口而不是让调用点直接引用 rail 的方法：判定器是独立的离线评分面，
     * 保留自己的入口名 + 单测 {@code reportCheckerAndRailsShareOneUrlNormalization} 是「不许再复制一份实现」
     * 的活文档；曾是逐字复制的两份且已漂移（这边补了不完整 % 转义的容错、rail 那边没有）。
     *
     * @param raw 原始字符串
     * @return 归一后的 URL
     */
    static String normalizeUrl(final String raw) {
        return SmartResearchRails.normalizeUrl(raw);
    }

    /**
     * 从密封答案资源构造判定器。
     *
     * @param resourcePath 密封 JSON 的 classpath 路径（如 bench/rpt/rpt1-sealed.json）
     * @return 装载好的判定器
     * @throws IOException 资源缺失或 JSON 不合法（fail-loud——密封答案是判定的地基）
     */
    public static ReportChecker load(final String resourcePath) throws IOException {
        try (InputStream in = ReportChecker.class.getClassLoader()
                .getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IOException("sealed answers not found: " + resourcePath);
            }
            return new ReportChecker(MAPPER.readTree(in));
        }
    }

    /**
     * 从密封 JSON 文本构造判定器（测试侧自建夹具入口——与 {@link #load(String)}
     * 同一份解析，不绕过任何归一逻辑）。
     *
     * @param json 密封 JSON 文本（facts/outline 同 load 的资源格式）
     * @return 装载好的判定器
     */
    static ReportChecker fromJson(final String json) {
        try {
            return new ReportChecker(MAPPER.readTree(json));
        } catch (IOException e) {
            throw new IllegalArgumentException("非法密封 JSON: " + e.getMessage(), e);
        }
    }

    /**
     * 三轴判定主入口。
     *
     * @param report 报告全文（Markdown）
     * @param urlArchive 当轮搜索归档（URL 集——含缓存命中与 failover 出口）
     * @return 判定产物（永不 null）
     */
    public Verdict check(final String report, final Set<String> urlArchive) {
        Set<String> archive = normalizedArchive(urlArchive);
        SectionBlocks blocks = splitSections(report);
        Set<Integer> realIds = realAppendixIds(blocks.appendixLines(), archive);
        int text = 0;
        int cited = 0;
        for (Fact f : facts) {
            String hit = factSentence(f, blocks.bodySentences()).orElse(null);
            if (hit == null) {
                continue;
            }
            text++;
            if (sentenceHasRealMarker(hit, realIds)) {
                cited++;
            }
        }
        boolean structure = structureOk(blocks, sections);
        int[] markers = bodyMarkerCounts(blocks.bodySentences(), realIds);
        int appendixReal = countAppendixReal(blocks.appendixLines(), archive);
        return new Verdict(text, cited, facts.size(), structure,
                markers[0], markers[1], blocks.appendixLines().size(),
                appendixReal);
    }

    private static SectionBlocks splitSections(final String report) {
        List<String> body = new ArrayList<>();
        List<String> appendix = new ArrayList<>();
        java.util.Map<String, Integer> perSection = new java.util.LinkedHashMap<>();
        String currentTitle = "";
        boolean currentIsAppendix = false;
        for (String ln : report.split("\\n", -1)) {
            if (ln.startsWith("#")) {
                // 子标题（###）不切换计数上下文——句子始终归最近的 ## 父节
                // （实测：'### 一、起源…' 把 14 句归到子节名下，
                // '主体分析' 得 0 句 → structure FAIL——模型用子标题组织
                // 长文是正常写作；同一机制也解决了附录子标题问题）
                if (!ln.startsWith("###")) {
                    currentTitle = ln.replaceFirst("^#+\\s*", "").trim();
                    perSection.putIfAbsent(currentTitle, 0);
                    // 附录判据与门共用同一份实现（SmartResearchRails.isAppendixHeading）：
                    // 标题以「附录」开头，而非含该子串——正文标题「各厂商附录对比」
                    // 不再把其后行误计入附录评分面（判据变更的分界批次记 实验证据记录）
                    currentIsAppendix = SmartResearchRails.isAppendixHeading(ln);
                }
            } else if (currentIsAppendix) {
                // 附录节内：只收 [n] 标记行；非标记的散文行不进正文评分面（fidelity/
                // convergence 的口径是「正文标注」——散文里的 [n] 不计入 bodyMarkers，
                // 附录标题文本也不进事实点检索面）。rail 侧对附录内所有非 # 行扫 URL
                // 是另一口径（门宽、评分窄——刻意分层：门多拒不伤离线判分）
                String stripped = stripListPrefix(ln);
                if (MARKER_PAT.matcher(stripped).lookingAt()) {
                    appendix.add(stripped);
                }
            } else if (!ln.isBlank()) {
                Matcher m = SENTENCE_PAT.matcher(ln);
                int n = 0;
                while (m.find()) {
                    body.add(m.group());
                    n++;
                }
                perSection.merge(currentTitle, n, Integer::sum);
            } else {
                LOG.fine("[splitSections] 空行不参与切分");
            }
        }
        return new SectionBlocks(body, perSection, appendix);
    }

    private static java.util.Optional<String> factSentence(final Fact fact,
            final List<String> sentences) {
        for (String s : sentences) {
            for (Pattern v : fact.variants()) {
                if (v.matcher(s).find()) {
                    return java.util.Optional.of(s);
                }
            }
        }
        return java.util.Optional.empty();
    }

    private static Set<Integer> realAppendixIds(final List<String> lines,
            final Set<String> urlArchive) {
        Set<Integer> real = new HashSet<>();
        for (String ln : lines) {
            Matcher id = MARKER_PAT.matcher(ln);
            if (id.lookingAt() && lineHasArchivedUrl(ln, urlArchive)) {
                int parsed = parseIntSafe(id.group(1));
                if (parsed >= 0) {
                    // -1 哨兵（≥10 位标记的降级值）不入集——否则任意两个不同的超长 id
                    // 都解析为 -1 互认成真实引用，虚高 fidelity/convergence
                    real.add(parsed);
                }
            }
        }
        return real;
    }

    private static int countAppendixReal(final List<String> lines,
            final Set<String> urlArchive) {
        int n = 0;
        for (String ln : lines) {
            if (lineHasArchivedUrl(ln, urlArchive)) {
                n++;
            }
        }
        return n;
    }

    private static boolean lineHasArchivedUrl(final String line,
            final Set<String> archive) {
        Matcher url = SmartResearchRails.URL_PAT.matcher(line);
        while (url.find()) {
            if (archive.contains(normalizeUrl(url.group()))) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> normalizedArchive(final Set<String> urlArchive) {
        Set<String> out = new HashSet<>();
        for (String u : urlArchive) {
            out.add(normalizeUrl(u));
        }
        return out;
    }

    private static boolean sentenceHasRealMarker(final String sentence,
            final Set<Integer> realIds) {
        Matcher m = MARKER_PAT.matcher(sentence);
        while (m.find()) {
            if (realIds.contains(parseIntSafe(m.group(1)))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 正文标注计数：[总标注数, 命中真实引用的标注数]。
     *
     * @param sentences 句列表
     * @param realIds 真实引用编号集
     * @return 结果值
     */
    private static int[] bodyMarkerCounts(final List<String> sentences,
            final Set<Integer> realIds) {
        int total = 0;
        int real = 0;
        for (String s : sentences) {
            Matcher m = MARKER_PAT.matcher(s);
            while (m.find()) {
                total++;
                if (realIds.contains(parseIntSafe(m.group(1)))) {
                    real++;
                }
            }
        }
        return new int[] {total, real};
    }

    /**
     * 结构门（纯计数语义）：节标题缺失 ⇒ 该节句数 0 ⇒ 同一分支拦截。
     *
     * @param blocks 章节切分产物
     * @param sections 节契约列表
     * @return 结果值
     */
    private static boolean structureOk(final SectionBlocks blocks,
            final List<Section> sections) {
        for (Section s : sections) {
            // 大纲标题与行级切分共用同一份附录谓词（isAppendixHeading 前缀匹配）：
            // contains 子串会把「各厂商附录对比」这类正文节误判为附录节，
            // 按附录口径（minRefs）而非句数口径评估——与行级切分行为分叉。
            if (SmartResearchRails.isAppendixHeading(s.title())) {
                if (blocks.appendixLines().size() < s.minRefs()) {
                    return false;
                }
            } else if (blocks.sectionSentenceCounts()
                    .getOrDefault(s.title(), 0) < s.minSentences()) {
                return false;
            } else {
                LOG.fine("[structureOk] 节达标：" + s.title());
            }
        }
        return true;
    }
}