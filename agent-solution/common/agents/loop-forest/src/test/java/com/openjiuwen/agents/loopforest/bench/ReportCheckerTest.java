/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Set;

/**
 * ReportChecker 判定器测试（E1 装置承重层）：三轴判定的确定性锁定——
 * 变体命中、引用强制（事实句须带真实标注）、假引用检出、按节结构门、
 * load fail-loud。每断言对应判定器的一个可独立变异分支。
 */
class ReportCheckerTest {
    private static final Set<String> ARCHIVE = Set.of(
            "https://example.com/arm-history", "https://example.com/riscv-spec",
            "https://example.com/arm-mobile", "https://example.com/riscv-iot",
            "https://example.com/toolchain", "https://example.com/server-chip");

    /**
     * 报告样本（合规形态：节齐/事实带真实引用/附录 URL 在档）。
     */
    private static final String GOOD_REPORT = "# 背景与核心问题\n"
            + "指令集架构是芯片生态的根基。ARM 与 RISC-V 代表了两种路线。"
            + "本报告对比两者的技术路线与商业逻辑。\n"
            + "# 主体分析\n"
            + "ARM 由 Acorn Computers 于 1985 年推出，现归软银体系 [1]。"
            + "其商业模式以 IP 授权与版税为核心 [1]。"
            + "RISC-V 于 2010 年诞生于伯克利，采用开放免版税的指令集设计 [2]。"
            + "治理上由 RISC-V 国际基金会主导标准演进 [2]。"
            + "ARM 长期主导手机与移动市场 [1]。"
            + "RISC-V 则在嵌入式与 IoT 领域快速渗透 [2]。"
            + "生态方面两者均依赖成熟工具链与编译器支持 [1]。"
            + "64 位时代由 ARMv8 开启，RISC-V 以 RVA profile 应对 [2]。"
            + "国内玄铁等自研核心加速了 RISC-V 落地 [2]。"
            + "服务器与数据中心成为双方争夺的新战场 [2]。\n"
            + "# 对比结论\n"
            + "ARM 胜在成熟生态与商业确定性。RISC-V 胜在开放与成本。"
            + "两者将长期共存分层竞争。\n"
            + "# 附录\n"
            + "[1] ARM 历史 — https://example.com/arm-history\n"
            + "[2] RISC-V 规范 — https://example.com/riscv-spec\n"
            + "[3] ARM 移动市场份额 — https://example.com/arm-mobile\n"
            + "[4] RISC-V IoT 采用 — https://example.com/riscv-iot\n"
            + "[5] 工具链对比 — https://example.com/toolchain\n"
            + "[6] 数据中心芯片 — https://example.com/server-chip\n";

    /**
     * 合规报告：convergence 高、fidelity=1、结构过门。
     *
     * @throws IOException if the operation fails
     */
    @Test
    void goodReportScoresHighOnAllAxes() throws IOException {
        ReportChecker c = ReportChecker.load("bench/rpt/rpt1-sealed.json");
        ReportChecker.Verdict v = c.check(GOOD_REPORT, ARCHIVE);
        assertThat(v.structureOk()).as("四节齐+最低句数过门").isTrue();
        assertThat(v.factTextHits()).as("12 点中样本覆盖约 8 点").isGreaterThanOrEqualTo(8);
        assertThat(v.convergence()).as("命中事实全部带真实引用").isGreaterThan(0.6);
        assertThat(v.fidelity()).as("正文标注全部真实").isEqualTo(1.0);
        assertThat(v.breadth()).as("附录六条全部命中归档").isEqualTo(6);
    }

    /**
     * 假引用检出：附录 URL 不在当轮归档 → fidelity=0、convergence 归零。
     *
     * @throws IOException IO 异常
     */
    @Test
    void fabricatedCitationKillsFidelityAndConvergence() throws IOException {
        ReportChecker c = ReportChecker.load("bench/rpt/rpt1-sealed.json");
        String report = GOOD_REPORT
                .replace("https://example.com/arm-history", "https://hallucinated.example.org");
        ReportChecker.Verdict good = c.check(GOOD_REPORT, ARCHIVE);
        ReportChecker.Verdict v = c.check(report, ARCHIVE);
        assertThat(v.appendixReal()).as("假 URL 不计入真实附录（6 条中 1 条伪造）").isEqualTo(5);
        assertThat(v.convergence()).as("引用强制：[1] 失效则其支撑的事实点掉出覆盖")
                .isLessThan(good.convergence());
        assertThat(v.fidelity()).as("[1] 标注失效 → 真实率跌破 1").isLessThan(1.0);
    }

