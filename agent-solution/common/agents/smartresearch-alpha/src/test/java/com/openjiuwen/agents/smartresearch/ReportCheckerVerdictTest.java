/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * {@link ReportChecker} 三轴（convergence / fidelity / structure）的直接确定性测试
 * ——判分仪器此前只锁了两个共享纯函数（归一/附录判据），check() 的计算路径零直接用例：
 * fidelity 恒返 1.0 这类回归会让全部 gated 判分静默失真而离线全绿（终态复审 L2 空洞二）。
 *
 * <p>用例全部确定性：构造已知形态的迷你报告（不依赖密封夹具的主题内容——本类
 * 用自建 mini 夹具形态直接调 check 语义？否——check 的 facts 来自 load 的密封件，
 * 故用真实夹具 {@code bench/rpt/rpt1-sealed.json}（12 事实点、四节大纲）+ 构造
 * 极端报告（全空/全命中形态）锁计算路径的方向与边界）。
 *
 * <p>断言口径：只锁分数的**方向/边界/恒等关系**（三轴间约束），不把夹具的
 * 逐事实细节钉成基准（那会让夹具演化即红）。
 */
class ReportCheckerVerdictTest {
    private static final String FIXTURE = "bench/rpt/rpt1-sealed.json";

    private static ReportChecker loaded() {
        try {
            return ReportChecker.load(FIXTURE);
        } catch (java.io.IOException e) {
            throw new AssertionError("夹具应可加载（classpath：" + FIXTURE + "）", e);
        }
    }

    /**
     * 空报告：三轴全部落底（fidelity 分母 0 ⇒ 0 的诚实语义）。
     */
    @Test
    void emptyReportScoresZeroOnAllAxes() {
        ReportChecker.Verdict v = loaded().check("", java.util.Set.of());
        assertThat(v.factTotal()).isEqualTo(12);
        assertThat(v.factTextHits()).isZero();
        assertThat(v.convergence()).isZero();
        assertThat(v.fidelity()).isZero();
        assertThat(v.structureOk()).isFalse();
        assertThat(v.appendixEntries()).isZero();
    }

    /**
     * 附录去重口径：同一 URL 多行附录按行数计 entries、real 计命中数——验证两个口径量纲不同。
     */
    @Test
    void appendixRealCountsRowsWhileArchiveIsASet() {
        String url = "https://example.com/arm";
        String report = "# 报告\n## 附录\n[1] ARM — " + url + "\n"
                + "[2] ARM again — " + url + "\n";
        ReportChecker.Verdict v = loaded().check(report, java.util.Set.of(url));
        assertThat(v.appendixEntries()).isEqualTo(2);
        assertThat(v.appendixReal()).isEqualTo(2);
    }

    /**
     * 归档缺该 URL：appendixReal=0 且正文 [1] 标注不计入 real（fidelity=0）。
     */
    @Test
    void unarchivedAppendixUrlYieldsZeroFidelity() {
        String report = "# 报告\n## 主体分析\nARM 于 1985 年由 Acorn 起源 [1]。\n"
                + "## 附录\n[1] ARM — https://not-archived.example/x\n";
        ReportChecker.Verdict v = loaded().check(report, java.util.Set.of());
        assertThat(v.appendixReal()).isZero();
        assertThat(v.bodyMarkers()).isEqualTo(1);
        assertThat(v.realBodyMarkers()).isZero();
        assertThat(v.fidelity()).isZero();
    }

    /**
     * 归档在册：正文命中事实点 + 带真实标注 ⇒ convergence/fidelity 双正——计算路径正向导通。
     */
    @Test
    void archivedUrlWithFactHitWiresBothAxesPositive() {
        String url = "https://example.com/arm-history";
        String report = "# 报告\n## 主体分析\nARM 于 1985 年由 Acorn 起源 [1]。\n"
                + "## 附录\n[1] ARM — " + url + "\n";
        ReportChecker.Verdict v = loaded().check(report, java.util.Set.of(url));
        assertThat(v.factTextHits()).isGreaterThanOrEqualTo(1);
        assertThat(v.factCitedHits()).isGreaterThanOrEqualTo(1);
        assertThat(v.convergence()).isGreaterThan(0.0);
        assertThat(v.fidelity()).isGreaterThan(0.0).isLessThanOrEqualTo(1.0);
    }

