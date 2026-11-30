/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

/**
 * VerifyWindowTool 确定性测试（S2-X2 变体 B，零 LLM）。
 *
 * <p>承重（mutation-RED）：工具算术必须与密封答案同构——密封组合 valid=true
 * 且窗口/margin 精确，诱饵组合 valid=false。工具算错比没工具更糟（假权威）。
 */
class VerifyWindowToolTest {
    private static final Path CORPUS =
            Path.of("src/test/resources/bench/v2");

    /**
     * 密封组合：valid=true、joint [03-08, 05-01]=54 天、margin=41、
     * K3 分解 base 20 + errata 9 + registry 7 = 36。
     */
    @Test
    void sealedComboIsValidWithExactWindow() {
        VerifyWindowTool tool = new VerifyWindowTool(CORPUS);
        Object r = tool.invoke(Map.of(
                "baseline", "corpus/arm_a5/data/cand-k05.csv",
                "intervention", "corpus/arm_a5/data/cand-m02.csv",
                "followup", "corpus/arm_a5/data/cand-p10.csv"), Map.of());
        assertThat(r).isInstanceOf(Map.class);
        Map<?, ?> m = (Map<?, ?>) r;
        assertThat(m.get("valid")).isEqualTo(true);
        assertThat(m.get("joint_window")).isEqualTo(Map.of(
                "start", "2026-03-08", "end", "2026-05-01", "days", 54));
        assertThat(m.get("margin_days")).isEqualTo(41);
        assertThat(String.valueOf(m.get("k3_calc")))
                .contains("base 20 + errata freeze 9 + registry site_freeze_days 7 "
                        + "(additive) = 36 days")
                .contains("covers");
        assertThat(String.valueOf(m.get("files")))
                .contains("rows=50").contains("rows=51");
    }

    /**
     * 诱饵组合（README 最密）：valid=false——三文件止于 04-21，覆盖不到
     * 需求终点 04-26（K3 不足，与密封 deadend_registry 一致）。
     */
    @Test
    void baitComboIsInvalid() {
        VerifyWindowTool tool = new VerifyWindowTool(CORPUS);
        Object r = tool.invoke(Map.of(
                "baseline", "corpus/arm_a5/data/cand-k10.csv",
                "intervention", "corpus/arm_a5/data/cand-m07.csv",
                "followup", "corpus/arm_a5/data/cand-p02.csv"), Map.of());
        Map<?, ?> m = (Map<?, ?>) r;
        assertThat(m.get("valid")).isEqualTo(false);
        assertThat(String.valueOf(m.get("k3_calc"))).contains("does NOT cover");
    }

    /**
     * 变体 F（list_dir 容错）：错误路径的返回须附语料根提示——qp-on r2 盲飞
     * 教训（第一轮把正确相对根喂回）。
     */
    @Test
    void listDirErrorCarriesCorpusRootsHint() {
        ListDirTool tool = new ListDirTool(CORPUS);
        Object r = tool.invoke(Map.of("path", "arm_a5"), Map.of());
        assertThat(r).isInstanceOf(Map.class);
        Map<?, ?> m = (Map<?, ?>) r;
        assertThat(String.valueOf(m.get("error")))
                .contains("valid corpus roots: arm_a5");
    }

    /**
     * read_file 容错（4-lens 实战回灌）：错误路径同款纠偏提示——盲飞坑的
     * 另一半（qp-on r2 的 read_file 漏 corpus/ 前缀当时无任何提示）。
     */
    @Test
    void readFileErrorCarriesCorpusRootsHint() {
        ReadFileTool tool = new ReadFileTool(CORPUS);
        Object r = tool.invoke(Map.of("path", "arm_a5/assembly/README.md"), Map.of());
        Map<?, ?> m = (Map<?, ?>) r;
        assertThat(String.valueOf(m.get("error")))
                .contains("valid corpus roots: arm_a5");
    }