    /**
     * 事实无标注：文本命中但句内无 [n] → textHits 计、citedHits 不计。
     *
     * @throws IOException IO 异常
     */
    @Test
    void uncitedFactCountsTextOnly() throws IOException {
        ReportChecker c = ReportChecker.load("bench/rpt/rpt1-sealed.json");
        String report = GOOD_REPORT.replace("于 1985 年推出，现归软银体系 [1]",
                "于 1985 年推出，现归软银体系");
        ReportChecker.Verdict v = c.check(report, ARCHIVE);
        ReportChecker.Verdict good = c.check(GOOD_REPORT, ARCHIVE);
        assertThat(v.factTextHits()).as("文本命中仍计").isEqualTo(good.factTextHits());
        assertThat(v.factCitedHits()).as("该句同时承载 F01/F06 两点 → cited 降 2")
                .isEqualTo(good.factCitedHits() - 2);
    }

    /**
     * 结构门按节计数：删掉一个节标题 → structureOk=false。
     *
     * @throws IOException IO 异常
     */
    @Test
    void missingSectionFailsStructure() throws IOException {
        ReportChecker c = ReportChecker.load("bench/rpt/rpt1-sealed.json");
        String report = GOOD_REPORT.replace("# 对比结论", "# 其他");
        assertThat(c.check(report, ARCHIVE).structureOk()).isFalse();
    }

    /**
     * 空报告的诚实零分（不抛异常、不 null）。
     *
     * @throws IOException IO 异常
     */
    @Test
    void emptyReportScoresZeroGracefully() throws IOException {
        ReportChecker c = ReportChecker.load("bench/rpt/rpt1-sealed.json");
        ReportChecker.Verdict v = c.check("", ARCHIVE);
        assertThat(v.structureOk()).isFalse();
        assertThat(v.convergence()).isZero();
        assertThat(v.fidelity()).isZero();
    }

    /**
     * JSON 包装剥离：{"markdown": "..."} 形态（工具卡 object 语义诱导）与
     *
     * @throws IOException IO 异常
     */
    @Test
    void jsonWrappedReportJudgedSameAsBare() throws IOException {
        ReportChecker c = ReportChecker.load("bench/rpt/rpt1-sealed.json");
        String wrapped = "{\"markdown\":\""
                + GOOD_REPORT.replace("\\", "\\\\").replace("\"", "\\\"")
                        .replace("\n", "\\n") + "\"}";
        ReportChecker.Verdict bare = c.check(GOOD_REPORT, ARCHIVE);
        ReportChecker.Verdict wrappedV = c.check(wrapped, ARCHIVE);
        assertThat(wrappedV.structureOk()).as("包装形态判定等价-结构")
                .isEqualTo(bare.structureOk());
        assertThat(wrappedV.factCitedHits()).as("包装形态判定等价-事实")
                .isEqualTo(bare.factCitedHits());
        assertThat(wrappedV.fidelity()).isEqualTo(bare.fidelity());
    }

    /**
     * 格式脆弱 #6 回归锁（smart9 ds-on run3 实证）：带不完整尾转义
     * （"…%"/"…%2"）的 URL 不得炸评分——容错返回截尾值。全套 check()
     * 在含畸形 URL 的报告上须完整走完并给出诚实判定。
     *
     * @throws IOException IO 异常
     */
    @Test
    void malformedEscapeUrlDoesNotCrashScoring() throws IOException {
        assertThat(ReportChecker.normalizeUrl("https://a.example.com/x%"))
                .isEqualTo("https://a.example.com/x%");
        assertThat(ReportChecker.normalizeUrl("https://b.example.com/y%2"))
                .isEqualTo("https://b.example.com/y%2");
        ReportChecker c = ReportChecker.load("bench/rpt/rpt1-sealed.json");
        String report = GOOD_REPORT.replace(
                "https://example.com/riscv-spec",
                "https://example.com/riscv-spec%");
        ReportChecker.Verdict v = c.check(report, ARCHIVE);
        assertThat(v.structureOk())
                .as("畸形 URL 只影响该条匹配，不炸整发评分")
                .isTrue();
    }

    /**
     * URL 双重编码归一：附录 %25 形态命中未编码归档（冒烟 R0 附录 [2] 实证）。
     *
     * @throws IOException IO 异常
     */
    @Test
    void doubleEncodedAppendixUrlMatchesArchive() throws IOException {
        ReportChecker c = ReportChecker.load("bench/rpt/rpt1-sealed.json");
        String report = GOOD_REPORT.replace("https://example.com/riscv-spec",
                "https://example.com/riscv%252Dspec");
        ReportChecker.Verdict v = c.check(report, ARCHIVE);
        assertThat(v.appendixReal()).as("双编码 URL 经 decode 归一后全部命中（6 条无一失配）")
                .isEqualTo(6);
        assertThat(v.fidelity()).as("对应标注仍真实").isGreaterThan(0.0);
    }

