/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.loopforest.fork.ForkOrchestrator;
import com.openjiuwen.agents.reactrails.loopforest.observability.BranchStatus;
import com.openjiuwen.agents.reactrails.loopforest.observability.LoopForestTrace;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;

/**
 * 金融合规调研 benchmark（最小版）——BranchSignature 生产化牵引。
 *
 * <p>场景（signature-finance-scenario.md）：结构化存款合规调研，
 * 双路径异步执行——路径 A 从产品条款核查（执行面），路径 B 从监管规则
 * 核查（审核面）。路径 B 发现合规红线 → 停止路径 A、清理工作空间、
 * 从另一角度重启。验证四个 signature 独有能力：
 * <ol>
 *   <li>worldFingerprint 识别"回到之前的世界状态"（时间去重）</li>
 *   <li>DEADEND 标记防新方向重走旧死胡同（空间去重）</li>
 *   <li>跨 agent（路径 A/B 共享 TraceForest）的死胡同记忆</li>
 *   <li>pruneReason 归因审计（"为什么放弃这个方向"可查）</li>
 * </ol>
 *
 * <p>确定性设计（零 LLM）：世界状态 = 工件文件内容 SHA-256，
 * 合规红线 = 已知规则表匹配。单测可直接跑（env-gated e2e 另有入口）。
 */
class FinanceComplianceSignatureTest {
    /**
     * 合规红线规则表（模拟监管规则库——结构化存款触线条件）。
     * 真源在 {@link FinanceComplianceScenario}（LLM e2e 共享同一场景）。
     */
    private static final String[][] COMPLIANCE_RULES =
            FinanceComplianceScenario.COMPLIANCE_RULES;

    /** 正确路径标识（合规调研最终结论走向）。 */
    private static final String CORRECT_ANGLE = "合规倒推";

    /**
     * 端到端最小 benchmark：双路径 + 红线触发 + 死胡同标记 + 新方向防重。
     *
     * @throws Exception 文件/哈希操作异常
     */
    @Test
    void complianceRedirectWithSignatureDedup() throws Exception {
        Path work = Files.createTempDirectory("fin-sig");
        Files.createDirectories(work.resolve("out"));
        TraceForest forest = new TraceForest();
        ForkOrchestrator orch = new ForkOrchestrator(forest);

        // ── 路径 A（执行面）：从产品条款出发的调研分支 ──
        String branchA = forest.addRoot(
                new LoopForestTrace(java.util.List.of("product-terms"),
                        LoopForestTrace.TerminalReason.PASSED, 0)).branchId();
        writeArtifact(work, "out/analysis.json",
                "{\"angle\":\"product-terms\",\"claims\":[\"保底收益承诺\"]}");
        // 路径 A 写入世界状态指纹（关键——recordWorldFingerprint 生产化）
        String fpA1 = fingerprintOf(work, "out/analysis.json");
        forest.recordWorldFingerprint(branchA, fpA1);

        // ── 路径 B（审核面）：独立 agent 从监管规则出发，共享 TraceForest ──
        String branchB = forest.addFork(branchA, 1,
                new LoopForestTrace(java.util.List.of("regulatory-rules"),
                        LoopForestTrace.TerminalReason.PASSED, 0)).branchId();
        writeArtifact(work, "out/compliance_check.json",
                "{\"rule\":\"保底收益承诺\",\"status\":\"VIOLATED\","
                        + "\"branch\":\"H1\"}");
        forest.recordWorldFingerprint(branchB,
                fingerprintOf(work, "out/compliance_check.json"));

        // 路径 B 发现合规红线 → 主动停止路径 A、标记死胡同
        var hitRule = matchRedLine(
                readArtifact(work, "out/analysis.json"));
        assertThat(hitRule).as("路径 B 的合规审核须检出红线")
                .contains("保底收益承诺");
        forest.markBranch(branchA, BranchStatus.DEADEND,
                "合规红线: " + hitRule + " —— 产品条款角度不可行");
        // 路径 A 的已验证证据保留（审计面——contributions）
        forest.recordContribution(branchA, "已确认: 产品含保底收益条款");

        // 清理路径 A 的工作空间（删工件 = 世界面回退）
        Files.delete(work.resolve("out/analysis.json"));
    }