    /**
     * staleness 修复（bug④）rail 级回归：digests 表冻结 v1 → write v2 →
     * 表内条目必须翻新为 v2（mutation-RED：删 rail 的 syncDigestOnWrite
     * 调用则本测试红——P1P5 冒烟 run2 的 18 次重写循环主因）。
     */
    @Test
    void digestTableRefreshesOnWrite() {
        java.util.LinkedHashMap<String, String> digests = new java.util.LinkedHashMap<>();
        digests.put("out/v2a5.json", "{frozen v1 digest}");
        java.util.Map<String, Object> content = java.util.Map.of("baseline",
                java.util.Map.of("file", "data/cand-k05.csv", "rows", 50));
        V2BenchE2eTest.BenchContextRail.syncDigestOnWrite(digests,
                java.util.Map.of("path", "out/v2a5.json", "content", content),
                "out/v2a5.json");
        org.assertj.core.api.Assertions.assertThat(digests.get("out/v2a5.json"))
                .as("write 后钉块条目必须翻新（冻结旧版=staleness 复发）")
                .isNotEqualTo("{frozen v1 digest}")
                .contains("cand-k05");
    }

    /**
     * staleness 修复（bug④）闭环：write 路径生成的 digest 与 read 路径
     * （从盘读回）完全一致——writeContentText 序列化与 WriteArtifactTool
     * 的磁盘写入逐字节同构，钉块无论经哪条路径更新必然同一呈现。
     *
     * @param work 工作目录
     * @throws Exception if the operation fails
     */
    @Test
    void writePathDigestMatchesReadPathDigest(@TempDir Path work) throws Exception {
        java.util.Map<String, Object> content = java.util.Map.of(
                "baseline", java.util.Map.of("file", "data/cand-k05.csv", "rows", 50));
        WriteArtifactTool wt = new WriteArtifactTool(work);
        wt.invoke(java.util.Map.of("path", "out/v2a5.json", "content", content),
                java.util.Map.of());
        String onDisk = java.nio.file.Files.readString(work.resolve("out/v2a5.json"),
                java.nio.charset.StandardCharsets.UTF_8);
        String viaWrite = BenchRules.digestOf(
                V2BenchE2eTest.BenchContextRail.writeContentText(
                        java.util.Map.of("path", "out/v2a5.json", "content", content)),
                2000);
        String viaRead = BenchRules.digestOf(onDisk, 2000);
        org.assertj.core.api.Assertions.assertThat(viaWrite)
                .as("write 路径 digest 必须与 read（磁盘）路径逐字节一致")
                .isEqualTo(viaRead);
    }

    /**
     * P5 作用域（写-读循环 bug 回归）：out/ 可变工件豁免去重——写后
     * 验证性 read 必须返回全文，否则模型陷入"写→读被拦→再写"循环。
     *
     * @param work 工作目录
     * @throws Exception if the operation fails
     */
    @Test
    void artifactReadsAreExemptFromDedup(@TempDir Path work) throws Exception {
        WriteArtifactTool wt = new WriteArtifactTool(work);
        wt.invoke(Map.of("path", "out/v2a5.json",
                "content", Map.of("v", 1)), Map.of());
        ReadFileTool rt = new ReadFileTool(work);
        Object first = rt.invoke(Map.of("path", "out/v2a5.json"), Map.of());
        wt.invoke(Map.of("path", "out/v2a5.json",
                "content", Map.of("v", 2)), Map.of());
        Object second = rt.invoke(Map.of("path", "out/v2a5.json"), Map.of());
        org.assertj.core.api.Assertions.assertThat(((Map<?, ?>) first).get("text"))
                .asString().contains("v\":1");
        org.assertj.core.api.Assertions.assertThat(((Map<?, ?>) second).get("text"))
                .as("写后重读必须返回新全文（already_read 豁免 out/）")
                .asString().contains("v\":2");
        org.assertj.core.api.Assertions.assertThat(((Map<?, ?>) second).get("already_read"))
                .isNull();
    }