    /**
     * 结构门：四节齐 + 各节句数达标才 structureOk——缺「附录」节即红。
     */
    @Test
    void structureRequiresAllOutlineSectionsIncludingAppendix() {
        String reportNoAppendix = "# 报告\n## 背景与核心问题\n"
                + "一句。两句。三句。\n## 主体分析\n一句。两句。三句。四句。五句。六句。七句。八句。九句。十句。\n"
                + "## 对比结论\n一句。两句。三句。\n";
        assertThat(loaded().check(reportNoAppendix, java.util.Set.of()).structureOk()).isFalse();

        String withAppendix = reportNoAppendix + "## 附录\n[1] a — https://e.com/1\n"
                + "[2] b — https://e.com/2\n[3] c — https://e.com/3\n"
                + "[4] d — https://e.com/4\n[5] e — https://e.com/5\n[6] f — https://e.com/6\n";
        ReportChecker.Verdict v = loaded().check(withAppendix, java.util.Set.of(
                "https://e.com/1", "https://e.com/2", "https://e.com/3",
                "https://e.com/4", "https://e.com/5", "https://e.com/6"));
        assertThat(v.structureOk()).isTrue();
    }

    /**
     * stripListPrefix：模型用有序列表编号附录时归一为 [n] 形态——曾致引用计数全零的根因。
     */
    @Test
    void stripListPrefixNormalizesOrderedListAppendix() {
        String url = "https://example.com/arm-history";
        String report = "# Report\n## Main\nARM originated in 1985 by Acorn [1].\n"
                + "## 附录\n1. ARM — " + url + "\n";
        ReportChecker.Verdict v = loaded().check(report, java.util.Set.of(url));
        assertThat(v.appendixEntries()).as("有序列表前缀应被归一并计入附录").isEqualTo(1);
        assertThat(v.appendixReal()).isEqualTo(1);
    }

    /**
     * convergence 分子判别：text>0 且 cited=0 的形态（知道但没真引——引用强制口径的核心区分）。
     */
    @Test
    void convergenceDistinguishesTextHitWithoutCitedMarker() {
        String report = "# Report\n## Main\nARM originated in 1985 by Acorn [9].\n"
                + "## 附录\n[9] Dead — https://not-archived.example/x\n";
        ReportChecker.Verdict v = loaded().check(report, java.util.Set.of());
        assertThat(v.factTextHits()).as("事实点应命中（text>0）").isGreaterThanOrEqualTo(1);
        assertThat(v.factCitedHits()).as("但引用标记不在真实附录集（cited=0）").isZero();
        assertThat(v.convergence()).as("convergence 分子必须是 cited 而非 text").isZero();
    }

    /**
     * structureOk 执法分支：附录节 minRefs 不达标即 structure 红。
     */
    @Test
    void structureEnforcesAppendixMinRefs() {
        // 中文标题与密封夹具大纲精确匹配（背景与核心问题 3 句/主体分析 10 句/对比结论 3 句/附录 minRefs=6）
        String report = "# 报告\n## 背景与核心问题\n一句。两句。三句。\n"
                + "## 主体分析\n一句。两句。三句。四句。五句。六句。七句。八句。九句。十句。\n"
                + "## 对比结论\n一句。两句。三句。\n"
                + "## 附录\n[1] a — https://e.com/1\n[2] b — https://e.com/2\n";
        assertThat(loaded().check(report, java.util.Set.of(
                "https://e.com/1", "https://e.com/2")).structureOk())
                .as("附录 minRefs=6，只 2 条应 structure 红").isFalse();
    }

    /**
     * structureOk 正文节执法分支的判别锁：附录达标但正文节句数不足 ⇒ structure 红。
     * 此前全部 structure 断言只经附录分支变红（正文分支删除全套件仍绿——单边锁）。
     */
    @Test
    void structureEnforcesBodySectionMinSentencesWhenAppendixIsFull() {
        String fullAppendix = "## 附录\n[1] a — https://e.com/1\n[2] b — https://e.com/2\n"
                + "[3] c — https://e.com/3\n[4] d — https://e.com/4\n"
                + "[5] e — https://e.com/5\n[6] f — https://e.com/6\n";
        java.util.Set<String> archive = java.util.Set.of(
                "https://e.com/1", "https://e.com/2", "https://e.com/3",
                "https://e.com/4", "https://e.com/5", "https://e.com/6");
        // 主体分析 9 句（契约 10）：附录分支绿，唯一能变红的分支是正文句数执法
        String shortBody = "# 报告\n## 背景与核心问题\n一句。两句。三句。\n"
                + "## 主体分析\n一句。两句。三句。四句。五句。六句。七句。八句。九句。\n"
                + "## 对比结论\n一句。两句。三句。\n" + fullAppendix;
        assertThat(loaded().check(shortBody, archive).structureOk())
                .as("附录 6 条齐全但主体分析仅 9 句（契约 10）应 structure 红").isFalse();

        // 边界：恰好 10 句 → 绿（防过严）
        String exactBody = "# 报告\n## 背景与核心问题\n一句。两句。三句。\n"
                + "## 主体分析\n一句。两句。三句。四句。五句。六句。七句。八句。九句。十句。\n"
                + "## 对比结论\n一句。两句。三句。\n" + fullAppendix;
        assertThat(loaded().check(exactBody, archive).structureOk())
                .as("各节恰好达标应 structure 绿").isTrue();
    }

