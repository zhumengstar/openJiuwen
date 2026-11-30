/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * SmartResearch（alpha）e2e：真 LLM 跑通深度调研全管道。
 *
 * <p>Env-gated：DEEPSEEK_API_KEY/BASE_URL（模型端点）+ ZHIPU_SEARCH_API_KEY
 * （搜索）。GLH_RUNS 控制发数，每发独立跑一次深度调研管道；单发异常按
 * 软失败处理（记录 ERROR 类，不中止剩余发）。
 *
 * <p>断言范围：至少一发产出非空报告（装置存活证据），且无吞发（每发都有
 * 记录）。每发另按 ReportChecker 三轴（convergence≥0.5 且 fidelity≥0.5
 * 且 structure）记一条 SAT/GAP 日志供人工核查；跨发聚合判断不在本测试
 * 范围内。
 *
 * <p>GLH_VERIFIER_* 可选（三角色模式）。GLH_THINKING_BUDGET 可选（qwen 系
 * thinking_budget 上限）。GLH_KEEP_DIRS 非空白时保留全部临时目录。
 */
// 进程级共享状态（LoopForestSuite.install → ResourceMgr 工具表）：@ResourceLock 在同一 JVM 内跨类互斥
// （JUnit 原生）。本类不加 @Execution(SAME_THREAD)——@ResourceLock 单独足够，且 SAME_THREAD 会把
// 本类后代强制串行。
@ResourceLock("smartresearch.process-global-tool-registry")
class SmartResearchE2eTest {
    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(SmartResearchE2eTest.class.getName());

    private static final String TOPIC = "撰写一份中文深度调研报告：《ARM 与 RISC-V "
            + "指令集架构对比》。\n\n要求：\n"
            + "1. 使用 web_search 工具检索真实资料（禁止凭记忆编造）。\n"
            + "2. 报告为 Markdown，固定四节：## 背景与核心问题 / ## 主体分析 / "
            + "## 对比结论 / ## 附录。\n"
            + "3. 主体分析须覆盖：起源、授权与商业模式、治理组织、应用领域、"
            + "生态工具链、中国产业采用。\n"
            + "4. 引用协议：每个事实句末尾标注 [n]；附录节逐行列出 [n] 标题 — URL"
            + "（URL 必须来自本轮 web_search）。\n"
            + "5. 写入工件路径 out/rpt1.md。\n"
            + "6. 背景节 ≥3 句、主体节 ≥10 句、结论节 ≥3 句、附录 ≥6 条引用。";