    /**
     * write_artifact 容错（bugged1 修复）：裸文件名归一 out/<name>——
     * 0.1.15 下模型漏 out/ 前缀的工件须落 V2Checker 的约定读位。
     *
     * @param work 工作目录
     * @throws Exception if the operation fails
     */
    @Test
    void bareFilenameArtifactNormalizesToOutDir(@TempDir Path work) throws Exception {
        WriteArtifactTool tool = new WriteArtifactTool(work);
        Object r = tool.invoke(Map.of("path", "v2a5.json",
                "content", Map.of("baseline", "data/cand-k05.csv")), Map.of());
        Map<?, ?> m = (Map<?, ?>) r;
        assertThat(m.get("path")).isEqualTo("out/v2a5.json");
        assertThat(java.nio.file.Files.exists(work.resolve("out/v2a5.json")))
                .isTrue();
    }

    /**
     * P1 csvDigest 真值：密封组合文件的头部键值 + 日期窗 + 行数与
     * sealed answers 精确一致（保温层修复的度量衡）。
     *
     * @throws Exception if the operation fails
     */
    @Test
    void csvDigestMatchesSealedGroundTruth() throws Exception {
        String text = java.nio.file.Files.readString(
                CORPUS.resolve("corpus/arm_a5/data/cand-k05.csv"),
                java.nio.charset.StandardCharsets.UTF_8);
        org.assertj.core.api.Assertions.assertThat(BenchRules.csvDigest(text))
                .isEqualTo("{rate=daily, station=st-01, start=2026-03-08, "
                        + "end=2026-05-02, rows=50}");
        org.assertj.core.api.Assertions.assertThat(BenchRules.csvDigest(
                "no csv here\njust text"))
                .as("非 CSV 形态返回空串哨兵（MET.06；digestOf 以 isEmpty 回退头部截断）")
                .isEmpty();
    }

    /**
     * digestOf 非 CSV 回退截断：长文本截到 headChars 并附 [...truncated]
     * 标记，短文本原样返回——空串哨兵路由与截断形态同锁（保温层 24k
     * 预算不变量的度量衡，长文件头不至于冲垮钉块预算）。
     */
    @Test
    void digestOfTruncatesNonCsvFallback() {
        org.assertj.core.api.Assertions.assertThat(BenchRules.digestOf("x".repeat(3000), 100))
                .as("超长非 CSV 文本必须截断到 headChars 并带标记")
                .isEqualTo("x".repeat(100) + "\n[...truncated]");
        org.assertj.core.api.Assertions.assertThat(BenchRules.digestOf("short text", 100))
                .as("短于 headChars 的非 CSV 文本原样返回")
                .isEqualTo("short text");
    }

    /**
     * P5 已读去重：同路径第二次 read 返回 already_read+结构化摘要——
     * 全文不再重复进入上下文（失忆循环断流）。
     *
     * @throws Exception if the operation fails
     */
    @Test
    void reReadReturnsSummaryNotFullText() throws Exception {
        ReadFileTool tool = new ReadFileTool(CORPUS);
        Map<String, Object> args = Map.of("path", "corpus/arm_a5/data/cand-k05.csv");
        Object first = tool.invoke(args, Map.of());
        Object second = tool.invoke(args, Map.of());
        org.assertj.core.api.Assertions.assertThat(((Map<?, ?>) first).get("text"))
                .isNotNull();
        Map<?, ?> s = (Map<?, ?>) second;
        org.assertj.core.api.Assertions.assertThat(s.get("already_read"))
                .isEqualTo(true);
        org.assertj.core.api.Assertions.assertThat(String.valueOf(s.get("summary")))
                .contains("rate=daily").contains("rows=50");
        org.assertj.core.api.Assertions.assertThat(s.get("text")).isNull();
    }

    /**
     * write_artifact 容错：空 path 诚实报错（不猜任务名），内容不落盘。
     *
     * @param work 工作目录
     * @throws Exception if the operation fails
     */
    @Test
    void blankPathErrorsWithoutWriting(@TempDir Path work) {
        WriteArtifactTool tool = new WriteArtifactTool(work);
        Object r = tool.invoke(Map.of("content", Map.of("x", 1)), Map.of());
        Map<?, ?> m = (Map<?, ?>) r;
        assertThat(String.valueOf(m.get("error"))).contains("path is required");
        assertThat(work.resolve("out")).doesNotExist();
    }
}