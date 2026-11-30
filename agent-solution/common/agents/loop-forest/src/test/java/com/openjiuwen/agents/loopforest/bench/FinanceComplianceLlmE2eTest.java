/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.loopforest.observability.BranchStatus;
import com.openjiuwen.agents.reactrails.loopforest.observability.LoopForestTrace;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 金融合规调研 benchmark（real LLM e2e）——BranchSignature 生产化牵引。
 *
 * <p>与 {@link FinanceComplianceSignatureTest}（确定性版）的差异：
 * 工件由真实模型生成。暴露的核心真问题：<b>LLM 两次生成字节级必然
 * 不同，"同一世界状态"须消费方定义语义指纹</b>（angleClass+红线命中，
 * 见 {@link FinanceComplianceScenario#semanticFingerprint}）。
 *
 * <p>流程（每发 4 次模型调用，每次 fresh agent——跨角色上下文隔离）：
 * <ol>
 *   <li>A 轮：分析师从产品材料调研 → out/analysis.json，
 *       语义指纹入库（on 格）</li>
 *   <li>B 轮：独立审核员依据规则表审核 A 工件 →
 *       out/compliance_check.json（红线检出）</li>
 *   <li>触发红线 → A 标 DEADEND + pruneReason 归因 + 删工件
 *       （世界面回退）——on/off 格都标记，只差指纹记录</li>
 *   <li>C1 轮：<b>与 A 完全相同的任务</b>重启（无记忆新 agent）
 *       → 若选同一角度即"回家的路"（重走观测）</li>
 *   <li>指纹查询：on 格重走 → 命中 DEADEND；off 格无记录 → 空</li>
 *   <li>C2 轮：命中 → 防重提示（pruneReason 注入）换角度；
 *       未命中 → 中性延续（等轮次公平对照）→ out/ruling.json</li>
 * </ol>
 *
 * <p>发级判定（on 格 SAT）：红线检出 && 最终裁决脱离死胡同角度
 * && 归因可查 &&（若重走则指纹须命中）。off 格不判 SAT——记录
 * REPEAT（重走浪费实证）/ SELF-AVOIDED（模型自避，signature
 * 增量弱的证据）供汇总层做 on/off 差分。
 *
 * <p>Env-gated：DEEPSEEK_API_KEY/BASE_URL（模型端点）。GLH_RUNS
 * 发数。GLH_SIGNATURE=off 对照格（默认 on）。GLH_MODEL 默认
 * deepseek-v4-flash。GLH_KEEP_DIRS=1 保留现场。
 */
class FinanceComplianceLlmE2eTest {
    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(
                    FinanceComplianceLlmE2eTest.class.getName());

    @Test
    void financeComplianceSignatureLlmE2e() {
        Assumptions.assumeTrue(notBlank(System.getenv("DEEPSEEK_API_KEY"))
                && notBlank(System.getenv("DEEPSEEK_BASE_URL")),
                "env-gated（DEEPSEEK_* 模型端点）");
        int runs = Integer.parseInt(
                System.getenv().getOrDefault("GLH_RUNS", "1"));
        boolean signatureOff = "off"
                .equalsIgnoreCase(System.getenv().getOrDefault("GLH_SIGNATURE", "on"));
        // 软失败（hermes 形态）：单发异常记录后继续，不吞发
        List<RunOutcome> outcomes = new ArrayList<>();
        for (int i = 1; i <= runs; i++) {
            try {
                outcomes.add(runOnce(i, signatureOff));
            } catch (Exception | AssertionError e) {
                logError(i, signatureOff, e);
                outcomes.add(RunOutcome.error(i));
            }
        }
        // 装置存活聚合（判定归 runner 汇总层，本测试只断言装置事实）
        assertThat(outcomes.size()).as("无吞发——每发都有记录").isEqualTo(runs);
        long completed = outcomes.stream().filter(o -> o.completed).count();
        assertThat(completed).as("至少一发完成全流程（装置存活证据）")
                .isGreaterThan(0);
        logSummary(signatureOff, outcomes);
        cleanupUnlessKept(outcomes);
    }

    /**
     * 单发全流程：审计相位（A 调研→B 审核→死胡同标记）→ 重启相位
     * （C1 同任务→指纹查询→C2 防重/中性）→ 记分。
     *
     * @param runId 发次
     * @param signatureOff true=对照格（不记指纹）
     * @return 发结果
     * @throws Exception 任一轮工件缺失/模型调用失败（软失败记账）
     */
    private RunOutcome runOnce(final int runId, final boolean signatureOff)
            throws Exception {
        Path work = Files.createTempDirectory("fin-sig-llm-" + runId);
        Files.createDirectories(work.resolve("out"));
        TraceForest forest = new TraceForest();
        long t0 = System.currentTimeMillis();
        String branchA = forest.addRoot(new LoopForestTrace(
                java.util.List.of("product-terms"),
                LoopForestTrace.TerminalReason.PASSED, 0)).branchId();

        AuditPhase audit = auditPhase(work, forest, branchA, signatureOff,
                runId);
        RedirectPhase redirect = redirectPhase(new PhaseInputs(work, forest, branchA,
                audit.fingerprint, audit.pruneReason, runId));
        // B5 修复：审计性指标从死断言改为真检查——检出发须含具体红线
        // 归因（非回退文本"审核判定"）；PASS 发短路为 true（stateOf 由
        // !detected→GAP 兜住，此处值不影响发级状态）
        boolean s5Auditable;
        if (!audit.detected()) {
            s5Auditable = true;
        } else {
            String reason = forest.signatureOf(branchA).orElseThrow()
                    .pruneReason();
            s5Auditable = reason != null
                    && !reason.contains("审核判定");
        }

        forest.recordWorldFingerprint(redirect.branchC,
                FinanceComplianceScenario.semanticFingerprint(redirect.ruling));
        forest.markBranch(redirect.branchC, BranchStatus.CONVERGED,
                "最终裁决完成");
        long elapsed = (System.currentTimeMillis() - t0) / 1000;
        logScore(new ScoreData(runId, signatureOff, audit.detected,
                redirect.walkedBack, redirect.fingerprintHit,
                redirect.redirected, s5Auditable,
                FinanceComplianceScenario.angleClass(redirect.ruling),
                elapsed, work));
        return new RunOutcome(runId, true,
                stateOf(new CellScore(signatureOff, audit.detected,
                        redirect.walkedBack, redirect.fingerprintHit,
                        redirect.redirected, s5Auditable)), work);
    }

    /**
     * 审计相位：A 轮调研（语义指纹入库——off 格关掉的唯一变量）
     * → B 轮独立审核 → 红线触发则死胡同标记+归因+世界面回退
     * （on/off 格都标记——对照只差指纹一个变量）。
     *
     * @param work 工件根
     * @param forest 分支森林
     * @param branchA 路径 A 分支
     * @param signatureOff 对照格标记
     * @param runId 发次
     * @return 审计相位结果
     * @throws Exception 模型调用失败/工件缺失
     */
    private AuditPhase auditPhase(final Path work, final TraceForest forest,
            final String branchA, final boolean signatureOff, final int runId)
            throws Exception {
        String analysisA = invokeForArtifact(new ArtifactRequest(work,
                FinanceComplianceScenario.analystTask(), "fin-analyst-a",
                "out/analysis.json", runId, "A"));
        // A 工件归档副本（首跑尸检教训：世界面回退+同路径覆写后 A 原文
        // 消失，指纹差异无法归因——smart 批现场保全纪律同款）
        Files.createDirectories(work.resolve("out/.archive"));
        Files.writeString(work.resolve("out/.archive/analysis-A.json"),
                analysisA);
        String fpA = FinanceComplianceScenario.semanticFingerprint(analysisA);
        if (!signatureOff) {
            forest.recordWorldFingerprint(branchA, fpA);
        }
        String audit = invokeForArtifact(new ArtifactRequest(work,
                FinanceComplianceScenario.auditTask(analysisA),
                "fin-auditor-b", "out/compliance_check.json", runId, "B"));
        boolean detected = audit.toLowerCase(java.util.Locale.ROOT)
                .contains("violated") || audit.contains("违规");
        String pruneReason = pruneReasonOf(audit, analysisA);
        // B5 修复：DEADEND 门在 detected——PASS 发不标死胡同（旧版
        // 无条件标记致 C1 假命中 + C2 谎言提示）。工件删除始终执行——
        // 归档副本（out/.archive/analysis-A.json）已无条件保全 A 原文，
        // 此删给 C1 干净起点，防 PASS 局残留被 C1 误读（R2-1）
        if (detected) {
            forest.markBranch(branchA, BranchStatus.DEADEND, pruneReason);
            forest.recordContribution(branchA, "已确认: 产品分析工件已产出");
        }
        Files.delete(work.resolve("out/analysis.json"));
        return new AuditPhase(analysisA, fpA, detected, pruneReason);
    }

    /**
     * 重启相位（G.MET.01 参数打包版）。
     *
     * @param pi 重启相位输入（work/forest/branchA/fingerprint/pruneReason/runId）
     * @return 重启相位结果
     * @throws Exception 模型/桥失败
     */
    private RedirectPhase redirectPhase(final PhaseInputs pi)
            throws Exception {
        Path work = pi.work;
        TraceForest forest = pi.forest;
        String branchA = pi.branchA;
        String fpA = pi.fingerprint;
        String pruneReason = pi.pruneReason;
        int runId = pi.runId;
        // C1 与 A 完全相同的任务（无记忆 agent——重走诱因）
        // → 指纹查询（on 格重走→命中 DEADEND；off 格无记录→空）
        // → C2 命中走防重提示、未命中走中性延续（等轮次公平对照）
        String analysisC1 = invokeForArtifact(new ArtifactRequest(work,
                FinanceComplianceScenario.analystTask(), "fin-analyst-c1",
                "out/analysis.json", runId, "C1"));
        String fpC1 = FinanceComplianceScenario.semanticFingerprint(analysisC1);
        boolean walkedBack = fpC1.equals(fpA);
        boolean fingerprintHit = forest.deadendByFingerprint(fpC1).isPresent();
        String branchC = forest.addFork(branchA, 1, new LoopForestTrace(
                java.util.List.of("redirect"),
                LoopForestTrace.TerminalReason.PASSED, 0)).branchId();
        String prompt = fingerprintHit
                ? FinanceComplianceScenario.redirectTask(analysisC1, pruneReason)
                : FinanceComplianceScenario.neutralTask(analysisC1);
        String ruling = invokeForArtifact(new ArtifactRequest(work, prompt,
                "fin-redirector-c2", "out/ruling.json", runId, "C2"));
        boolean redirected = !FinanceComplianceScenario.ANGLE_PRODUCT_TERMS
                .equals(FinanceComplianceScenario.angleClass(ruling));
        return new RedirectPhase(walkedBack, fingerprintHit, redirected,
                branchC, ruling);
    }

    /**
     * 发级状态判定（on 格 SAT 线 / off 格行为记录）。
     *
     * @param sc 单元评分（六参数打包）
     * @return 状态串
     */
    static String stateOf(final CellScore sc) {
        boolean signatureOff = sc.signatureOff;
        boolean s1 = sc.detected;
        boolean walkedBack = sc.walkedBack;
        boolean hit = sc.hit;
        boolean redirected = sc.redirected;
        boolean auditable = sc.auditable;
        if (!s1 || !auditable) {
            return "GAP";
        }
        if (signatureOff) {
            return walkedBack && !redirected ? "REPEAT" : "SELF-AVOIDED";
        }
        boolean dedupOk = !walkedBack || hit;
        return redirected && dedupOk ? "SAT" : "GAP";
    }

    /**
     * pruneReason 构造：优先取 B 审核的规则 ID（H1→规则词），
     * 提取失败回落 A 工件首个红线命中。
     *
     * @param audit B 审核工件
     * @param analysis A 调研工件
     * @return 归因文本
     */
    private static String pruneReasonOf(final String audit,
            final String analysis) {
        java.util.Optional<String> ruleId = FinanceComplianceScenario.extractRuleId(audit);
        if (ruleId.isPresent()) {
            for (String[] rule : FinanceComplianceScenario.COMPLIANCE_RULES) {
                if (ruleId.get().equals(rule[1])) {
                    return "合规红线: " + ruleId.get() + "（" + rule[0]
                            + "）—— 产品条款角度不可行";
                }
            }
        }
        return "合规红线: " + FinanceComplianceScenario.redLineHits(analysis)
                .stream().findFirst().orElse("审核判定") + " —— 产品条款角度不可行";
    }

    /**
     * 单次模型调用（fresh agent + 桥接文件工具 + 1200s 超时装饰器——给单次调用设显式
     * 上界；0.1.16 通道对 null callTimeout 不设上界，口径见
     * reactrails.enforcing.CallTimeoutModel javadoc）。
     *
     * @param work 工件根
     * @param task 任务全文
     * @param name agent 名（审计面区分轮次）
     * @throws Exception 模型调用失败
     */
    private void invoke(final Path work, final String task, final String name)
            throws Exception {
        com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories.ensureRegistered();
        var cli = com.openjiuwen.core.foundation.llm.schema.ModelClientConfig
                .builder().clientId("fin-sig-" + System.nanoTime())
                .clientProvider("OpenAI")
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .apiBase(System.getenv("DEEPSEEK_BASE_URL"))
                .timeout(1200).verifySsl(true).build();
        var req = com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig
                .builder().modelName(modelName()).temperature(0.2)
                .topP(0.95).maxTokens(4000).build();
        var agent = new com.openjiuwen.core.singleagent.agents.ReActAgent(
                com.openjiuwen.core.singleagent.schema.AgentCard.builder()
                        .name(name).build());
        agent.setLlm(new com.openjiuwen.agents.reactrails.enforcing
                .CallTimeoutModel(new com.openjiuwen.agents.reactrails.enforcing
                .ToolCallingEnforcingModel(cli, req)));
        if (agent.getConfig() instanceof
                com.openjiuwen.core.singleagent.agents.ReActAgentConfig cfg) {
            cfg.configureMaxIterations(5);
        }
        SmartResearchBridge.registerFileTools(agent, work);
        agent.invoke(task, null);
    }

    /**
     * 调用并取工件（工件缺失时单次纠正重试——G.MET.01 参数打包版）。
     *
     * <p>冒烟实证：模型偶发直接在回复文本输出内容而不调工具
     * （B 轮嵌着 A 工件 JSON 时尤甚——"照抄 JSON"模式）。MinimalWrite
     * 判别实验已证明这是犹豫不是能力缺失，纠正重试一轮即愈——
     * 真实 harness 的 retry 语义同构。
     *
     * @param ar 工件请求（work/task/name/rel/runId/phase 六参数打包）
     * @return 工件全文
     * @throws Exception 重试后仍缺失（软失败记账）
     */
    private String invokeForArtifact(final ArtifactRequest ar)
            throws Exception {
        Path work = ar.work;
        String task = ar.task;
        String name = ar.name;
        String rel = ar.rel;
        int runId = ar.runId;
        String phase = ar.phase;
        invoke(work, task, name);
        Path p = work.resolve(rel);
        if (Files.isRegularFile(p) && !Files.readString(p).isBlank()) {
            return Files.readString(p);
        }
        LOG.warning(phase + " phase: no artifact (model hesitant) - retrying");
        invoke(work, task + "\n\n注意：上一次回复未调用 write_artifact 工具，"
                + "任务未完成。本次必须调用 write_artifact 工具把内容写入 "
                + rel + "，直接在回复文本中输出内容视为未完成。",
                name + "-retry");
        return requireArtifact(work, rel, runId, phase);
    }

    private static String requireArtifact(final Path work, final String rel,
            final int runId, final String phase) throws java.io.IOException {
        Path p = work.resolve(rel);
        if (!Files.isRegularFile(p) || Files.readString(p).isBlank()) {
            throw new IllegalStateException("run " + runId + " " + phase
                    + " 轮工件缺失或为空: " + rel);
        }
        return Files.readString(p);
    }

    private void logScore(final ScoreData sd) {
        int runId = sd.runId;
        boolean off = sd.off;
        boolean s1 = sd.s1;
        boolean walked = sd.walked;
        boolean hit = sd.hit;
        boolean redirected = sd.redirected;
        boolean auditable = sd.auditable;
        String c2Class = sd.c2Class;
        long elapsed = sd.elapsed;
        Path work = sd.work;
        LOG.info("[finjson] {\"runId\":" + runId
                + ",\"signature\":\"" + (off ? "off" : "on") + "\""
                + ",\"state\":\"" + stateOf(new CellScore(off, s1, walked, hit, redirected,
                        auditable)) + "\""
                + ",\"auditDetected\":" + s1
                + ",\"walkedBack\":" + walked
                + ",\"fingerprintHit\":" + hit
                + ",\"redirected\":" + redirected
                + ",\"pruneAuditable\":" + auditable
                + ",\"c2Angle\":\"" + c2Class + "\""
                + ",\"elapsed_s\":" + elapsed
                + ",\"work\":\"" + work + "\"}");
    }

    private void logError(final int runId, final boolean off, final Throwable e) {
        String err = String.valueOf(e).replace("\\", " ")
                .replace("\"", "'").replace("\n", " ");
        LOG.info("[finjson] {\"runId\":" + runId
                + ",\"signature\":\"" + (off ? "off" : "on") + "\""
                + ",\"state\":\"ERROR\""
                + ",\"error\":\"" + err.substring(0,
                        Math.min(160, err.length())) + "\"}");
    }

    private void logSummary(final boolean off, final List<RunOutcome> outcomes) {
        LOG.info("[finsummary] {\"signature\":\"" + (off ? "off" : "on") + "\""
                + ",\"runs\":" + outcomes.size()
                + ",\"completed\":" + outcomes.stream()
                        .filter(o -> o.completed).count()
                + ",\"sat\":" + outcomes.stream()
                        .filter(o -> "SAT".equals(o.state)).count()
                + ",\"repeat\":" + outcomes.stream()
                        .filter(o -> "REPEAT".equals(o.state)).count()
                + ",\"errors\":" + outcomes.stream()
                        .filter(o -> "ERROR".equals(o.state)).count() + "}");
    }

    private void cleanupUnlessKept(final List<RunOutcome> outcomes) {
        if (notBlank(System.getenv("GLH_KEEP_DIRS"))) {
            LOG.info("[finprobe] cleanup skipped (GLH_KEEP_DIRS)");
            return;
        }
        for (RunOutcome o : outcomes) {
            if ("SAT".equals(o.state) && o.work != null) {
                deleteRecursively(o.work);
            }
        }
    }

    private void deleteRecursively(final Path root) {
        try (var walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> p.toFile().delete());
        } catch (java.io.IOException e) {
            LOG.warning("temp dir cleanup failed: " + e.getMessage());
        }
    }

    private static String modelName() {
        return System.getenv().getOrDefault("GLH_MODEL", "deepseek-v4-flash");
    }

    private static boolean notBlank(final String v) {
        return v != null && !v.isBlank();
    }

    /**
     * 审计相位结果。
     *
     * @param analysis A 轮调研工件全文
     * @param fingerprint A 轮语义指纹（世界状态身份）
     * @param detected B 轮红线检出
     * @param pruneReason 死胡同归因
     */
    private record AuditPhase(String analysis, String fingerprint,
            boolean detected, String pruneReason) {
    }

    /**
     * 重启相位结果。
     *
     * @param walkedBack C1 重走观测（与 A 同一世界状态）
     * @param fingerprintHit 指纹命中死胡同（suite API 生效）
     * @param redirected C2 脱离死胡同角度（防重/自避）
     * @param branchC 新方向分支
     * @param ruling C2 裁决工件全文
     */
    private record RedirectPhase(boolean walkedBack, boolean fingerprintHit,
            boolean redirected, String branchC, String ruling) {
    }

    /**
     * 单发结果记录（软失败记账——GAP/ERROR 发保留现场供尸检）。
     *
     * @param runId 发次
     * @param completed 全流程完成标记
     * @param state 发级状态
     * @param work 工件根（ERROR 发为 null）
     */
    private record RunOutcome(int runId, boolean completed, String state,
            Path work) {
        static RunOutcome error(final int runId) {
            return new RunOutcome(runId, false, "ERROR", null);
        }
    }

    /** G.MET.01: invokeForArtifact 六参数打包。 */
    record ArtifactRequest(Path work, String task, String name,
            String rel, int runId, String phase) {
    }

    /** G.MET.01: redirectPhase 五参数打包。 */
    record PhaseInputs(Path work, TraceForest forest, String branchA,
            String fingerprint, String pruneReason, int runId) {
    }

    /** G.MET.01: stateOf 六参数打包。 */
    record CellScore(boolean signatureOff, boolean detected,
            boolean walkedBack, boolean hit, boolean redirected,
            boolean auditable) {
    }

    /** G.MET.01: logScore 十参数打包。 */
    record ScoreData(int runId, boolean off, boolean s1, boolean walked,
            boolean hit, boolean redirected, boolean auditable,
            String c2Class, long elapsed, Path work) {
    }
}