    @Test
    void smartResearchFullPipeline() {
        // 端点走 envOr 缺省（E2eTestSupport.DEEPSEEK_BASE_URL），不再强制显式 env
        Assumptions.assumeTrue(notBlank(System.getenv("DEEPSEEK_API_KEY"))
                && notBlank(System.getenv("ZHIPU_SEARCH_API_KEY")),
                "env-gated（DEEPSEEK_API_KEY + ZHIPU_SEARCH_API_KEY；端点缺省 api.deepseek.com）");
        int runs = Integer.parseInt(System.getenv().getOrDefault("GLH_RUNS", "1"));
        // 单发软失败（批跑纪律）：模型行为异常（空报告/
        // 迭代耗尽/畸形产物）是测量对象不是 infra 噪声——记录 ERROR 类
        // 继续跑，不吞发（避免一发断言中止导致后续发未跑）。
        List<RunOutcome> outcomes = new ArrayList<>();
        for (int i = 1; i <= runs; i++) {
            try {
                outcomes.add(runOnce(i));
            } catch (Exception | AssertionError e) {
                // 异常文本进 JSON 字符串：剥反斜杠（正则类消息会产生
                // 非法转义如 \d）+ 引号单引号化 + 换行平化，保下游可解析
                String err = String.valueOf(e).replace("\\", " ")
                        .replace("\"", "'").replace("\n", " ");
                LOG.info("[smartjson] {\"runId\":" + i
                        + ",\"agent\":\"SmartResearch-alpha\""
                        + ",\"model\":\"" + modelName() + "\""
                        + ",\"state\":\"ERROR\""
                        + ",\"error\":\"" + err.substring(0,
                                Math.min(160, err.length())) + "\"}");
                outcomes.add(RunOutcome.error(i));
            }
        }
        // verdict 后置：循环只采数据，
        // 装置事实在聚合层断言；跨发 SAT 率判定不在本方法范围内——评测判断
        // 与装置断言分离。
        long nonEmpty = outcomes.stream()
                .filter(o -> o.reportNonEmpty).count();
        assertThat(nonEmpty)
                .as("至少一发产出非空报告（装置存活证据）")
                .isGreaterThan(0);
        assertThat(outcomes.size())
                .as("无吞发——每发都有记录")
                .isEqualTo(runs);
        // 聚合记账行（错误类单列不混分母；runner 汇总消费）
        LOG.info("[smartsummary] {\"runs\":" + runs
                + ",\"nonEmpty\":" + nonEmpty
                + ",\"errors\":" + outcomes.stream()
                        .filter(o -> o.error).count() + "}");
        // 成功发的临时目录回收；失败/空发保留供诊断（有意偏离无条件
        // finally-rm——行为实验的失败现场是证据）。GLH_KEEP_DIRS 非空白时
        // 全部保留。
        if (!com.openjiuwen.agents.smartresearch.e2e.E2eTestSupport.keepDirs(System.getenv("GLH_KEEP_DIRS"))) {
            for (RunOutcome o : outcomes) {
                if (o.reportNonEmpty && o.work != null) {
                    com.openjiuwen.agents.smartresearch.e2e.E2eTestSupport.cleanupOnSuccess(o.work);
                }
            }
        } else {
            LOG.info("[srprobe] {\"tag\":\"CLEANUP_SKIPPED\",\"knob\":\"GLH_KEEP_DIRS\"}");
        }
    }

    /**
     * 单发结果记录（软失败记账——错误单列类别不混分母）。
     */
    private record RunOutcome(int runId, boolean reportNonEmpty,
            boolean error, Path work) {
        static RunOutcome ok(final int runId, final Path work) {
            return new RunOutcome(runId, true, false, work);
        }
        static RunOutcome empty(final int runId, final Path work) {
            return new RunOutcome(runId, false, false, work);
        }
        static RunOutcome error(final int runId) {
            return new RunOutcome(runId, false, true, null);
        }
    }

    private RunOutcome runOnce(final int runId) throws Exception {
        Path work = Files.createTempDirectory("smart-research-" + runId);
        Files.createDirectories(work.resolve("out"));
        // 探针：run 开头落 work 绝对路径
        LOG.info("[srprobe] {\"tag\":\"RUN_START\",\"run\":" + runId
                + ",\"work\":\"" + work + "\"}");
        SmartResearch sr = buildFromEnv(work);
        long t0 = System.currentTimeMillis();
        String reply = sr.research(TOPIC);
        long elapsed = (System.currentTimeMillis() - t0) / 1000;
        String report = Files.exists(work.resolve(SmartResearch.REPORT_PATH))
                ? Files.readString(work.resolve(SmartResearch.REPORT_PATH)) : "";
        logScoreLine(runId, sr, work, report, elapsed);
        LOG.info("[smart] reply=" + reply.substring(0,
                Math.min(120, reply.length())));
        // 空报告不再断言中止（软失败——聚合层只保"至少一发非空"）；
        // 该发按空记录，失败目录保留供诊断
        if (report.isEmpty()) {
            LOG.warning("run " + runId + " empty report (recorded as GAP, not aborting)");
            return RunOutcome.empty(runId, work);
        }
        return RunOutcome.ok(runId, work);
    }

