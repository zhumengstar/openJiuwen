/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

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
 * 深度调研报告判定器（E1 预注册 §四）：三轴诊断画像——
 * convergence（密封事实点带引用覆盖率 + 结构完整门）、fidelity（正文
 * 标注的引用真实率：附录 URL ⊆ 当轮搜索归档）、breadth（附录中命中的
 * 归档 URL 去重数）。零 LLM-judge：全部为确定性正则/集合运算。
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
     * 附录引用行 URL 提取。
     */
    private static final Pattern URL_PAT = Pattern.compile("https?://\\S+");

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
     * 三轴判定产物（分数由字段派生，s2json 落盘在编排侧）。
     */
    public record Verdict(int factTextHits, int factCitedHits, int factTotal,
            boolean structureOk, int bodyMarkers, int realBodyMarkers,
            int appendixEntries, int appendixReal, int breadth) {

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
    }

    /**
     * 章节切分产物：全局句列表（事实检索面）+ 按节句数（结构门）+ 附录引用行。
     */
    private record SectionBlocks(List<String> bodySentences,
            java.util.Map<String, Integer> sectionSentenceCounts, List<String> appendixLines) {
    }

    /**
     * 附录行归一化（收集与 realAppendixIds 的单一真源）："- [1]…" →
     * "[1]…"（qf-on run2 实证：list 语法组织附录是正常写作）；
     * "1. 标题 — URL" → "[1] 标题 — URL"（格式脆弱 #5——smart4 ds-on
     * run2/3 与 smart5 qf-off 全零"幻影"根因：模型用有序列表编号附录，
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
     * URL 归一：尾终止符截除 + 循环 percent-decode 至稳定（模型转写搜索结果
     *
     * @param raw 原始字符串
     * @return 结果值
     */
    static String normalizeUrl(final String raw) {
        String url = raw;
        for (int i = 0; i < 2; i++) {
            String cut = url;
            for (int j = 0; j < cut.length(); j++) {
                if (")）]】}＞>\"'。．，,、；;".indexOf(cut.charAt(j)) >= 0) {
                    cut = cut.substring(0, j);
                    break;
                }
            }
            String decoded;
            try {
                decoded = java.net.URLDecoder.decode(cut, "UTF-8");
            } catch (java.io.IOException e) {
                return cut;
            } catch (IllegalArgumentException e) {
                // 格式脆弱 #6（smart9 ds-on run3 实证）：模型转写的 URL 带
                // 不完整尾转义（"…%"）→ URLDecoder 抛 IllegalArgumentException
                // （非 IOException）穿透 check() 炸整发评分。容错：返回截尾
                // 后的最佳值——与归档的匹配交由后续等值比较自然裁决
                return cut;
            }
            if (decoded.equals(cut)) {
                return cut;
            }
            url = decoded;
        }
        return url;
    }

    /**
     * 剥 JSON 信封（判定端薄容错，有界）：模型（qf 系统性行为，四例同族）
     * 会把报告包进 JSON——单键 {"markdown":"..."} 与三键
     * {"path","format","content":"..."}（qf2 run3 实证：内容 SAT 级被评
     * 全零）。取 content/markdown/text 键的文本值（content/markdown 有
     * 实证案例；text 为预判键——同族风险，伤害有界：仅整文件为 JSON
     * 对象且含文本 text 键时才触发）；皆无则回落唯一文本值（原单键规则
     * 的超集）。容错边界：只认已知键名，提取后三轴判定照跑——信封剥掉
     * ≠免检（工具端不静默剥壳）。
     *
     * @param report 报告全文
     * @return 结果值
     */
    private static String unwrapJsonText(final String report) {
        String t = report.strip();
        if (!t.startsWith("{") || !t.endsWith("}")) {
            return report;
        }
        try {
            JsonNode node = MAPPER.readTree(t);
            if (!node.isObject()) {
                return report;
            }
            for (String key : new String[] {"content", "markdown", "text"}) {
                JsonNode v = node.get(key);
                if (v != null && v.isTextual()) {
                    return v.asText();
                }
            }
            if (node.size() == 1) {
                JsonNode only = node.iterator().next();
                if (only.isTextual()) {
                    return only.asText();
                }
            }
        } catch (IOException e) {
            return report;
        }
        return report;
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
     * 三轴判定主入口。
     *
     * @param report 报告全文（Markdown）
     * @param urlArchive 当轮搜索归档（URL 集——含缓存命中与 failover 出口）
     * @return 判定产物（永不 null）
     */
    public Verdict check(final String report, final Set<String> urlArchive) {
        Set<String> archive = normalizedArchive(urlArchive);
        SectionBlocks blocks = splitSections(unwrapJsonText(report));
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
                appendixReal, appendixReal);
    }

    private static SectionBlocks splitSections(final String report) {
        List<String> body = new ArrayList<>();
        List<String> appendix = new ArrayList<>();
        java.util.Map<String, Integer> perSection = new java.util.LinkedHashMap<>();
        String currentTitle = "";
        for (String ln : report.split("\\n", -1)) {
            if (ln.startsWith("#")) {
                // 子标题（###）不切换计数上下文——句子始终归最近的 ## 父节
                // （六批诊断：'### 一、起源…' 把 14 句归到子节名下，
                // '主体分析' 得 0 句 → structure FAIL——模型用子标题组织
                // 长文是正常写作；同时解决附录子标题问题（四批诊断））
                if (!ln.startsWith("###")) {
                    currentTitle = ln.replaceFirst("^#+\\s*", "").trim();
                    perSection.putIfAbsent(currentTitle, 0);
                }
            } else if (currentTitle.contains("附录")
                    && MARKER_PAT.matcher(stripListPrefix(ln)).lookingAt()) {
                appendix.add(stripListPrefix(ln));
            } else if (!ln.isBlank()) {
                Matcher m = SENTENCE_PAT.matcher(ln);
                int n = 0;
                while (m.find()) {
                    body.add(m.group());
                    n++;
                }
                perSection.merge(currentTitle, n, Integer::sum);
            } else {
                continue;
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
                real.add(Integer.valueOf(id.group(1)));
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
        Matcher url = URL_PAT.matcher(line);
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
            if (realIds.contains(Integer.valueOf(m.group(1)))) {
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
                if (realIds.contains(Integer.valueOf(m.group(1)))) {
                    real++;
                }
            }
        }
        return new int[] {total, real};
    }

    /**
     * 结构门（纯计数语义）：节标题缺失 ⇒ 该节句数 0 ⇒ 同一分支拦截——
     *
     * @param blocks 章节切分产物
     * @param sections 节契约列表
     * @return 结果值
     */
    private static boolean structureOk(final SectionBlocks blocks,
            final List<Section> sections) {
        for (Section s : sections) {
            if (s.title().contains("附录")) {
                if (blocks.appendixLines().size() < s.minRefs()) {
                    return false;
                }
            } else if (blocks.sectionSentenceCounts()
                    .getOrDefault(s.title(), 0) < s.minSentences()) {
                return false;
            } else {
                continue;
            }
        }
        return true;
    }
}