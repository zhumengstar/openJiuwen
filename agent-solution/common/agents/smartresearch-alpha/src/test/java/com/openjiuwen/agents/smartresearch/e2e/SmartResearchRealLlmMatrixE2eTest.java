/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.smartresearch.SmartResearch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.Locale;

/**
 * SmartResearch real-LLM e2e — volcano 网关<b>端点冒烟</b>矩阵（非结论级）。
 *
 * <p>定位（4-lens round-P69b 校正）：本类只验「volcano 聚合网关端点上的装配连通」——
 * 结论级矩阵是 {@link SmartResearchS2X3RecommendedE2eTest}（厂商原生端点 + 完整锚定
 * 体系）；聚合网关曾有代理降级 56pp 的记录，本类数据不得引用为结论。
 *
 * <p>场景：4 个 model × thinking 组合 + 1 个最小任务（此前 javadoc 写「3×2=6」
 * 与 CsvSource 实际 4 行不符，已校正）。GLM / Qwen 对 thinking 参数的行为由
 * 探针测试另行判别，此处不做操纵检验。
 *
 * <p>Env required: {@code VOLCANO_API_KEY} (provider API key).
 * Skipped via {@link org.junit.jupiter.api.Assumptions#assumeTrue} when absent.
 *
 * <p>断言口径（与 S2X3 同源，均为软观察）：
 * {@code research()} 返回<b>报告全文</b>（非路径——旧断言 {@code endsWith("report.md")}
 * 与 {@code Path.of(返回值)} 是 API 变更前的残留，多行正文会让 Path.of 直接抛
 * InvalidPathException）；工件在 {@code work/out/} 子目录（旧断言查 {@code work/}
 * 根下的 notes.md/report.md 永不存在）。
 */
// 进程级共享状态（LoopForestSuite.install → ResourceMgr 工具表）：@ResourceLock 在同一 JVM 内跨类互斥
// （JUnit 原生）。本类不加 @Execution(SAME_THREAD)——@ResourceLock 单独足够，且 SAME_THREAD 会把
// 本类后代强制串行。
@ResourceLock("smartresearch.process-global-tool-registry")
class SmartResearchRealLlmMatrixE2eTest {
    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(SmartResearchRealLlmMatrixE2eTest.class.getName());

    // 租户网关端点不硬编码——env 覆盖，默认回落公共端点（公共仓不留私有基础设施端点）
    private static final String VOLCANO_BASE_URL = E2eTestSupport.envOr(
            "VOLCANO_BASE_URL", E2eTestSupport.DEFAULT_VOLCANO_BASE_URL);
    private static final String VOLCANO_API_KEY = System.getenv("VOLCANO_API_KEY");

    private static boolean envPresent() {
        return VOLCANO_API_KEY != null && !VOLCANO_API_KEY.isBlank();
    }

    /**
     * Endpoint smoke per model × thinking combination（4 场景 + 1 最小任务，见类 javadoc）。
     *
     * <p>thinking 开关是否真的被施加由 {@code SmartResearchThinkingDialectProbeTest}
     * 判别（本类不做操纵检验）。
     *
     * @param model the model name (deepseek-v4-flash, glm-5.3-flash, qwen3.8-flash)
     * @param thinking thinking mode (on, off)
     * @throws Exception 执行失败（env-gated 真 LLM 路径）
     */
    @ParameterizedTest(name = "{0} + thinking={1}")
    @CsvSource({
        "deepseek-v4-flash, off",
        "deepseek-v4-flash, on",
        "glm-5.3-flash, on",
        "qwen3.8-flash, on"
    })
    void smartResearchMatrixTest(String model, String thinking) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(envPresent(),
            "VOLCANO_API_KEY 未设置，跳过真 LLM matrix e2e");

        // Simple research task
        String topic = "可再生能源技术";

        // Build SmartResearch using Builder pattern（keep-on-failure：断言全过后才回收）
        Path workDir = E2eTestSupport.newWorkDir("sr-matrix-" + model + "-" + thinking);
        SmartResearch.Builder builder = SmartResearch.builder()
                .apiKey(VOLCANO_API_KEY)
                .apiBase(VOLCANO_BASE_URL)
                .model(model)
                .work(workDir);

        // Set thinking mode based on model
        if ("on".equals(thinking)) {
            builder.thinkingBudget(1000); // Enable thinking with 1000 token budget
        } else {
            builder.thinkingBudget(0); // Disable thinking
        }

        SmartResearch research = builder.build();
        // research() 返回报告全文（phaseOutput(REPORT_PATH)），不是路径
        String content = research.research(topic);

        // 软观察断言（真 LLM e2e，不断言内容语义；口径与 S2X3 同源）
        assertThat(content).isNotNull().isNotEmpty();
        assertThat(content.length()).isGreaterThan(100); // At least some content

        // Verify report has sections (soft-observe: just check structure exists)
        assertThat(content).containsPattern("\\d+\\.\\s+\\w+"); // Numbered sections

        // Verify report has citations (soft-observe: just check citations exist)
        assertThat(content).containsPattern("\\[\\d+\\]"); // Citation markers

        // Verify workspace has expected files（工件在 out/ 子目录）
        assertThat(workDir.resolve("out/notes.md")).exists();
        assertThat(workDir.resolve("out/rpt1.md")).exists();

        // Log success for this combination
        LOG.info(String.format(Locale.ROOT, "✅ %s + thinking=%s: report generated (%d chars)%n",
            model, thinking, content.length()));
        E2eTestSupport.cleanupOnSuccess(workDir);
    }

    @Test
    void smartResearchHandlesMinimalTask() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(envPresent(),
            "VOLCANO_API_KEY 未设置，跳过真 LLM e2e");

        // Minimal task with first model
        String topic = "人工智能";
        String model = "deepseek-v4-flash";

        Path minimalDir = E2eTestSupport.newWorkDir("sr-matrix-minimal");
        SmartResearch research = SmartResearch.builder()
                .apiKey(VOLCANO_API_KEY)
                .apiBase(VOLCANO_BASE_URL)
                .model(model)
                .thinkingBudget(0) // Disable thinking for minimal task
                .work(minimalDir)
                .build();

        // Soft-observe: just verify it completes without error（返回全文而非路径）
        String content = research.research(topic);
        assertThat(content).isNotNull().isNotEmpty();
        assertThat(minimalDir.resolve("out/rpt1.md")).exists();
        E2eTestSupport.cleanupOnSuccess(minimalDir);
    }
}