    /**
     * breadth 别名锁（appendixReal 的对外别名——单行变异面：改 return appendixEntries 在此红）。
     */
    @Test
    void breadthAliasTracksAppendixRealIncludingZeroForm() {
        ReportChecker.Verdict zero = loaded().check(
                "# 报告\n## 主体分析\nARM [1]。\n## 附录\n[1] a — https://not-archived.example/x\n",
                java.util.Set.of());
        assertThat(zero.breadth()).as("real=0 形态别名一致").isEqualTo(zero.appendixReal()).isZero();
        ReportChecker.Verdict pos = loaded().check(
                "# 报告\n## 附录\n[1] a — https://e.com/1\n", java.util.Set.of("https://e.com/1"));
        assertThat(pos.breadth()).as("real>0 形态别名一致").isEqualTo(pos.appendixReal()).isEqualTo(1);
    }

    /**
     * 超长标记哨兵不互认：正文 [8888888888] 与附录 [9999999999] 是两个不同的降级 -1——
     * 附录 URL 归档不得让正文的超长标记被判真实（-1 哨兵不入真实 id 集）。
     */
    @Test
    void oversizedMarkerSentinelsDoNotCrossMatch() {
        String report = "# 报告\n## 主体分析\nARM [8888888888].\n"
                + "## 附录\n[9999999999] x — https://e.com/1\n";
        ReportChecker.Verdict v = loaded().check(report, java.util.Set.of("https://e.com/1"));
        assertThat(v.bodyMarkers()).as("正文超长标记被识别").isEqualTo(1);
        assertThat(v.realBodyMarkers())
                .as("不同超长 id 不得互认真实（-1 哨兵碰撞面）").isZero();
        assertThat(v.fidelity()).as("哨兵不互认 ⇒ fidelity=0").isZero();
    }

    /**
     * 附录散文行不进正文评分面：附录节内非 [n] 标记行（如「参见 [1] 与 [2]」）里的
     * 标记不得计入 bodyMarkers/fidelity 分母——fidelity 口径是「正文标注的引用真实率」。
     */
    @Test
    void appendixProseDoesNotInflateBodyMarkers() {
        String url = "https://example.com/arm";
        String report = "# 报告\n## 主体分析\nARM 于 1985 年由 Acorn 起源 [1]。\n"
                + "## 附录\n参见 [1] 与 [2] 的交叉比对。\n[1] ARM — " + url + "\n";
        ReportChecker.Verdict v = loaded().check(report, java.util.Set.of(url));
        assertThat(v.bodyMarkers())
                .as("附录散文行的 [1]/[2] 不计入 bodyMarkers（fidelity 分母不被附录撑大）")
                .isEqualTo(1);
        assertThat(v.fidelity())
                .as("分母=正文 1 个标记、分子=1 真实 ⇒ fidelity=1.0")
                .isEqualTo(1.0);
    }

    /**
     * 大纲标题的附录谓词与行级切分同源（isAppendixHeading 前缀匹配）：
     * 正文节标题含「附录」子串（如「各厂商附录对比」）不得按附录节口径评估。
     */
    @Test
    void outlineTitleContainingAppendixSubstringIsStillABodySection() {
        // 密封大纲不含此类标题，用 API 级夹具构造：正文节「各厂商附录对比」只 1 句（minSentences 3）
        ReportChecker checker = ReportChecker.fromJson("""
                {"topic":"t","facts":[{"text":"x","variants":["x"]}],
                 "outline":[{"title":"各厂商附录对比","minSentences":3}],
                 "minRefs":0}
                """);
        String oneSentence = "# 报告\n## 各厂商附录对比\n一句。\n";
        assertThat(checker.check(oneSentence, java.util.Set.of()).structureOk())
                .as("含「附录」子串的正文节应按句数口径执法（1<3 → 红），"
                        + "而非按附录口径（appendixLines 0>=0 → 误绿）").isFalse();
    }

    /**
     * parseIntSafe 守卫：超长数字标记（≥10 位）不得炸整场判定（id 降级 -1 不崩溃）。
     */
    @Test
    void oversizedDigitMarkerDoesNotCrash() {
        String report = "# 报告\n## 主体分析\nARM [9999999999].\n"
                + "## 附录\n[9999999999] x — https://e.com/1\n";
        // 守卫行为是防 NumberFormatException 崩溃——标记被正则识别、URL 按归档判定
        ReportChecker.Verdict v = loaded().check(report, java.util.Set.of("https://e.com/1"));
        assertThat(v.appendixEntries()).as("标记被正则识别为附录行").isEqualTo(1);
        assertThat(v.appendixReal()).as("URL 在归档 → real=1（appendixReal 按 URL 判定非按 id）").isEqualTo(1);
    }
}