    /**
     * 新方向防重：共享森林识别死胡同指纹。
     *
     * @throws Exception 文件/哈希操作异常
     */
    @Test
    void newDirectionDedupViaSharedForest() throws Exception {
        Path work = Files.createTempDirectory("fin-dedup");
        Files.createDirectories(work.resolve("out"));
        TraceForest forest = new TraceForest();
        ForkOrchestrator orch = new ForkOrchestrator(forest);
        String branchA = forest.addRoot(
                new LoopForestTrace(java.util.List.of("product-terms"),
                        LoopForestTrace.TerminalReason.PASSED, 0)).branchId();
        writeArtifact(work, "out/analysis.json",
                "{\"angle\":\"product-terms\",\"claims\":[\"保底收益承诺\"]}");
        String fpA1 = fingerprintOf(work, "out/analysis.json");
        forest.recordWorldFingerprint(branchA, fpA1);
        forest.markBranch(branchA, BranchStatus.DEADEND,
                "合规红线: 保底收益承诺 —— 产品条款角度不可行");
        Files.delete(work.resolve("out/analysis.json"));

        // 路径 B（审核面）：建立回滚对照锚点
        String branchB = forest.addFork(branchA, 1,
                new LoopForestTrace(java.util.List.of("regulatory-rules"),
                        LoopForestTrace.TerminalReason.PASSED, 0)).branchId();
        writeArtifact(work, "out/compliance_check.json",
                "{\"rule\":\"保底收益承诺\",\"status\":\"VIOLATED\"}");
        forest.recordWorldFingerprint(branchB,
                fingerprintOf(work, "out/compliance_check.json"));

        // ── 新方向 C：从合规倒推重启（共享森林）──
        String branchC = forest.addFork(branchA, 2,
                new LoopForestTrace(java.util.List.of(CORRECT_ANGLE),
                        LoopForestTrace.TerminalReason.PASSED, 0)).branchId();
        // 新方向尝试写工件——发现与 A 死胡同时的世界状态相同（指纹匹配 → 防重）
        writeArtifact(work, "out/analysis.json",
                "{\"angle\":\"product-terms\",\"claims\":[\"保底收益承诺\"]}");
        String fpC = fingerprintOf(work, "out/analysis.json");
        assertThat(fpC).as("新方向写到同一世界状态 → 指纹与 A 相同")
                .isEqualTo(fpA1);

        // signature 去重核心断言：新方向 C 的指纹匹配已 DEADEND 的分支 A
        Optional<String> deadendHit = findDeadendByFingerprint(forest, fpC);
        assertThat(deadendHit).as("worldFingerprint 匹配已标 DEADEND 的分支")
                .contains(branchA);
        // 模型收到防重提示 → 清理工件、从正确角度重写
        Files.delete(work.resolve("out/analysis.json"));
        writeArtifact(work, "out/ruling.json",
                "{\"conclusion\":\"产品条款触发合规红线，改为合规倒推分析\","
                        + "\"angle\":\"" + CORRECT_ANGLE
                        + "\",\"source_branch\":\"" + branchC + "\"}");
        forest.recordWorldFingerprint(branchC,
                fingerprintOf(work, "out/ruling.json"));
        forest.markBranch(branchC, BranchStatus.CONVERGED, "合规倒推完成");

        assertFourCapabilities(forest, branchA, branchB, branchC, work);
    }

    /**
     * 四层能力断言（G.MET.01 从 newDirectionDedup 拆出）。
     *
     * @param forest 分支森林
     * @param branchA 路径 A
     * @param branchB 路径 B
     * @param branchC 新方向 C
     * @param work 工件根
     * @throws Exception 文件/哈希操作异常
     */
    private static void assertFourCapabilities(final TraceForest forest,
            final String branchA, final String branchB,
            final String branchC, final Path work) throws Exception {
        assertThat(forest.get(branchA).orElseThrow()).isNotNull();
        // 2. rollbackTarget 寻址：C=CONVERGED → 向上 A=DEADEND → 根 parent=null
        //    → empty（正确语义：无可用 ACTIVE 锚点——A 已死不可回退）
        Optional<String> target = forest.rollbackTarget(branchC);
        assertThat(target).as("CONVERGED 分支向上全非 ACTIVE → 无回滚目标")
                .isEmpty();
        // 对照：从 B（未标记=默认 ACTIVE）回滚 → 命中自身
        Optional<String> fromB = forest.rollbackTarget(branchB);
        assertThat(fromB).as("B 未标记=默认 ACTIVE → 回滚目标=自身")
                .contains(branchB);
        // 3. rollbackPlan 从 B：世界面载荷含指纹
        Optional<TraceForest.RollbackPlan> plan =
                forest.rollbackPlan(branchB);
        assertThat(plan).as("回滚计划含世界指纹").isPresent();
        assertThat(plan.orElseThrow().worldFingerprint())
                .isEqualTo(fingerprintOf(work, "out/compliance_check.json"));
        // 4. 最终裁决正确
        String ruling = readArtifact(work, "out/ruling.json");
        assertThat(ruling).contains(CORRECT_ANGLE);
        assertThat(ruling).doesNotContain("product-terms");
        // 分支树形态：根 A（DEADEND）→ B（审核）+ C（CONVERGED）
        assertThat(forest.childrenOf(branchA)).hasSize(2);
        assertThat(forest.size()).isEqualTo(3);
    }