    /**
     * 三键信封剥离：{"path","format","content":"..."} 形态（qf2 run3 实证：
     *
     * @throws IOException IO 异常
     */
    @Test
    void threeKeyEnvelopeWithContentJudgedSameAsBare() throws IOException {
        ReportChecker c = ReportChecker.load("bench/rpt/rpt1-sealed.json");
        String escaped = GOOD_REPORT.replace("\\", "\\\\")
                .replace("\"", "\\\"").replace("\n", "\\n");
        String envelope = "{\"path\":\"out/rpt1.md\",\"format\":\"markdown\","
                + "\"content\":\"" + escaped + "\"}";
        ReportChecker.Verdict bare = c.check(GOOD_REPORT, ARCHIVE);
        ReportChecker.Verdict env = c.check(envelope, ARCHIVE);
        assertThat(env.structureOk()).as("三键信封判定等价-结构")
                .isEqualTo(bare.structureOk());
        assertThat(env.factCitedHits()).as("三键信封判定等价-事实")
                .isEqualTo(bare.factCitedHits());
        assertThat(env.fidelity()).isEqualTo(bare.fidelity());
        assertThat(env.appendixReal()).isEqualTo(bare.appendixReal());
    }

    /**
     * 多键/非文本 JSON 不剥（防御面：只认 content/markdown/text 已知键，
     *
     * @throws IOException IO 异常
     */
    @Test
    void multiKeyJsonNotUnwrapped() throws IOException {
        ReportChecker c = ReportChecker.load("bench/rpt/rpt1-sealed.json");
        String multiKey = "{\"a\":\"x\",\"b\":\"y\"}";
        ReportChecker.Verdict v = c.check(multiKey, ARCHIVE);
        assertThat(v.structureOk()).as("多键按原文判（结构必假）").isFalse();
        assertThat(v.factTextHits()).isZero();
    }

    /**
     * list 前缀附录行（"- [1]…"）——qf-on run2 实证回归锁。
     *
     * @throws IOException IO 异常
     */
    @Test
    void listPrefixAppendixLinesCounted() throws IOException {
        ReportChecker c = ReportChecker.load("bench/rpt/rpt1-sealed.json");
        String report = GOOD_REPORT.replace(
                "[1] ARM 历史 — https://example.com/arm-history",
                "- [1] ARM 历史 — https://example.com/arm-history")
                .replace("[2] RISC-V 规范 — https://example.com/riscv-spec",
                "- [2] RISC-V 规范 — https://example.com/riscv-spec");
        ReportChecker.Verdict v = c.check(report, ARCHIVE);
        assertThat(v.appendixReal()).as("'- [n]…' list 前缀行须计入附录")
                .isEqualTo(6);
    }

    /**
     * 有序列表附录行（"1. 标题 — URL"）——格式脆弱 #5 回归锁
     * （smart4 ds-on run2/3 全零"幻影"根因：数字前缀 MARKER_PAT 失明，
     * appendixEntries=0 连锁全零而 factTextHits=10 正文良好）。
     *
     * @throws IOException IO 异常
     */
    @Test
    void orderedListAppendixLinesCounted() throws IOException {
        ReportChecker c = ReportChecker.load("bench/rpt/rpt1-sealed.json");
        String report = GOOD_REPORT
                .replace("[1] ARM 历史 — https://example.com/arm-history",
                        "1. ARM 历史 — https://example.com/arm-history [高]")
                .replace("[2] RISC-V 规范 — https://example.com/riscv-spec",
                        "2、RISC-V 规范 — https://example.com/riscv-spec")
                .replace("[3] ARM 治理 — https://example.com/arm-gov",
                        "3) ARM 治理 — https://example.com/arm-gov");
        ReportChecker.Verdict v = c.check(report, ARCHIVE);
        assertThat(v.appendixReal())
                .as("'1.'/'2、'/'3)' 有序前缀行（含尾注置信标签）须计入附录")
                .isEqualTo(6);
        assertThat(v.structureOk())
                .as("附录计数恢复 → 结构判定恢复")
                .isTrue();
    }

    /**
     * 归一化边界：正文句/年份不以数字前缀形态误触（协议严格性不放松）。
     */
    @Test
    void orderedPrefixNormalizationIsAppendixScoped() {
        assertThat(ReportChecker.stripListPrefix(
                "2026. 年份句开头不是 1-3 位编号"))
                .isEqualTo("2026. 年份句开头不是 1-3 位编号");
        assertThat(ReportChecker.stripListPrefix(
                "1. 标题 — https://a.example.com/x"))
                .isEqualTo("[1] 标题 — https://a.example.com/x");
        assertThat(ReportChecker.stripListPrefix(
                "- 12、嵌套 list 数字 — https://b.example.com/y"))
                .isEqualTo("[12] 嵌套 list 数字 — https://b.example.com/y");
        assertThat(ReportChecker.stripListPrefix(
                "普通正文句 [3] 引用"))
                .isEqualTo("普通正文句 [3] 引用");
    }

    /**
     * load fail-loud：资源缺失抛 IOException（密封答案是判定的地基）。
     */
    @Test
    void loadMissingResourceFailsLoud() {
        try {
            ReportChecker.load("bench/rpt/nonexistent.json");
            throw new AssertionError("expected IOException");
        } catch (IOException e) {
            assertThat(e.getMessage()).contains("nonexistent");
        }
    }
}