    /**
     * 从环境变量装配 SmartResearch（builder 全配置点集中于此——runOnce
     * 保持 50 行内，MET.01）。
     *
     * @param work 工件根
     * @return 装配好的智能体
     */
    private SmartResearch buildFromEnv(final Path work) {
        SmartResearch.Builder b = SmartResearch.builder()
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .apiBase(com.openjiuwen.agents.smartresearch.e2e.E2eTestSupport.envOr(
                        "DEEPSEEK_BASE_URL",
                        com.openjiuwen.agents.smartresearch.e2e.E2eTestSupport.DEEPSEEK_BASE_URL))
                .searchApiKey(System.getenv("ZHIPU_SEARCH_API_KEY"))
                .model(modelName())
                .work(work);
        String vModel = System.getenv("GLH_VERIFIER_MODEL");
        if (notBlank(vModel)) {
            b.verifier(vModel, System.getenv("GLH_VERIFIER_KEY"),
                    System.getenv("GLH_VERIFIER_BASE"));
        }
        applyThinkingBudget(b);
        return b.build();
    }

    /**
     * 可选 thinking 预算（qwen 系治 22min 静默膨胀；非 qwen 模型静默忽略；
     * 仅 thinking-on 格有意义——off 格勿设）。非法值 fail-fast。
     *
     * @param b 目标 builder
     */
    private void applyThinkingBudget(final SmartResearch.Builder b) {
        String tBudget = System.getenv("GLH_THINKING_BUDGET");
        if (!notBlank(tBudget)) {
            return;
        }
        try {
            int parsed = Integer.parseInt(tBudget.trim());
            if (parsed <= 0) {
                throw new IllegalStateException(
                        "GLH_THINKING_BUDGET 须为正整数，实得: " + tBudget);
            }
            b.thinkingBudget(parsed);
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                    "GLH_THINKING_BUDGET 须为整数，实得: " + tBudget, e);
        }
    }

    /**
     * 评分与 [smartjson] 行落盘（含 PRE_SCORE 探针——scoring 前落物理
     * 存在性与 pin 数，与 WRITER_DONE 探针夹住"消失窗口"）。
     *
     * @param runId 发次
     * @param sr 本发智能体（归档源）
     * @param work 工件根
     * @param report 报告全文（可为空）
     * @param elapsed 耗时秒
     * @throws IOException 密封资源读取失败
     */
    private void logScoreLine(final int runId, final SmartResearch sr,
            final Path work, final String report, final long elapsed)
            throws java.io.IOException {
        var checker = com.openjiuwen.agents.smartresearch.ReportChecker
                .load("bench/rpt/rpt1-sealed.json");
        LOG.info("[srprobe] {\"tag\":\"PRE_SCORE\",\"run\":" + runId
                + ",\"rptExists\":"
                + Files.exists(work.resolve(SmartResearch.REPORT_PATH))
                + ",\"files\":\"" + SmartResearch.outListing(work)
                + "\",\"pin\":" + sr.archivedUrls().size() + "}");
        var v = checker.check(report, sr.archivedUrls());
        boolean sat = v.structureOk() && v.convergence() >= 0.5
                && v.fidelity() >= 0.5;
        String vModel = System.getenv("GLH_VERIFIER_MODEL");
        LOG.info("[smartjson] {\"runId\":" + runId
                + ",\"agent\":\"SmartResearch-alpha\""
                + ",\"model\":\"" + modelName() + "\""
                + ",\"verifier\":" + (vModel != null ? "true" : "false")
                + ",\"thinking_budget\":"
                + (notBlank(System.getenv("GLH_THINKING_BUDGET"))
                        ? System.getenv("GLH_THINKING_BUDGET").trim() : "null")
                + ",\"state\":\"" + (sat ? "SAT" : "GAP") + "\""
                + ",\"pin\":" + sr.archivedUrls().size()
                + ",\"convergence\":" + String.format(java.util.Locale.ROOT, "%.3f", v.convergence())
                + ",\"fidelity\":" + String.format(java.util.Locale.ROOT, "%.3f", v.fidelity())
                + ",\"breadth\":" + v.breadth()
                + ",\"fact_cited\":" + v.factCitedHits()
                + ",\"fact_total\":" + v.factTotal()
                + ",\"structure\":" + v.structureOk()
                + ",\"elapsed_s\":" + elapsed + "}");
    }

    private static String modelName() {
        return System.getenv().getOrDefault("GLH_MODEL", "deepseek-flash");
    }

    private static boolean notBlank(final String v) {
        return v != null && !v.isBlank();
    }
}