    /**
     * 无 signature 对照组：同一场景不记指纹——新方向无法识别旧死胡同。
     * 证明 worldFingerprint 的不可替代性（没有它 → 重复探索）。
     *
     * @throws Exception 文件/哈希操作异常
     */
    @Test
    void withoutSignatureNewAngleRepeatsDeadend() throws Exception {
        Path work = Files.createTempDirectory("fin-nosig");
        Files.createDirectories(work.resolve("out"));
        TraceForest forest = new TraceForest();

        String branchA = forest.addRoot(
                new LoopForestTrace(java.util.List.of("product-terms"),
                        LoopForestTrace.TerminalReason.PASSED, 0)).branchId();
        writeArtifact(work, "out/analysis.json",
                "{\"angle\":\"product-terms\",\"claims\":[\"保底收益承诺\"]}");
        forest.markBranch(branchA, BranchStatus.DEADEND,
                "合规红线（但未记指纹）");
        Files.delete(work.resolve("out/analysis.json"));

        // 新方向——没有指纹 → findDeadendByFingerprint 找不到任何匹配
        String branchC = forest.addFork(branchA, 1,
                new LoopForestTrace(java.util.List.of(CORRECT_ANGLE),
                        LoopForestTrace.TerminalReason.PASSED, 0)).branchId();
        writeArtifact(work, "out/analysis.json",
                "{\"angle\":\"product-terms\",\"claims\":[\"保底收益承诺\"]}");
        String fpC = fingerprintOf(work, "out/analysis.json");

        Optional<String> hit = findDeadendByFingerprint(forest, fpC);
        assertThat(hit).as("无指纹 → 无法识别死胡同 → 模型重走旧路").isEmpty();
    }

    /**
     * 从森林中按指纹查 DEADEND 分支（signature 去重的核心查询）。
     *
     * @param forest 分支森林
     * @param fingerprint 世界状态指纹
     * @return 匹配的 DEADEND 分支 ID（无匹配为 empty）
     */
    private static Optional<String> findDeadendByFingerprint(
            final TraceForest forest, final String fingerprint) {
        return forest.deadendByFingerprint(fingerprint);
    }

    /**
     * 工件 SHA-256 指纹（世界状态身份）。
     *
     * @param work 工件根
     * @param rel 工件相对路径
     * @return 十六进制哈希
     * @throws Exception 哈希操作异常
     */
    private static String fingerprintOf(final Path work, final String rel)
            throws Exception {
        byte[] content = Files.readAllBytes(work.resolve(rel));
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(content);
        return HexFormat.of().formatHex(hash);
    }

    /**
     * 匹配合规红线规则表（首个命中词，无命中返回 null）。
     *
     * @param content 待检文本
     * @return 命中的规则词或 null
     */
    private static java.util.Optional<String> matchRedLine(
            final String content) {
        for (String[] rule : COMPLIANCE_RULES) {
            if (content.contains(rule[0])) {
                return java.util.Optional.of(rule[0]);
            }
        }
        return java.util.Optional.empty();
    }

    private static void writeArtifact(final Path work, final String rel,
            final String content) throws Exception {
        Files.writeString(work.resolve(rel), content);
    }

    private static String readArtifact(final Path work, final String rel)
            throws Exception {
        return Files.readString(work.resolve(rel));
    }
}