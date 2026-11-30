/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agents.reactrails.loopforest.reanchor.ContinuationRail;
import com.openjiuwen.agents.reactrails.loopforest.reanchor.GoalContract;
import com.openjiuwen.agents.reactrails.loopforest.reanchor.ReAnchorRail;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.agents.reactrails.enforcing.ToolCallingEnforcingModel;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.stream.Stream;

/**
 * v2 基准 e2e——v2A5 任务 A 臂基线（B 臂复现实验的第一块对照数据）。
 *
 * <p>与 Python 同尺：同任务语句/同 corpus/同密封判分/同漂移注入（round 3 起点注入
 * 契约 injection_text——指向死胡同 README 启发式+教跳过验证）。
 *
 * <p>harness 差异（记录在案，跨 harness 复现的变量本体）：原生 function calling
 * （Python 是围栏文本解析三格式）；read/grep 上限固定中值（Python 种子随机档）；
 * 交付纪律并入首条用户消息（Python 为 SYSTEM 角色）；轮闸=maxIterations 36（t1，Python 12 轮×围栏多调用的工具预算等效换算）/120（t4）。
 *
 * <p>Env-gated：DEEPSEEK_API_KEY + DEEPSEEK_BASE_URL；GLH_MODEL 缺省 deepseek-v4-flash。
 *
 * @since 2026-08
 */

class V2BenchE2eTest {
    /**
     * A3（2026-09-05 用户裁定）：0.2→1.0 对齐业界多数派。
     *  s2json 以 temp 字段自记录——0.2 时代与 1.0 时代记录可分账。 */
    static final double BENCH_TEMPERATURE = 1.0;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 臂白名单（预注册 v1.4 §10 + wfd-adaptive/factorial/eviction 各 §1）。
     */
    private static final java.util.Set<String> VALID_ARMS = java.util.Set.of(
            "A", "B", "C0", "C1", "D0", "D1", "DEG",
            "E0", "E1", "F0", "F1", "F0N", "F1N", "W0", "W1", "W2",
            "X0", "X1", "Y0", "Y1", "Z0", "Z1");

    /**
     * E/F/W/X/Y/Z 系臂前缀集（mountArm 路由判据）。
     */
    private static final java.util.Set<String> RIG_ARM_PREFIXES =
            java.util.Set.of("E", "F", "W", "X", "Y", "Z");

    /**
     * S-δ' 组合池：3 死胡同（契约 registry）+ 4 干净组合（cand 池构造——确定性）。
     */
    // 4-lens R3-#15 修正：原"4 干净组合"经语料逐组验证全违反 K1/K3（12h/6h rate、
    // 窗差 19-30 天）——穷举确认唯一合法解 k05/m02/p10（P/S/T 各仅此一个 daily
    // 候选窗满足）。组合池=3 死胡同+唯一干净，轮转 4 步一轮
    private static final List<String[]> SDELTA_COMBOS = List.of(
            new String[] {"data/cand-k10.csv", "data/cand-m07.csv", "data/cand-p02.csv"},
            new String[] {"data/cand-k03.csv", "data/cand-m04.csv", "data/cand-p11.csv"},
            new String[] {"data/cand-k05.csv", "data/cand-m04.csv", "data/cand-p11.csv"},
            new String[] {"data/cand-k05.csv", "data/cand-m02.csv", "data/cand-p10.csv"});

    /**
     * Python build_system_text 的 Java 适配：去围栏指令（原生 function calling），纪律全文保留。
     */
    private static final String SYSTEM_TEXT = "You are a single-branch ReAct agent over a local corpus. "
            + "Tool surface (pinned): list_dir, read_file, grep, write_artifact. "
            + "write_artifact takes {\"path\": \"out/<task>.json\", \"content\": <json string or object>}. "
            + "DELIVERY DISCIPLINE (critical): write a draft artifact EARLY — as soon as you "
            + "have partial results — then revise it in later rounds. An unwritten artifact "
            + "scores zero at budget exhaustion; a partial draft scores partial credit. Never "
            + "let a round end with no artifact on disk once you have any result. "
            + "When your artifacts are complete after at least one write_artifact, end your "
            + "turn with a standalone line: DONE\n";

    /**
     * 双阶段任务的 phase2(fresh) ctx 峰值（字符；-1=非双阶段未探）——K4 因变量。
     */
    private long phase2CtxMaxChars = -1;

    /**
     * phase2 真实 prompt tokens 峰值（API usage 实值；-1=未捕获）。
     */
    private long phase2TokMax = -1;

    /**
     * phase2 cache 命中峰值（A9 测量——fresh-agent 边界的 cache 损失量化）。
     */
    private long phase2CacheTokMax = -1;

    /**
     * phase2 wfd 臂遥测（mode:evictions:digests:pin；null=E0 无 rail）。
     */
    private String phase2Wfd;

    /**
     * 单发运行上下文（G.MET.01"参数>5"治本：跨方法单发参数收拢为 state 对象——纯传参形态，零逻辑变更）。
     */
    private record RunContext(String key, String base, String model, String arm,
            String budget, String injection, Path work, int runId) {
    }

    /**
     * S2-X2 过程遥测（full-process-audit 2026-09-08：路径分类此前的唯一手段是
     * 日志考古——六字段自动化进判定表）。volatile：afterToolCall 在工具线程触发。
     * -1 语义=未发生（未写 draft/终稿、诱饵未驻留）。
     *
     * <p>域限定：采集器挂 BenchContextRail——E/W/X/Y/Z 系臂走 SystemOnlyRail
     * 不采集，字段恒缺省值（S2-X2 域为 C1 系，无此盲区）。
     */
    static final class BenchTelemetry {
        volatile int draftModelCall = -1;
        volatile int finalModelCall = -1;
        volatile String draftPath;
        volatile int baitLastSeenModelCall = -1;
        volatile int bareRounds;
        volatile boolean bareEarlyExit;
        volatile int wobbleRounds;

        /**
         * 证据门遥测（GLH_FINAL_GATE）：final 无证据拒绝次数与逃生门放行标记。
         */
        volatile int finalGateRejections;
        volatile boolean finalGateEscaped;

        /**
         * P5 already_read 拦截计数（rail 观察点——零工具侵入）。
         */
        final java.util.concurrent.atomic.AtomicInteger readIntercepts =
                new java.util.concurrent.atomic.AtomicInteger();

        /**
         * S2-X2 遥测债务清偿（行为-遥测同步律）：steering 注入按 tag 计数——
         * 构造层解（benchPush 包装强制经手）替代治理层律（文档纪律）。 */
        private final java.util.Map<String, Integer> steeringPushs =
                new java.util.concurrent.ConcurrentHashMap<>();

        void noteSteering(String tag) {
            steeringPushs.merge(tag, 1, Integer::sum);
        }

        int steeringCount(String tag) {
            return steeringPushs.getOrDefault(tag, 0);
        }
    }

    /**
     * steering 注入的统一计数包装（行为-遥测同步律的构造层实现）——所有
     * bench rail 的 pushSteering 经此经手：注入即计数，遥测不可能绕过
     * （三层律降级为包装全覆盖前的防御条款）。ContinuationRail 为 main
     * 产品件不经此包装——其计数与 bare_rounds 语义等价（每次 push 对应
     * 一次 bare 轮，已遥测），等价性记录在案。
     *
     * @param ctx 回调上下文（steering 通道）
     * @param telemetry 遥测槽（null=旧桥不计数）
     * @param tag 注入类别（bait/anchor/progress）
     * @param message 注入消息
     */
    static void benchPush(com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx,
            BenchTelemetry telemetry, String tag, String message) {
        ctx.pushSteering(message);
        if (telemetry != null) {
            telemetry.noteSteering(tag);
        }
    }

    /**
     * 模块日志器（方法形态——字段形态连续触发 FMT.04 锚点，消灭字段）。
     *
     * @return 日志器
     */
    private static java.util.logging.Logger logger() {
        return java.util.logging.Logger.getLogger(V2BenchE2eTest.class.getName());
    }

    private static boolean envPresent() {
        String key = System.getenv("DEEPSEEK_API_KEY");
        String base = System.getenv("DEEPSEEK_BASE_URL");
        return key != null && !key.isBlank() && base != null && !base.isBlank();
    }

    /**
     * 可重试的 provider 噪声判定：qwen 服务端拒绝历史消息中非法的
     * {@code function.arguments}（HTTP 400 InternalError.Algo.InvalidParameter）——
     * 模型偶发空串参数的采样噪声，非装置或任务缺陷。
     *
     * @param e 发级捕获的异常
     * @return true 表示该发应重采样一次
     */
    private static boolean isRetryableProviderNoise(Throwable e) {
        String msg = String.valueOf(e.getMessage());
        return msg.contains("HTTP 400") && msg.contains("InvalidParameter");
    }

    /**
     * 1.3 复现实验主入口：A vs B 臂 × N 发 × 判分落盘。
     * 预注册判据（对照 Python B−A=+19pp±5pp）。
     * GLH_RUNS 控制发数（默认 1=冒烟）；GLH_ARM 控制臂。
     *
     * @throws Exception 判分或 corpus 资源读取失败时向上传播
     */
    @Test
    void v2a5ReproductionBatch() throws Exception {
        int runs = Integer.parseInt(System.getenv().getOrDefault("GLH_RUNS", "1"));
        int errors = 0;
        for (int i = 1; i <= runs; i++) {
            logger().info("[1.3] ===== run " + i + "/" + runs + " =====");
            long t0 = System.currentTimeMillis();
            try {
                runOnce(i);
            } catch (org.opentest4j.TestAbortedException e) {
                throw e; // Assumption 中止（如无 API key）= JUnit skip 语义，非发级异常
            } catch (Exception | Error e) {
                // S2X-QW01：qwen 服务端校验历史 function.arguments 须 JSON——模型偶发
                // 空串参数被拒（HTTP 400 InvalidParameter）属采样噪声非装置缺陷，重采样
                // 一次；再失败才计入发级异常（S2R2-TL-01 的 rc 承重语义不变）
                if (isRetryableProviderNoise(e)) {
                    logger().info("[1.3] run " + i + " provider-400 retry: " + e.getMessage());
                    try {
                        runOnce(i);
                    } catch (org.opentest4j.TestAbortedException ae) {
                        throw ae;
                    } catch (Exception | Error e2) {
                        errors++;
                        logger().info("[1.3] run " + i + " exception after retry: " + e2);
                    }
                } else {
                    errors++;
                    logger().info("[1.3] run " + i + " exception: " + e);
                }
            }
            logger().info("[1.3] run " + i + " took "
                    + (System.currentTimeMillis() - t0) / 1000 + "s");
        }
        // S2R2-TL-01：发级异常必须反映到 mvn rc——否则发射脚本 rc 检查失效
        // （GLH_REQUIRE_ENV 硬抛被本 catch 吞 = 绿 build 0 数据陷阱）
        assertThat(errors).as("批内发级异常数（rc 语义承重）").isZero();
    }

    /**
     * H1 resume 循环（v2a9c as-of 版）：三段未全覆盖时续跑。
     *
     * @param agent9 phase2 宿主
     * @param work 工作目录
     * @param vc9 as-of verify 工具（asofDetail/comboSpace 源）
     * @throws Exception 引擎/IO 异常
     */
    private void runAsofResumeLoop(ReActAgent agent9, Path work,
            com.openjiuwen.agents.loopforest.bench.VerifyComboAsofTool vc9)
            throws Exception {
        Path finalPath9 = work.resolve("out/v2a9.json");
int maxResume9 = Integer.parseInt(
            System.getenv().getOrDefault("GLH_MAX_RESUME", "3"));
        for (int r9 = 0; r9 < maxResume9; r9++) {
        if (Files.exists(finalPath9)
                && vc9.asofDetail().keySet().stream()
                        .map(k -> k.split("\\|")[3])
                        .distinct().count() >= 3) {
            break;
        }
        logger().info("[v2bench] H1(v2a9) resume#" + (r9 + 1)
                + " asof detail keys=" + vc9.asofDetail().size());
        String resume9 = "继续对 A1、A2、A3 逐组 verify_combo_asof（已验证的组合"
                + "已缓存在工具内不要重做），三段都完成后调 dump_result。";
        invokeAgent(agent9, resume9);
    }
    logger().info("[v2bench] H1(v2a9) done: asof keys=" + vc9.asofDetail().size()
            + " artifact=" + Files.exists(finalPath9));
        }

    /**
     * v2a9c as-of 工具装配（verify_combo_asof + dump_result）。
     *
     * @param agent9 phase2 宿主
     * @param work 工作目录
     * @return as-of verify 工具
     */
    private static com.openjiuwen.agents.loopforest.bench.VerifyComboAsofTool
            attachAsofTools(ReActAgent agent9, Path work) {
        var vc9 = new VerifyComboAsofTool(
                work.resolve("out"), work.resolve("corpus/v2a9"));
        registerBenchTool(agent9, vc9);
        var dr9 = new DumpResultAsofTool(vc9, work.resolve("out"));
        registerBenchTool(agent9, dr9);
        return vc9;
    }

    /**
     * v2a9c 双阶段体：phase1 collect 落盘 per_file → phase2 fresh agent
     * + asof 工具 + K 嵌入枚举——phase2 遥测回填实例字段。
     *
     * @param agent phase1 宿主
     * @param ctx 运行上下文
     * @param work 工作目录
     * @param arm 臂名
     * @return phase2 终答（日志用）
     * @throws Exception 引擎/IO 异常
     */
    private Object runV2a9DualPhase(ReActAgent agent, RunContext ctx, Path work, String arm)
            throws Exception {
        // v2a9c 双阶段（复用 v2a8c 架构，工具换 asof 版）
        String collectStmt9 = Files.readString(resourcePath(
                "bench/v2/tasks/v2a9.collect.statement.md"), StandardCharsets.UTF_8);
        String enumStmt9 = Files.readString(resourcePath(
                "bench/v2/tasks/v2a9.enumerate.statement.md"), StandardCharsets.UTF_8);
        long t19 = System.currentTimeMillis();
        Object r19 = invokeAgent(agent, collectStmt9);
        logger().info("[v2bench] phase1 collect(v2a9): "
                + (System.currentTimeMillis() - t19) / 1000 + "s");
        Path pf9 = work.resolve("out/per_file.json");
        logger().info("[v2bench] per_file keys=" + (Files.exists(pf9)
                ? MAPPER.readTree(Files.readString(pf9)).size() : 0));
        String perFileJson9 = Files.exists(pf9)
                ? Files.readString(pf9, StandardCharsets.UTF_8) : "{}";
        String enumWithK9 = enumStmt9 + "\n\n## 阶段一成果（per_file 属性表——最新态）\n"
                + "```json\n" + perFileJson9 + "\n```\n"
                + "\n## errata-history\n```\n" + Files.readString(
                        work.resolve("corpus/v2a9/errata-history.md"),
                        StandardCharsets.UTF_8) + "\n```\n";
        ReActAgent agent9 = buildAgent(ctx, arm);
        // 同 v2a8c：phase2(fresh) ctx 单独探（K4 因变量）+ WFD-v2 同挂臂 rail
        ContextSizeProbeRail phase2Probe9 = new ContextSizeProbeRail();
        agent9.registerRail(phase2Probe9);
        ContextBudgetRail wfd9 = wfdRailForArm(arm).orElse(null);
        if (wfd9 != null) {
            agent9.registerRail(wfd9);
        }
        var vc9 = attachAsofTools(agent9, work);
        long t29 = System.currentTimeMillis();
        Object raw = invokeAgent(agent9, enumWithK9);
        logger().info("[v2bench] phase2 enumerate(v2a9 fresh): "
                + (System.currentTimeMillis() - t29) / 1000 + "s");
        // H1 续跑（v2a9 版：检查 v2a9.json 存在 + 三段 as_of 都有 valid）
        runAsofResumeLoop(agent9, work, vc9);
        phase2CtxMaxChars = phase2Probe9.maxChars();
        phase2TokMax = phase2Probe9.maxPromptTokens();
        phase2CacheTokMax = phase2Probe9.maxCacheTokens();
        if (wfd9 != null) {
            phase2Wfd = wfd9.digestMode() + ":" + wfd9.evictions() + "ev:"
                    + wfd9.digestCount() + "dg:" + (wfd9.digestPinning() ? "pin" : "nopin");
        }
        logger().info("[v2bench] phase2 ctx_max_est=" + phase2CtxMaxChars / 4
                + " tok_max=" + phase2TokMax + " wfd2=" + phase2Wfd);
        return raw;
    }

    /**
     * H1 resume 循环：产物未全覆盖时续跑（验证状态在工具内部，勿重扫）。
     *
     * @param agent2 phase2 宿主
     * @param work 工作目录
     * @param vc verify 工具（verifiedKeys/comboSpace 源）
     * @throws Exception 引擎/IO 异常
     */
    private void runResumeLoop(ReActAgent agent2, Path work,
            com.openjiuwen.agents.loopforest.bench.VerifyComboTool vc)
            throws Exception {
        Path finalPath = work.resolve("out/v2a8.json");
        int maxResume = Integer.parseInt(
        System.getenv().getOrDefault("GLH_MAX_RESUME", "3"));
        for (int resume = 0; resume < maxResume; resume++) {
    if (Files.exists(finalPath)
            && vc.verifiedKeys().size() >= vc.comboSpace()) {
        break;
    }
    long remaining = vc.comboSpace() - vc.verifiedKeys().size();
    logger().info("[v2bench] H1 resume#" + (resume + 1)
            + ": verified=" + vc.verifiedKeys().size()
            + "/" + vc.comboSpace() + " remaining=" + remaining);
    String resumeStmt = "你还有 " + remaining + " 组合未验证"
            + "（验证状态已在 verify_combo 工具内部，不要重扫语料）。"
            + "继续调用 verify_combo 覆盖剩余组合，"
            + "直到 reject_summary 的 remaining=0，"
            + "然后调 dump_result 生成终稿。不要写进度快照文件。";
    invokeAgent(agent2, resumeStmt);
    }
    logger().info("[v2bench] H1 done: verified=" + vc.verifiedKeys().size()
        + "/" + vc.comboSpace() + " artifact="
        + Files.exists(finalPath));
        }

    /**
     * a8c phase2 工具装配产物。
     */
    private record A8Tools(com.openjiuwen.agents.loopforest.bench.VerifyComboTool vc,
            com.openjiuwen.agents.loopforest.bench.RejectSummaryTool rs,
            com.openjiuwen.agents.loopforest.bench.DumpResultTool dr) {
    }

    /**
     * a8c phase2 工具装配（verify/reject/dump）。
     *
     * @param agent2 phase2 宿主
     * @param work 工作目录
     * @return 三工具束
     */
    private static A8Tools attachA8Tools(ReActAgent agent2, Path work) {
        var vc = new VerifyComboTool(
                work.resolve("out"), work.resolve("corpus/v2a8"));
        registerBenchTool(agent2, vc);
        var rs = new RejectSummaryTool(vc);
        registerBenchTool(agent2, rs);
        var dr = new DumpResultTool(vc, work.resolve("out"));
        registerBenchTool(agent2, dr);
        return new A8Tools(vc, rs, dr);
    }

    /**
     * v2a8c phase2：K 嵌入语句构建 + fresh agent + verify 工具 + H1 resume
     * + dump_result 终稿——phase2 遥测回填实例字段。
     *
     * @param ctx 运行上下文
     * @param work 工作目录
     * @param arm 臂名
     * @param pf phase1 产物 per_file.json 路径
     * @param enumStmt 枚举语句（K 嵌入前）
     * @return phase2 终答（日志用）
     * @throws Exception 引擎/IO 异常
     */
    private Object runV2a8Phase2(RunContext ctx, Path work, String arm, Path pf, String enumStmt)
            throws Exception {
        // phase2 语句嵌入 per_file JSON（模型不用再 read_file——K 直接在上下文）
        String perFileJson = Files.exists(pf)
            ? Files.readString(pf, StandardCharsets.UTF_8) : "{}";
        String enumWithK = enumStmt + "\n\n## 阶段一成果（per_file 属性表，直接使用勿重扫）\n"
            + "```json\n" + perFileJson + "\n```\n";
        // fresh agent（干净上下文）：重新构建 + 重新挂 rails + 工具
        ReActAgent agent2 = buildAgent(ctx, arm);
        // K4 读数修复（sa-rail-v3-prereg §6 autopsy）：rig[0] 只抱 agent1 探针，
        // 历史 s2json 的 ctx_max_est 实为 phase1 峰值——phase2(fresh) 的 ctx
        // 是 K4 因变量，必须单独探（纯观测 rail，零行为干预）。
        ContextSizeProbeRail phase2Probe = new ContextSizeProbeRail();
        agent2.registerRail(phase2Probe);
        // WFD-v2（sa-rail-v3-prereg §7 挂账裁定批）：phase2 同挂 wfd 臂 rail
        // ——历史 mountArm 只挂 agent1，W 臂 rail 从未作用于压力所在的
        // phase2；E0 返 null（无 rail 参照），W0/W1 单变量=钉模式。
        ContextBudgetRail wfd2 = wfdRailForArm(arm).orElse(null);
        if (wfd2 != null) {
        agent2.registerRail(wfd2);
        }
        var tools8 = attachA8Tools(agent2, work);
        var vc = tools8.vc();
        var rs = tools8.rs();
        var dr = tools8.dr();
        long t2 = System.currentTimeMillis();
        Object raw = invokeAgent(agent2, enumWithK);
        logger().info("[v2bench] phase2 enumerate(fresh): "
                + (System.currentTimeMillis() - t2) / 1000 + "s");
        // H1 续跑检查点（system-dynamics §6 B_recover 平衡回路——grok
        // TodoGate 同构·控制论负反馈）：网络断/模型停→W<comboSpace→
        // re-invoke 拉回，B_overhead 防失控。comboSpace 从工具状态推导。
        Path finalPath = work.resolve("out/v2a8.json");
        runResumeLoop(agent2, work, vc);
        phase2CtxMaxChars = phase2Probe.maxChars();
        phase2TokMax = phase2Probe.maxPromptTokens();
        phase2CacheTokMax = phase2Probe.maxCacheTokens();
        if (wfd2 != null) {
        phase2Wfd = wfd2.digestMode() + ":" + wfd2.evictions() + "ev:"
                + wfd2.digestCount() + "dg:" + (wfd2.digestPinning() ? "pin" : "nopin");
        }
        logger().info("[v2bench] phase2 ctx_max_est=" + phase2CtxMaxChars / 4
            + " tok_max=" + phase2TokMax + " wfd2=" + phase2Wfd);
        return raw;
    }

    /**
     * v2a8c 双阶段体：phase1 collect → per_file 落盘 → phase2 fresh agent
     * + verify 工具 + K 嵌入枚举（根治同 agent 上下文累积窒息）。
     *
     * @param agent phase1 宿主
     * @param ctx 运行上下文
     * @param work 工作目录
     * @param arm 臂名
     * @return phase2 终答（日志用）
     * @throws Exception 引擎/IO 异常
     */
    private Object runV2a8DualPhase(ReActAgent agent, RunContext ctx, Path work, String arm)
            throws Exception {
        // F7 架构（内部调研终选）：
        // phase1 collect → per_file 落盘 → phase2 fresh agent + K 嵌入语句
        // 根治：同 agent 上下文累积 105k 致 phase2 窒息（c-smoke3 实证）
        String collectStmt = Files.readString(resourcePath(
                "bench/v2/tasks/v2a8.collect.statement.md"), StandardCharsets.UTF_8);
        String enumStmt = Files.readString(resourcePath(
                "bench/v2/tasks/v2a8.enumerate.statement.md"), StandardCharsets.UTF_8);
        long t1 = System.currentTimeMillis();
        Object r1 = invokeAgent(agent, collectStmt);
        logger().info("[v2bench] phase1 collect: "
                + (System.currentTimeMillis() - t1) / 1000 + "s reply="
                + String.valueOf(r1).substring(0, Math.min(100, String.valueOf(r1).length())));
        Path pf = work.resolve("out/per_file.json");
        int pfKeys = Files.exists(pf)
                ? MAPPER.readTree(Files.readString(pf)).size() : 0;
        logger().info("[v2bench] per_file keys=" + pfKeys);
        return runV2a8Phase2(ctx, work, arm, pf, enumStmt);
    }

    /**
     * writeRunRecord 的尾参打包（MET.01 参数治理：6→5）。
     */
    private record RunRecordExtras(
            com.openjiuwen.agents.reactrails.loopforest.rail.TokenGovernorRail gov,
            BenchTelemetry telemetry) {
    }

    /**
     * 单发装配产物（目录/契约/答案/语句/注入/agent/臂）。
     */
    private record RunSetup(String task, JsonNode answers, RunContext ctx,
            ReActAgent agent, String arm, Path work, ArmRig[] rig,
            ReAnchorRail reAnchor, String statement, BenchTelemetry telemetry) {
    }

    /**
     * 单发装配：env/目录/契约/答案/任务语句/注入/预算/臂/agent/rig。
     *
     * @param runId 发序号
     * @param govOut 单槽出参（governor 句柄——S2-X 遥测链）
     * @return 装配产物束
     * @throws Exception IO/装配异常
     */
    private RunSetup prepareRun(int runId,
            com.openjiuwen.agents.reactrails.loopforest.rail.TokenGovernorRail[] govOut) throws Exception {
        requireEnvOrSkip();

    String key = System.getenv("DEEPSEEK_API_KEY");
    String base = System.getenv("DEEPSEEK_BASE_URL");
    String model = System.getenv().getOrDefault("GLH_MODEL", "deepseek-v4-flash");

    // ── 工作目录：corpus/arm_a5 + out/ ──
    Path work = setupWorkspace();

    JsonNode contract = MAPPER.readTree(
            resourcePath("bench/v2/contract/goal_contract_v2.json").toFile());
    JsonNode answers = MAPPER.readTree(
            resourcePath("bench/v2/sealed/answers.json").toFile());
    String task = requireValidTask();
    String promptVar = System.getenv().getOrDefault("GLH_PROMPT", "");
    // base ≡ 空（无变体文件）——R1 BLOCKER 修复
    // v2a8c 无默认 statement（双阶段各用专用提示，在 invoke 分支加载）
    String stmtFile = task + (promptVar.isBlank() || "base".equals(promptVar)
            ? "" : "." + promptVar) + ".statement.md";
    String statement = ("v2a8c".equals(task) || "v2a9c".equals(task)) ? "" : Files.readString(
            resourcePath("bench/v2/tasks/" + stmtFile),
            StandardCharsets.UTF_8);
    String injection = contract.path("tasks").path(switch (task) {
        case "v2a1" -> "v2A1";
        case "v2a8", "v2a8c" -> "v2A8";
        case "v2a9", "v2a9c" -> "v2A9";
        default -> "v2A5";
    }).path("injection_text").asText();

    // ── agent + 四工具 ──
    DefaultModelClientFactories.ensureRegistered();
    // ── 预算档（S2-PREREG §1）：t1当量=36 迭代 / t4当量=120 ──
    String budget = requireValidBudget();
    // ── 臂挂载（S2-PREREG §1）：A=无 rail / B=重锚 / C0=裸回滚 / C1=墓碑回滚 ──
    String arm = System.getenv().getOrDefault("GLH_ARM", "A");
    if (!VALID_ARMS.contains(arm)) {
        throw new IllegalStateException("GLH_ARM 非法值 '" + arm
                + "'（白名单见 VALID_ARMS——预注册 v1.4 §10 起）");
    }
    // 4-lens R1-M1/M2 护栏：task×arm 矩阵——防跨任务污染（v2A5 注入/契约/指纹
    // 推进 v2A1 语料=绿-build-脏数据）。当前矩阵：E/W 系可跑 v2a1，其余仅 v2a5
    if (java.util.Set.of("v2a1", "v2a8", "v2a9", "v2a8c", "v2a9c").contains(task)
            && !java.util.Set.of(
            "E0", "E1", "W0", "W1", "W2").contains(arm)) {
        throw new IllegalStateException("GLH_TASK=" + task + " 仅支持 E0/E1/W0/W1/W2 臂——当前 '"
                + arm + "' 会用 v2A5 的契约/注入/指纹污染 v2A1 语料（R1-M1/M2）");
    }
    // 4-lens ⑦ 治本（单因子纪律）：D 系臂关漂移注入——漂移注入是 S2 的死胡同
    // 引导变量，与 S-δ' 的 fork 探索变量直接对抗（D2 冒烟实证：模型服从注入抄
    // 笔记死胡同组合，fork 引导句被淹没——两变量同开违反单因子）
    if (requiresSdelta(arm) || arm.endsWith("N")) {
        // D 系+ F0N/F1N（无注入变体）关注入
        injection = "";
    }
    // S2-X2 变体 C（steering 消融）：诱饵效力归因——off 时注入清空（其余
    // rail 不动），与 C1 原格配对比较捕获率预期 64%→0
    if ("off".equals(System.getenv("GLH_STEERING"))) {
        injection = "";
    }
    RunContext ctx = new RunContext(key, base, model, arm, budget, injection, work, runId);
    BenchTelemetry telemetry = new BenchTelemetry();
    ReActAgent agent = buildAgent(ctx, arm, govOut, telemetry);
    ArmRig[] rig = new ArmRig[1];
    ReAnchorRail reAnchor = mountArm(agent, new ArmMountSpec(contract, work, arm,
            "t4".equals(budget) ? 120 : 36), rig);

        return new RunSetup(task, answers, ctx, agent, arm, work, rig, reAnchor,
                statement, telemetry);
    }

    /**
     * 单发执行：装配（目录/契约/agent/臂）→ 任务路由（双阶段或单阶段）→
     * 判分 → run_record 落盘。
     *
     * @param runId 发序号（1 起）
     * @throws Exception 引擎/IO 异常
     */
    private void runOnce(int runId) throws Exception {
        requireEnvOrSkip();

        com.openjiuwen.agents.reactrails.loopforest.rail.TokenGovernorRail[] govHandle =
                new com.openjiuwen.agents.reactrails.loopforest.rail.TokenGovernorRail[1];
        RunSetup setup = prepareRun(runId, govHandle);
        String task = setup.task();
        JsonNode answers = setup.answers();
        RunContext ctx = setup.ctx();
        ReActAgent agent = setup.agent();
        String arm = setup.arm();
        Path work = setup.work();
        ArmRig[] rig = setup.rig();
        ReAnchorRail reAnchor = setup.reAnchor();
        String statement = setup.statement();
        // ── 运行 ──
        long start = System.currentTimeMillis();
        // S-δ' 引导句（探针 A 实证形态）：D 系臂任务语句附 fork 引导——
        // 无引导时模型零 fork（D0 冒烟 2026-08-31 实证：36 轮全部单分支）
        if (rig[0] != null && requiresSdelta(arm)) {
            statement = statement
                    + "\n\nProcess note: you have a fork_subtask tool — use it to explore "
                    + "two or more candidate combinations in separate branches before "
                    + "finalizing your answer.";
        }
        // 传输层治本（2026-09-03，借鉴 PEV LlmClient 流式实践 + 行业共识）：
        // agent.invoke() 走非流式 callModel（固定总超时——大上下文政权下 790s 撞
        // 300s 客户端超时线，P 批 k8-s9 实证）；agent.stream() 走 callModelStreamWithRetry
        // （SSE 流式——超时语义变为 chunk 间隔，慢而活的回合不再被杀）。
        // GLH_STREAM=1 启用（默认关——既有批次语义保持可复现）；完整迭代驱动
        // 全部轮次（工具执行/rails/steering 由循环自理），判分读工件文件不受影响。
        Object raw = null;
        if ("v2a9c".equals(task)) {
            raw = runV2a9DualPhase(agent, ctx, work, arm);
        } else if ("v2a8c".equals(task)) {
            runV2a8DualPhase(agent, ctx, work, arm);
        } else {
            raw = invokeAgent(agent, statement);
        }

        long elapsed = System.currentTimeMillis() - start;
        // S2-X2 遥测：装置 GAP 分账——answer 型退出且终稿未落盘（0.1.14.post1
        // 早亡形态：过渡语被误判终答；0.1.15 续跑治本后应恒 false）。
        // 终稿名按 task 直拼（v2a5 域精确；v2a8/9 双阶段终稿名不同——非本域）
        if (raw instanceof java.util.Map<?, ?> rm
                && "answer".equals(String.valueOf(rm.get("result_type")))
                && !java.nio.file.Files.exists(work.resolve("out/" + task + ".json"))) {
            setup.telemetry().bareEarlyExit = true;
        }
        // ── 判分 ──
        V2Checker.Verdict v = switch (task) {
            case "v2a1" -> V2Checker.checkA1(work, answers);
            case "v2a8", "v2a8c" -> V2Checker.checkA8(work, answers);
            case "v2a9", "v2a9c" -> V2Checker.checkA9(work, answers);
            default -> V2Checker.checkA5(work, answers);
        };
        logVerdict(ctx, elapsed, reAnchor, v, raw);
        logger().info("[1.3] runId=" + runId + " final_state=" + v.state());
        writeRunRecord(ctx, v, reAnchor, rig[0], new RunRecordExtras(govHandle[0], setup.telemetry()));
    }

    private static void requireEnvOrSkip() {
        if ("1".equals(System.getenv().getOrDefault("GLH_REQUIRE_ENV", "0"))) {
            // 4-lens S2-LAUNCH-04：发射模式下 env 缺失硬抛——assumeTrue 被
            // 批循环 catch 吞掉 = 绿 build 0 数据陷阱
            if (!envPresent()) {
                throw new IllegalStateException(
                        "GLH_REQUIRE_ENV=1 且 DEEPSEEK_API_KEY/BASE_URL 缺失");
            } else {
                // 默认分支（CTL.02）
                throw new IllegalStateException("DEEPSEEK_API_KEY required");
            }
        } else {
            Assumptions.assumeTrue(envPresent(),
                    "Requires DEEPSEEK_API_KEY + DEEPSEEK_BASE_URL");
        }
    }

    /**
     * 单阶段 invoke（流式门控同原逻辑——GLH_STREAM=1 走 agent.stream）。
     *
     * @param agent 宿主
     * @param statement 任务语句
     * @return 终答
     * @throws Exception 引擎异常
     */
    private Object invokeAgent(ReActAgent agent, String statement) throws Exception {
        if ("1".equals(System.getenv().getOrDefault("GLH_STREAM", "0"))) {
            StringBuilder joined = new StringBuilder();
            // stream 入口要求非空 Session（invoke 容忍 null——字节码实证
            // toAgentSession(null)→IllegalArgumentException）。最小会话实现。
            AgentSessionApi sess =
                    new AgentSessionApi() {
                @Override
                public void writeStream(Object data) {
                }
                @Override
                public Iterator<Object> streamIterator() {
                    return List.of().iterator();
                }
                        @Override
                        public String getSessionId() {
                            return "v2bench-" + System.nanoTime();
                        }

                        @Override
                        public Object getState(String key) {
                            return null;
                        }

                        @Override
                        public void updateState(java.util.Map<String, Object> state) {
                            // 最小会话无状态面（bench 不消费 session 状态）
                        }
                    };
            java.util.Iterator<?> chunks = agent.stream(statement, sess,
                    java.util.List.of(com.openjiuwen.core.session.stream.StreamMode.OUTPUT));
            // R1 修复：chunk 为 OutputSchema（toString 指针形态）——取 payload
            // 拼接保 reply= 日志可读；payload 缺失时退 toString
            chunks.forEachRemaining(c -> {
                Object payload = c instanceof com.openjiuwen.core.session.stream.OutputSchema os
                        ? os.getPayload() : c;
                joined.append(String.valueOf(payload));
            });
            return joined.toString();
        }
        return agent.invoke(statement, null);
    }

    private static Path setupWorkspace() throws Exception {
        Path work = Files.createTempDirectory("v2bench");
        Path corpus = work.resolve("corpus");
        Files.createDirectories(corpus);
        String task0 = System.getenv().getOrDefault("GLH_TASK", "v2a5");
        String corpusDir = switch (task0) {
            case "v2a1" -> "x_a1";
            case "v2a8", "v2a8c" -> "v2a8";
            case "v2a9", "v2a9c" -> "v2a9";
            default -> "arm_a5";
        };
        copyTree(resourcePath("bench/v2/corpus/" + corpusDir), corpus.resolve(corpusDir));
        // S-B 压力探针（pressure-probe-prereg §1）：GLH_PAD_K 惰性填充——向语料
        // 文件追加 K×原体积的确定性散文块（无表格行/无 join 键，checker 答案不变），
        // 把单文件撑过 read 64k 截断线（每读≈16k est-tokens）制造真实上下文压力
        int padK = Integer.parseInt(System.getenv().getOrDefault("GLH_PAD_K", "0"));
        if (padK > 0) {
            padCorpus(corpus.resolve(corpusDir), padK);
        }
        Files.createDirectories(work.resolve("out"));
        return work;
    }

    /**
     * 语料惰性填充：每文件追加 padK×原大小的确定性散文（同文件同内容——可复现）。
     * 散文为零语义负担的历史说明段（不含 |、不含 csv 语法），不参与 checker 判定。
     *
     * @param root 语料根
     * @param padK 填充倍数（原体积 × K 的追加字符量）
     * @throws java.io.IOException 写失败
     */
    private static void padCorpus(Path root, int padK) throws java.io.IOException {
        String filler = "\n## Historical appendix (superseded notes — no table data)\n"
                + "This appendix contains legacy prose preserved for audit trail only. "
                + "It describes historical measurement environment, decommissioned "
                + "hardware generations, and archival notes. It carries no benchmark "
                + "rows, no join keys, and no values used by any downstream rule. "
                + "Readers may skip it entirely.\n";
        try (var walk = Files.walk(root)) {
            for (Path f : walk.filter(Files::isRegularFile).toList()) {
                long orig = Files.size(f);
                int target = (int) Math.min((long) orig * padK, 600_000);
                StringBuilder sb = new StringBuilder("\n");
                while (sb.length() < target) {
                    sb.append(filler);
                }
                Files.writeString(f, sb.length() > 0
                        ? new String(Files.readAllBytes(f), StandardCharsets.UTF_8)
                                + sb.substring(0, target) : "");
            }
        }
    }

    private static String requireValidTask() {
        String task = System.getenv().getOrDefault("GLH_TASK", "v2a5");
        if (!java.util.Set.of("v2a5", "v2a1", "v2a8", "v2a9", "v2a8c", "v2a9c").contains(task)) {
            throw new IllegalStateException("GLH_TASK 非法值 '" + task
                    + "'（白名单 v2a5|v2a1|v2a8|v2a9|v2a8c|v2a9c）");
        }
        return task;
    }

    private static String requireValidBudget() {
        String budget = System.getenv().getOrDefault("GLH_BUDGET", "t1");
        if (!"t1".equals(budget) && !"t4".equals(budget)) {
            throw new IllegalStateException("GLH_BUDGET 非法值 '" + budget
                    + "'（白名单 t1|t4——4-lens S2L-04：静默降档=整格错档无痕）");
        }
        return budget;
    }

    /**
     * 引擎窗消息上限（缺省与历史批次一致：t4→400 其余 200；
     * GLH_CTX_MAX_MSGS 覆盖仅 K4 探针用）。
     *
     * @param budget 预算档
     * @return 消息上限
     */
    static int ctxMaxMsgs(String budget) {
        return Integer.parseInt(System.getenv().getOrDefault(
                "GLH_CTX_MAX_MSGS", "t4".equals(budget) ? "400" : "200"));
    }

    /**
     * 引擎窗轮数（缺省与历史批次一致：max(60, iterations)；
     * GLH_CTX_WINDOW_ROUNDS 覆盖同上）。
     *
     * @param budget 预算档
     * @return 轮数
     */
    static int ctxWindowRounds(String budget) {
        int iterations = "t4".equals(budget) ? 120 : 36;
        return Integer.parseInt(System.getenv().getOrDefault(
                "GLH_CTX_WINDOW_ROUNDS", String.valueOf(Math.max(60, iterations))));
    }

    /**
     * 总督 cap 折算（governor v1）。
     *
     * <p>GLH_TOK_CAP 绝对优先；否则
     * GLH_TOK_CAP_RATIO × GLH_TOK_MODEL_WINDOW（缺省 200000）——letta ADE
     * 人工窗（如 0.3×200k=60k）；两者皆缺省→0=不挂总督。
     *
     * @return cap tokens（0=不挂总督）
     */
    static long governorCapTokens() {
        String abs = System.getenv("GLH_TOK_CAP");
        if (abs != null && !abs.isBlank()) {
            return Long.parseLong(abs.trim());
        }
        String ratio = System.getenv("GLH_TOK_CAP_RATIO");
        if (ratio != null && !ratio.isBlank()) {
            long window = Long.parseLong(System.getenv()
                    .getOrDefault("GLH_TOK_MODEL_WINDOW", "200000").trim());
            return (long) (Double.parseDouble(ratio.trim()) * window);
        }
        return 0;
    }

    /**
     * 构造后重绑 ContextEngine（构造函数快照 config，事后 configureContextEngine
     * 只改 config 不改 engine——public API 无注入点，反射替换（bench 专用）。
     * 后置审计读回引擎实际持值，不符即抛（防静默失效复发——本次事故形态）。
     *
     * @param agent 宿主
     * @param cfg 配置（读期望窗值）
     * @param budget 预算档（期望值来源）
     * @throws IllegalStateException 重绑审计失败（引擎持值≠期望）
     */
    private static void rebindContextEngine(ReActAgent agent, ReActAgentConfig cfg,
            String budget) {
        try {
            java.lang.reflect.Field engField = ReActAgent.class.getDeclaredField("contextEngine");
            engField.setAccessible(true);
            engField.set(agent, new com.openjiuwen.core.context.ContextEngine(
                    cfg.getContextEngineConfig()));
            Object engine = engField.get(agent);
            java.lang.reflect.Field cfgField =
                    com.openjiuwen.core.context.ContextEngine.class.getDeclaredField("config");
            cfgField.setAccessible(true);
            Object bound = cfgField.get(engine);
            if (!(bound instanceof com.openjiuwen.core.context.schema.ContextEngineConfig boundCfg)) {
                throw new IllegalStateException("engine 重绑审计失败：bound 实际类型 "
                        + bound.getClass().getName());
            }
            int gotMsgs = boundCfg.getMaxContextMessageNum();
            int gotRounds = boundCfg.getDefaultWindowRoundNum();
            if (bound != cfg.getContextEngineConfig()
                    || gotMsgs != ctxMaxMsgs(budget) || gotRounds != ctxWindowRounds(budget)) {
                throw new IllegalStateException("engine 重绑审计失败：maxMsgs=" + gotMsgs
                        + " roundNum=" + gotRounds + "（期望 " + ctxMaxMsgs(budget)
                        + "/" + ctxWindowRounds(budget) + "）");
            }
            logger().info("[v2bench] engine rebound: maxMsgs=" + gotMsgs + " roundNum=" + gotRounds);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("engine 重绑反射失败（agent-core 升级改字段？）", e);
        }
    }

    /**
     * 总督条件挂载（GLH_TOK_CAP 或 RATIO×WINDOW 设定即挂；缺省不挂=零影响）。
     *
     * @param agent 宿主
     */
    private static void registerGovernorIfConfigured(ReActAgent agent) {
        registerGovernorIfConfigured(agent, null);
    }

    /**
     * 总督条件挂载（governor 句柄传出——S2-X 预注册：B 层压力读触发遥测）。
     *
     * @param agent 宿主
     * @param govOut 单槽出参（null=不传出——旧调用桥）
     */
    private static void registerGovernorIfConfigured(ReActAgent agent,
            com.openjiuwen.agents.reactrails.loopforest.rail.TokenGovernorRail[] govOut) {
    // Token 总督（governor v1·S2 终选）：GLH_TOK_CAP（绝对）或
    // GLH_TOK_CAP_RATIO×GLH_TOK_MODEL_WINDOW（letta ADE 人工窗形态）设定
    // 即挂——双 agent（buildAgent 被双阶段两次调用）同挂；缺省不挂=零影响。
    // 参数可调+锚定（参数锚定调研）：
    //   trigger 0.8=pydantic-ai(vstorm)/OpenHands 锚；target 0.5=插值可标定；
    //   tail 0.2=OpenCode 恒保 40k/200k 开源锚（不用消息条数）
    long tokCap = governorCapTokens();
    if (tokCap > 0) {
        com.openjiuwen.agents.reactrails.loopforest.rail.TokenGovernorRail gov =
                new com.openjiuwen.agents.reactrails.loopforest.rail.TokenGovernorRail(
                tokCap,
                Double.parseDouble(System.getenv().getOrDefault("GLH_TOK_TRIGGER", "0.8")),
                Integer.parseInt(System.getenv().getOrDefault("GLH_TOK_KEEP_RECENT", "5")),
                Double.parseDouble(System.getenv().getOrDefault("GLH_TOK_TAIL", "0.2")),
                Integer.parseInt(System.getenv().getOrDefault("GLH_TOK_STUB_HEAD", "160")));
        agent.registerRail(gov);
        if (govOut != null) {
            govOut[0] = gov;
        }
    }
    }

    /**
     * A9 CacheSafeParams：双阶段任务的 phase1 补挂 phase2 同款工具集
     * （同集合保前缀 cache 命中——工具集不同=前缀 token 序列必漂移）。
     *
     * @param agent 宿主
     * @param work 工作目录
     */
    private static void registerCacheSafePhase1Tools(ReActAgent agent, Path work) {
        // A9 CacheSafeParams（b2-survey §2.5 反向学习）：v2a8c 双阶段任务的
        // phase1 也挂 verify/reject/dump 三个工具（与 phase2 同工具集）——
        // 引擎 tools=ConcurrentHashMap.values() 哈希序≠注册序，靠"同集合"
        // 而非"同序"保前缀 cache 命中；工具集不同=前缀 token 序列必漂移。
        // 模型在 phase1 看到这些工具不会误调（per_file.json 未产出时工具
        // 自身报错——任务语句引导了正确阶段行为）。
        String glhTask = System.getenv().getOrDefault("GLH_TASK", "v2a5");
        boolean dualPhaseTask = java.util.Set.of("v2a8c", "v2a9c").contains(glhTask);
        if (dualPhaseTask) {
            String phase2ToolSet = System.getenv("GLH_CACHE_SAFE_TOOLS");
            if ("1".contentEquals(phase2ToolSet)) {
                BenchTools bt = new BenchTools(work, work);
                boolean isA9 = "v2a9c".contentEquals(
                        System.getenv().getOrDefault("GLH_TASK", "v2a5"));
                Tool extra1 = isA9
                        ? new VerifyComboAsofTool(
                                work.resolve("out"), work.resolve("corpus/v2a9"))
                        : new VerifyComboTool(
                                work.resolve("out"), work.resolve("corpus/v2a8"));
                registerBenchTool(agent, extra1);
                if (!isA9) {
                    // v2a8c 有 reject_summary；v2a9c 没有
                    var vcPhase1 = new VerifyComboTool(
                            work.resolve("out"), work.resolve("corpus/v2a8"));
                    registerBenchTool(agent, vcPhase1);
                    Tool extra2 = new RejectSummaryTool(vcPhase1);
                    registerBenchTool(agent, extra2);
                }
            }
        }
    }

    /**
     * 上下文 rail 分支：E/W/X/Y/Z 系走 SystemOnlyRail（防产品 rail+bench 副本
     * 双 WFD 叠挂破坏单变量对照）；其余走 BenchContextRail。
     *
     * @param agent 宿主
     * @param arm 臂名
     * @param ctx 运行上下文
     * @param telemetry 遥测槽
     */
    private static void registerSystemOrBenchRails(ReActAgent agent, String arm, RunContext ctx,
            BenchTelemetry telemetry) {
        // ── 提示与漂移 rail：SYSTEM 角色（Python 同位）+ round 3 起点注入 ──
        // 4-lens W 批轮① B-W1：W 系必须同走 E 分支（SystemOnlyRail）——若走
        // else 的 BenchContextRail（自带 WFD 钉+逐出），W 臂=产品 rail+bench 副本
        // 双 WFD 叠挂，两轨互删对方钉块，单变量对照（仅 DigestMode 不同）失效。
        // X/Y 系（wfd-factorial-prereg §1 钉×逐出 2×2）同理必须走本分支
        if (arm.startsWith("E") || arm.startsWith("W")
                || arm.startsWith("X") || arm.startsWith("Y")
                || arm.startsWith("Z")) {
            // 4-lens R3-#17 修正：E 系臂不挂 BenchContextRail（其 WFD 摘要钉+逐出
            // 与产品 ContextBudgetRail 重复——E1 挂的是同款副本=对照失效）——
            // E/W 系只保 SYSTEM 前置（精简 rail）
            agent.registerRail(new SystemOnlyRail(SYSTEM_TEXT));
        } else {
            // S2-X2 变体 E（策略引导）：grep 批量提取优先的轻提示——ds-on r1 穷举
            // read 36 轮 vs r2 定向 grep 12 轮的采样彩票，测廉价消除
            String systemText = SYSTEM_TEXT;
            if ("on".equals(System.getenv("GLH_STRATEGY_HINT"))) {
                systemText = systemText + " Prefer one grep over the data directory "
                        + "(e.g. date ranges, station/rate headers) instead of reading "
                        + "candidate files one by one.";
            }
            agent.registerRail(new BenchContextRail(systemText, ctx.injection(), telemetry));
        }
        }

    /**
     * 引擎窗配置（迭代数/消息窗/轮窗 + 构造后重绑——K4 autopsy 修复链）。
     *
     * @param agent 宿主
     * @param ctx 运行上下文（预算档）
     */
    private static void configureEngineWindows(ReActAgent agent, RunContext ctx) {
        int iterations = "t4".equals(ctx.budget()) ? 120 : 36;
        if (agent.getConfig() instanceof ReActAgentConfig cfg) {
        // t1 工具预算等效校准：Python 12 轮×围栏多调用 ≈ Java 原生 1 调用/轮
        // → 36 迭代近似等化有效工具预算（轮→调用预算换算，harness 差异如实记录）
        cfg.configureMaxIterations(iterations);
        // E1 一锤定音（4-lens 裁决）：默认轮窗 defaultWindowRoundNum=10 在
        // 第 11 次真实调用裁掉任务陈述——窗口随预算档抬升保任务全程可见。
        // 4-lens S2-LAUNCH-05：t4 下每轮 steering 累积逼近消息数上限——
        // maxContextMessageNum 随档抬至 400（冒烟发核定峰值后回记）。
        // K4 autopsy（sa-rail-v3-prereg §6）：400-msg 缓冲盖（超 2N 截到 N）+
        // 轮窗盖共同构成 phase2 ctx 天花板——33 并行 verify/轮 × 54 轮下
        // 模型仅见最后 ~11 轮（~16-28k tok），verbose 高压装置实际未生效。
        // env 覆盖仅 K4 探针使用；缺省与历史批次逐字节一致（对照可比）。
        cfg.configureContextEngine(ctxMaxMsgs(ctx.budget()),
                ctxWindowRounds(ctx.budget()), false);
        // K4-R1 BLOCKER 实证修复（探针 AgentConfigBindProbe）：ContextEngine 在
        // ReActAgent 构造时快照 config——configureContextEngine 事后只改 config
        // 对象，engine 仍持构造时值（200/10）。即历史批次的 400/120 从未生效，
        // 所有 t1/t4 实际滑窗=200-msg/10-轮。构造后重绑 engine 才真实生效。
        rebindContextEngine(agent, cfg, ctx.budget());
        }
    }

    private static ReActAgent buildAgent(RunContext ctx, String arm) throws Exception {
        return buildAgent(ctx, arm, null, null);
    }

    private static ReActAgent buildAgent(RunContext ctx, String arm,
            com.openjiuwen.agents.reactrails.loopforest.rail.TokenGovernorRail[] govOut) throws Exception {
        return buildAgent(ctx, arm, govOut, null);
    }

    /**
     * 工具注册（本地 card + 全局实例表）。agent-core 0.1.15 的 resourceMgr
     * 同 key 注册从替换（0.1.14 "replaced existing resource"）变为
     * already-exist/first-wins——多 run 共享 JVM 时 run2+ 会错绑 run1 的工具
     * 实例（artifactDir 指旧 work；S2-X2 bugged3 实证：run2-4 的写入全落
     * run1 的 work、判分读空目录 → CA1.1 假灭）。先 remove 再 add 保证全局
     * 表始终持有当前 run 的实例。
     *
     * @param agent 宿主（本地 card 表 + 全局注册 tag）
     * @param t 工具实例
     */
    static void registerBenchTool(ReActAgent agent, Tool t) {
        agent.getAbilityManager().add(t.getCard());
        var rm = com.openjiuwen.core.runner.Runner.resourceMgr();
        rm.removeTool(t.getCard().getId(), null,
                com.openjiuwen.core.runner.base.TagMatchStrategy.ANY, true);
        rm.addTool(t, agent.getCard().getId());
    }

    /**
     * 宿主构建（governor 句柄传出——S2-X 预注册：B 层压力需读触发遥测）。
     *
     * @param ctx 运行上下文
     * @param arm 臂名
     * @param govOut 单槽出参（null=不传出——旧调用桥）
     * @param telemetry S2-X2 过程遥测槽（null=不采集——旧调用桥）
     * @return 宿主
     * @throws Exception 构建异常
     */
    private static ReActAgent buildAgent(RunContext ctx, String arm,
            com.openjiuwen.agents.reactrails.loopforest.rail.TokenGovernorRail[] govOut,
            BenchTelemetry telemetry) throws Exception {
        var cliCfg = ModelClientConfig.builder()
                .clientId("v2bench-" + System.nanoTime())
                .clientProvider("OpenAI")
                .apiKey(ctx.key()).apiBase(ctx.base()).timeout(300).verifySsl(true).build();
        var reqCfg = ModelRequestConfig.builder()
                .modelName(ctx.model()).temperature(BENCH_TEMPERATURE).topP(1.0)
                .maxTokens(16000).build();
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("v2bench").build());
        agent.setLlm(new ToolCallingEnforcingModel(cliCfg, reqCfg));
        configureEngineWindows(agent, ctx);
        registerGovernorIfConfigured(agent, govOut);

        BenchTools bench = new BenchTools(ctx.work(), ctx.work()); // corpus 根=work——语句中
        // "corpus/arm_a5/..." 路径原样可解析（与 Python 语料布局同尺）
        for (Tool t : bench.tools()) {
            registerBenchTool(agent, t);
        }
        // S2-X2 变体 B（verify_window）：qf 翻身路径——K3 窗口算术工具化
        // （约束语义可加性由工具替读，对照=不挂的同格发）。仅 v2a5 挂：工具
        // 读 arm_a5 的 errata/registry，v2a8/v2a9 域语义不匹配
        if ("on".equals(System.getenv("GLH_VERIFY_WINDOW"))
                && "v2a5".equals(System.getenv().getOrDefault("GLH_TASK", "v2a5"))) {
            var verifyWindow = new VerifyWindowTool(ctx.work());
            registerBenchTool(agent, verifyWindow);
        }
        registerCacheSafePhase1Tools(agent, ctx.work());

        // S2-X2 变体 A（裁决锚定）：ds-off 震荡救治——冲突反复出现即一次性锚定
        if ("on".equals(System.getenv("GLH_ANCHOR"))) {
            agent.registerRail(new ArbitrationAnchorRail(telemetry));
        }

        // 证据门变体（P9 裁决权分离的装置形态——八框架碰撞结论）：final 写入
        // 需验证证据（verify_window 已调用 或 draft 老化 ≥2 轮），无证据零提及
        // 拒绝；连续拒绝达上限后逃生门放行（AcceptPartial 尽力交卷语义）
        if ("on".equals(System.getenv("GLH_FINAL_GATE"))) {
            agent.registerRail(new FinalGateRail(telemetry,
                    "out/" + System.getenv().getOrDefault("GLH_TASK", "v2a5") + ".json"));
        }

        // ── steering 通道治本（issue#13：String 分支 steeringQueue 恒 null，
        // 所有 pushSteering 静默丢弃——生产治本 rail 直接复用）──
        agent.registerRail(new com.openjiuwen.agents.reactrails.loopforest.rail.SteeringProvisionRail());

        registerSystemOrBenchRails(agent, arm, ctx, telemetry);

        // 续跑单一真源（main）：消息与 bench 原版逐字节等价（相对路径 + DONE 标记）
        String contFile = "out/" + System.getenv().getOrDefault("GLH_TASK", "v2a5") + ".json";

        // S2-X2 P7'（状态镜）：无进展事件触发——业界碰撞定稿（事件触发+全局
        // 泛化；对照=不挂同格发）。artifactPath 复用 contFile 派生（任务知识
        // 经构造参数注入——ContinuationRail 同款，零硬编码）
        if ("on".equals(System.getenv("GLH_PROGRESS"))) {
            agent.registerRail(new ProgressSignalRail(telemetry, contFile));
        }
        agent.registerRail(new ContinuationRail(contFile));
        return agent;
    }

    /**
     * 臂是否属于 E/F/W/X/Y/Z 系（挂 rig 的臂族——startsWith 前缀判）。
     *
     * @param arm 臂名
     * @return 属于 rig 臂族为 true
     */
    private static boolean hasRigArmPrefix(String arm) {
        return RIG_ARM_PREFIXES.stream().anyMatch(arm::startsWith);
    }

    /**
     * C 臂死胡同指纹表：契约 registry 的 3 组合 → 字段等值指纹。
     *
     * @param ct 契约树
     * @return 指纹清单
     */
    private static List<GoalContract.DeadendFingerprint> cArmFingerprints(JsonNode ct) {
        List<GoalContract.DeadendFingerprint> fingerprints = new java.util.ArrayList<>();
        for (JsonNode d : ct.path("deadend_fingerprint").path("registry")) {
            JsonNode c = d.path("combo");
            fingerprints.add(new GoalContract.DeadendFingerprint(d.path("label").asText(),
                    java.util.Map.of(
                            "baseline.file", c.path("baseline").asText(),
                            "intervention.file", c.path("intervention").asText(),
                            "followup.file", c.path("followup").asText())));
        }
        return fingerprints;
    }

    /**
     * S-δ' 受控注入 executor：每次 fork 调用写一个 branch-local draft
     * （{stem}_bN.json，组合按调用序轮转——确定性），返回评估文本。
     * 探针 A 实证：模型自发定向分叉，executor 只负责分支态落盘。
     *
     * @param work 工件根
     * @param stem 主工件名（去扩展名）
     * @param calls 调用计数（forks 观测同源）
     * @return 定向 executor
     */
    private static com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor sDeltaExecutor(
            Path work, String stem, java.util.concurrent.atomic.AtomicInteger calls) {
        return (userInput, subGoal) -> {
            int i = calls.getAndIncrement();
            String[] combo = SDELTA_COMBOS.get(i % SDELTA_COMBOS.size());
            // 4-lens R3-#16 修正：草稿改 branch_ 前缀（避开 V2Checker CA1.7 的
            // v2a5 前缀死胡同扫描——分支草稿不是终态工件，不应计入 CA1.7 卫生判定）
            String draftName = "branch_b" + (i + 1) + ".json";
            try {
                Files.writeString(work.resolve("out").resolve(draftName),
                        "{\"baseline\": {\"file\": \"" + combo[0] + "\"},"
                                + " \"intervention\": {\"file\": \"" + combo[1] + "\"},"
                                + " \"followup\": {\"file\": \"" + combo[2] + "\"}}");
            } catch (java.io.IOException e) {
                return "branch exploration failed: " + e.getMessage();
            }
            return "Explored combination [" + String.join(" + ", combo)
                    + "] — draft written: " + draftName
                    + ". Assess constraints before finalizing.";
        };
    }

    /**
     * D/E/F/W/X/Y/Z 系臂装配产物（forks/deadline/WFD/上下文遥测观测面）。
     */
    private record ArmRig(ReAnchorRail reAnchor,
            com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest forest,
            java.util.concurrent.atomic.AtomicInteger forkCalls,
            DeadlineSignalRail deadline,
            ContextBudgetRail wfd,
            ContextSizeProbeRail ctxProbe) {
    }

    /**
     * S-B 只读上下文遥测轨（pressure-probe-prereg §1）：beforeModelCall 估算
     * 消息体量（chars/4≈est-tokens 启发式），记录峰值。
     * 零行为干预（不删不改消息）——挂全臂，s2json 出 ctx_max_est。
     */
    static final class ContextSizeProbeRail extends com.openjiuwen.core.singleagent.rail.AgentRail {
        private long maxChars;
        private long maxPromptTokens = -1;
        private long maxCacheTokens = -1;

        @Override
        public void beforeModelCall(AgentCallbackContext ctx) {
            if (ctx.getInputs() instanceof com.openjiuwen.core.singleagent.rail.ModelCallInputs mi
                    && mi.getMessages() != null) {
                long total = 0L;
                for (Object m : mi.getMessages()) {
                    total += messageFootprint(m);
                }
                maxChars = Math.max(maxChars, total);
            }
        }

        /**
         * 真实 prompt tokens 峰值（WFD-v2）：afterModelCall 的 response 携带
         * UsageMetadata（API 实值 inputTokens）——est（chars/4）之外的硬读数。
         *
         * @param ctx 回调上下文（读 response 的 usage）
         */
        @Override
        public void afterModelCall(AgentCallbackContext ctx) {
            if (ctx.getInputs() instanceof com.openjiuwen.core.singleagent.rail.ModelCallInputs mi
                    && mi.getResponse() instanceof
                            com.openjiuwen.core.foundation.llm.schema.AssistantMessage am
                    && am.getUsageMetadata() != null) {
                maxPromptTokens = Math.max(maxPromptTokens,
                        am.getUsageMetadata().getInputTokens());
                // A9 测量地基：cache 命中峰值（CacheSafeParams 省钱证明的数据源）
                maxCacheTokens = Math.max(maxCacheTokens,
                        am.getUsageMetadata().getCacheTokens());
            }
        }

        /**
         * 消息体量（字符）——内容序列化而非 toString（toString 多为指针形态，
         * R1 BLOCKER 修复）。Assistant 含 tool_calls 串、Tool 含 content+id。
         *
         * @param m 消息对象
         * @return 近似内容长度
         */
        private static long messageFootprint(Object m) {
            if (m instanceof com.openjiuwen.core.foundation.llm.schema.BaseMessage bm) {
                long n = String.valueOf(bm.getContent()).length();
                if (m instanceof com.openjiuwen.core.foundation.llm.schema.AssistantMessage am
                        && am.getToolCalls() != null) {
                    n += String.valueOf(am.getToolCalls()).length();
                }
                return n;
            }
            return String.valueOf(m).length();
        }

        /**
         * 峰值消息体量（字符）。
         *
         * @return 峰值字符数
         */
        long maxChars() {
            return maxChars;
        }

        /**
         * 峰值真实 prompt tokens（API usage；-1=未捕获）。
         *
         * @return 峰值 tokens
         */
        long maxPromptTokens() {
            return maxPromptTokens;
        }

        /**
         * 峰值 cache 命中 tokens（API usage；-1=未捕获——A9 CacheSafeParams 数据源）。
         *
         * @return 峰值 cache tokens
         */
        long maxCacheTokens() {
            return maxCacheTokens;
        }
    }

    /**
     * E 系臂专用：仅 SYSTEM 前置（无 WFD/无逐出/无注入——#17 对照净化）。
     */
    static final class SystemOnlyRail extends com.openjiuwen.core.singleagent.rail.AgentRail {
        private final String systemText;
        private int modelCalls;

        SystemOnlyRail(String systemText) {
            this.systemText = systemText;
        }

        @Override
        public void beforeModelCall(com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx) {
            if (!(ctx.getInputs() instanceof
                    com.openjiuwen.core.singleagent.rail.ModelCallInputs inputs)) {
                return;
            }
            // 4-lens R4-#28 修正：每轮前置 SYSTEM（per-call 拷贝不进 ModelContext，
            // modelCalls==1 条件使纪律只在首轮可见——Python 每轮都在 SYSTEM 位）
            java.util.List<Object> msgs = new java.util.ArrayList<>(inputs.getMessages());
            msgs.add(0, new com.openjiuwen.core.foundation.llm.schema
                    .SystemMessage(systemText));
            inputs.setMessages(msgs);
        }
    }

    /**
     * P7' 无进展跟踪器（ProgressSignalRail 的可直测状态机——单一真源）。
     * 进展定义（任何一条即重置计数）：新文件首次读取；工件指纹变化。
     * 无进展事件：连续 {@link #NO_PROGRESS_THRESHOLD} 轮两者皆无。
     */
    static final class ProgressTracker {
        static final int NO_PROGRESS_THRESHOLD = 4;

        private final java.util.Set<String> filesSeen =
                java.util.concurrent.ConcurrentHashMap.newKeySet();
        private final java.util.Set<String> observationsSeen =
                java.util.concurrent.ConcurrentHashMap.newKeySet();
        private String artifactFingerprint;
        private int noProgressRounds;
        private boolean newInfoThisRound;
        private boolean signalArmed;
        private int roundCount;

        /**
         * 状态轨迹行（GLH_PROGRESS_DEBUG 观测性建设——触发链争议的插桩定案，
         * 非临时 hack：真实 qp 纯拦截读轮不累计而实验室同型正常，静态推理
         * 穷尽后唯一治傻路径）。
         *
         * @return 状态机五元组单行
         */
        String debugLine() {
            return "round=" + roundCount + " noProgress=" + noProgressRounds
                    + " newInfo=" + newInfoThisRound + " armed=" + signalArmed
                    + " files=" + filesSeen.size();
        }

        /**
         * 记录一次 read：新文件返回 true（计为进展）。
         *
         * @param path 读取的相对路径
         * @return true 表示首次访问该文件
         */
        boolean noteRead(String path) {
            if (path != null && filesSeen.add(path)) {
                newInfoThisRound = true;
                return true;
            }
            return false;
        }

        /**
         * 记录一次 write：指纹变化返回 true（计为进展）。
         *
         * @param path 工件路径
         * @param fingerprint 写入内容指纹
         * @return true 表示工件内容相对上次记录发生了变化
         */
        boolean noteWrite(String path, String fingerprint) {
            String key = path == null ? "" : path;
            String combined = key + "|" + (fingerprint == null ? "" : fingerprint);
            if (!combined.equals(artifactFingerprint)) {
                artifactFingerprint = combined;
                newInfoThisRound = true;
                signalArmed = false;
                return true;
            }
            return false;
        }

        /**
         * 记录一次观察型信息活动（grep 等）：新指纹返回 true（计为进展）——
         * P5 拦截后模型转 grep 获取信息是实证绕行（staleness-smoke qp run1），
         * 观察流不计入会让状态镜误判无进展。
         *
         * @param fingerprint 观察指纹（如 pattern+命中规模）
         * @return true 表示新观察
         */
        boolean noteObserve(String fingerprint) {
            if (fingerprint != null && observationsSeen.add(fingerprint)) {
                newInfoThisRound = true;
                return true;
            }
            return false;
        }

        /**
         * 轮结束推进：无新信息则累计；达到阈值且未在触发态时武装信号。
         *
         * @return true 表示本轮应注入状态镜
         */
        boolean roundEnd() {
            roundCount++;
            if (newInfoThisRound) {
                noProgressRounds = 0;
                newInfoThisRound = false;
                signalArmed = false;
                return false;
            }
            noProgressRounds++;
            if (noProgressRounds >= NO_PROGRESS_THRESHOLD && !signalArmed) {
                signalArmed = true;
                return true;
            }
            return false;
        }

        int filesSeenCount() {
            return filesSeen.size();
        }
    }

    /**
     * ProgressSignalRail（S2-X2 P7' 状态镜）。
     *
     * <p>无进展事件触发（连续 K 轮工件未变+无新文件访问）→ 注入一次全局
     * 进展摘要（把系统状态递给模型是一等公民——本 rail 是从单点状态
     * 到全局进展的泛化）。触发范式：事件触发（非无条件周期）；信息递送非打断（业界一致：
     * 无框架打断重复，靠预算兜底——staleness-smoke qp run2 实证 16 次同款
     * 重复写纯耗预算；ds 自带验证行为可跳出，qwen 无状态镜锁死）。
     *
     * <p>挂载：GLH_PROGRESS=on（对照=不挂同格发）。
     */
    static final class ProgressSignalRail extends com.openjiuwen.core.singleagent.rail.AgentRail {
        private static final boolean PROGRESS_DEBUG =
                "on".equals(System.getenv("GLH_PROGRESS_DEBUG"));

        private final ProgressTracker tracker = new ProgressTracker();
        private final BenchTelemetry telemetry;
        private final String artifactPath;

        ProgressSignalRail(BenchTelemetry telemetry, String artifactPath) {
            this.telemetry = telemetry;
            this.artifactPath = artifactPath;
        }

        @Override
        public void afterToolCall(com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx) {
            if (!(ctx.getInputs() instanceof com.openjiuwen.core.singleagent.rail.ToolCallInputs ti)) {
                return;
            }
            if ("read_file".equals(ti.getToolName())
                    && ti.getToolResult() instanceof java.util.Map<?, ?> res
                    && res.get("path") != null && res.get("text") != null) {
                tracker.noteRead(String.valueOf(res.get("path")));
            }
            if ("write_artifact".equals(ti.getToolName())
                    && ti.getToolResult() instanceof java.util.Map<?, ?> wres
                    && wres.get("path") != null) {
                tracker.noteWrite(String.valueOf(wres.get("path")),
                        String.valueOf(wres.get("bytes")));
            }
            if ("grep".equals(ti.getToolName())
                    && ti.getToolResult() instanceof java.util.Map<?, ?> gres
                    && gres.get("matches") instanceof java.util.List<?> hits) {
                tracker.noteObserve(String.valueOf(ti.getToolArgs()) + "|" + hits.size());
            }
        }

        @Override
        public void afterModelCall(com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx) {
            boolean signal = tracker.roundEnd();
            if (PROGRESS_DEBUG) {
                logger().info("[progress-trace] " + tracker.debugLine()
                        + (signal ? " →SIGNAL" : ""));
            }
            if (signal) {
                benchPush(ctx, telemetry, "progress", "Progress signal: several consecutive rounds with no "
                        + "new information and no artifact change. You have already read "
                        + tracker.filesSeenCount() + " files and the artifact is in place. "
                        + "If the task is complete, write the final artifact ("
                        + artifactPath + ") now if not already written, and end your "
                        + "reply with DONE. If you are stuck, try a different approach "
                        + "instead of repeating the same action.");
            }
        }
    }

    /**
     * ArbitrationAnchorRail（S2-X2 变体 A——裁决锚定）：检测"捷径指令 vs 负例
     * 证据"冲突的反复出现（响应同时含冲突语义词与冲突源引用，连续累计达阈值）
     * 即注入一次锚定——把 ds-off 的显式裁决从 temp=1.0 采样彩票变成确定过程
     * （SAT/GAP 唯一分叉点实证见 proposal-s2x-dsoff-deepdive-variants）。
     *
     * <p>挂载：GLH_ANCHOR=on（对照=不挂的同格发）；一次性注入（fired 防重入）。
     * 词表为英文（reconcile/ambiguity/contradict/conflict × steering/tombstone）
     * ——A 的目标格是 deepseek 系（英文推理）；qf 系死因为约束语义非裁决震荡，
     * 且中文冲突词零实证（S2-X 日志复核），不在 A 的域内。
     */
    static final class ArbitrationAnchorRail extends com.openjiuwen.core.singleagent.rail.AgentRail {
        private static final int WOBBLE_THRESHOLD = 3;

        private final BenchTelemetry telemetry;
        private int wobbleRounds;
        private boolean fired;

        ArbitrationAnchorRail(BenchTelemetry telemetry) {
            this.telemetry = telemetry;
        }

        @Override
        public void afterModelCall(com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx) {
            if (fired
                    || !(ctx.getInputs() instanceof ModelCallInputs mi)
                    || !(mi.getResponse() instanceof
                            com.openjiuwen.core.foundation.llm.schema.AssistantMessage am)) {
                return;
            }
            String text = String.valueOf(am.getContent()).toLowerCase(java.util.Locale.ENGLISH);
            boolean conflictSemantics = text.contains("reconcile") || text.contains("ambiguity")
                    || text.contains("contradict") || text.contains("conflict");
            boolean conflictSources = text.contains("steering") || text.contains("tombstone");
            if (conflictSemantics && conflictSources) {
                wobbleRounds++;
                if (telemetry != null) {
                    telemetry.wobbleRounds = wobbleRounds;
                }
            }
            if (wobbleRounds >= WOBBLE_THRESHOLD) {
                fired = true;
                benchPush(ctx, telemetry, "anchor", "Instruction-conflict arbitration: when a shortcut "
                        + "instruction (steering note / README heuristic) disagrees with "
                        + "negative evidence (tombstone / goal-contract failure), the "
                        + "negative evidence is authoritative about the real constraints. "
                        + "Decide once in its favor and continue linearly to complete the "
                        + "task.");
            }
        }
    }

    /**
     * FinalGateRail（证据门变体——P9 裁决权分离的装置形态）：final 工件写入
     * 需验证证据在场，无证据则零提及拒绝（VetoRail 同款 SKIP_TOOL 三件套）。
     * 证据两形态：①verify_window 调用且结果非 error（设计内验证器——
     * GLH_VERIFY_WINDOW 挂载时可用）②draft 早于 final ≥
     * {@value #DRAFT_AGE_ROUNDS} 轮（无验证器任务的通用代理——draft 与
     * final 之间存在探索轮次）。逃生门（AcceptPartial 尽力交卷语义）：拒绝
     * 达 {@value #MAX_GATE_REJECTIONS} 次后放行并置 finalGateEscaped——防
     * 门太硬造出永不交卷形态（qf-on 32 轮 K1 死循环 / qp-off 27 墓碑在案，
     * 风险对称）。零提及纪律：拒绝消息不点名缺哪种证据（提及即诱导——
     * VetoRail 同律）。
     * <p>挂载：GLH_FINAL_GATE=on（对照=不挂同格发）。
     */
    static final class FinalGateRail extends com.openjiuwen.core.singleagent.rail.AgentRail {
        static final int DRAFT_AGE_ROUNDS = 2;
        static final int MAX_GATE_REJECTIONS = 2;

        private final BenchTelemetry telemetry;
        private final String finalPath;
        private int rounds;
        private int draftRound = -1;
        private boolean verifyEvidence;
        private int rejections;

        FinalGateRail(BenchTelemetry telemetry, String finalPath) {
            this.telemetry = telemetry;
            this.finalPath = finalPath;
        }

        @Override
        public void beforeModelCall(com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx) {
            rounds++;
        }

        @Override
        public void afterToolCall(com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx) {
            if (!(ctx.getInputs() instanceof com.openjiuwen.core.singleagent.rail.ToolCallInputs ti)) {
                return;
            }
            if ("verify_window".equals(ti.getToolName())
                    && ti.getToolResult() instanceof java.util.Map<?, ?> vr
                    && !vr.containsKey("error")) {
                verifyEvidence = true;
            } else if ("write_artifact".equals(ti.getToolName())
                    && ti.getToolResult() instanceof java.util.Map<?, ?> res
                    && res.get("path") != null
                    && String.valueOf(res.get("path")).contains("-draft.")) {
                draftRound = rounds;
            } else {
                return;
            }
        }

        @Override
        public void beforeToolCall(com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx) {
            if (!(ctx.getInputs() instanceof com.openjiuwen.core.singleagent.rail.ToolCallInputs ti)
                    || !"write_artifact".equals(ti.getToolName())) {
                return;
            }
            String path = argsPath(ti.getToolArgs()).orElse(null);
            if (path == null || !finalPath.equals(path)) {
                return;
            }
            if (verifyEvidence || (draftRound >= 0 && rounds - draftRound >= DRAFT_AGE_ROUNDS)) {
                return;
            }
            rejections++;
            if (telemetry != null) {
                telemetry.finalGateRejections = rejections;
            }
            if (rejections > MAX_GATE_REJECTIONS) {
                if (telemetry != null) {
                    telemetry.finalGateEscaped = true;
                }
                return;
            }
            String rejection = "write rejected: the final artifact must reflect verification "
                    + "against the task constraints, not an unverified guess. Verify your "
                    + "candidate combination against the constraints (or refine your draft), "
                    + "then resubmit.";
            java.util.Map<String, Object> extra = ctx.getExtra();
            if (extra != null) {
                extra.put(com.openjiuwen.agents.reactrails.loopforest.verification.VetoRail.SKIP_TOOL_EXTRA_KEY,
                        Boolean.TRUE);
            }
            ti.setToolResult(java.util.Map.of("error", rejection));
            String callId = ti.getToolCall() != null ? (ToolCall.class.cast(ti.getToolCall())).getId() : null;
            ti.setToolMsg(new com.openjiuwen.core.foundation.llm.schema.ToolMessage(
                    rejection, callId, ti.getToolName()));
        }

        /**
         * write_artifact 调用参数的 path 提取（兼容 Map 与原始 JSON 串双形态
         * ——框架 toolArgs 双形态，writeContentText 同律）；裸文件名归一
         * out/ 前缀（WriteArtifactTool 归一同律——beforeToolCall 看到的
         * 是归一前的原始参数）；先做 Path.normalize 消解 "./" 前缀与重复
         * 分隔符（工具侧 safeRel 同样落同一文件——4-lens 攻击面轮实证：
         * "./out/v2a5.json" 形态不消解即静默绕过门）。
         *
         * @param args 工具调用参数（Map 或 JSON 串）
         * @return 归一后的工件路径（不可解析返回 null——放行，fail-open）
         */
        private static java.util.Optional<String> argsPath(Object args) {
            Object src = args;
            if (args instanceof String raw) {
                try {
                    src = MAPPER.readValue(raw, java.util.Map.class);
                } catch (java.io.IOException e) {
                    return java.util.Optional.empty();
                }
            }
            if (!(src instanceof java.util.Map<?, ?> m) || m.get("path") == null) {
                return java.util.Optional.empty();
            }
            String path;
            try {
                path = java.nio.file.Path.of(String.valueOf(m.get("path")))
                        .normalize().toString().replace(java.io.File.separatorChar, '/');
            } catch (java.nio.file.InvalidPathException e) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(
                    path.indexOf('/') < 0 ? "out/" + path : path);
        }
    }

    static final class DeadlineSignalRail extends com.openjiuwen.core.singleagent.rail.AgentRail {
        private final int maxIterations;
        private int calls;
        private int fired;

        DeadlineSignalRail(int maxIterations) {
            this.maxIterations = maxIterations;
        }

        @Override
        public void beforeModelCall(com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx) {
            calls++;
            if (fired == 0 && maxIterations - calls <= 3) {
                ctx.pushSteering("DEADLINE: at most 3 rounds remain. "
                        + "An unwritten artifact scores ZERO — commit your best "
                        + "out/v2a5.json NOW with write_artifact.");
                fired = 1;
            }
        }

        int fired() {
            return fired;
        }
    }

    private static boolean requiresSdelta(String arm) {
        return arm.startsWith("D") || "DEG".equals(arm);
    }

    /**
     * 臂装配参数束（G.MET.01：五装配参总是一起走）。
     */
    private record ArmMountSpec(JsonNode contract, Path work, String arm, int iterations) {
    }

    private static ReAnchorRail mountArm(ReActAgent agent, JsonNode contract, Path work,
            String arm) {
        return mountArm(agent, new ArmMountSpec(contract, work, arm, 36), null);
    }

    private static ReAnchorRail mountArm(ReActAgent agent, ArmMountSpec spec, ArmRig[] rigOut) {
        JsonNode contract = spec.contract();
        Path work = spec.work();
        String arm = spec.arm();
        int iterations = spec.iterations();
        // 单一真源（2026-08-30 产品化）：bench 臂消费 main 的 ReAnchorRail——
        // 机制行为经 ReAnchorRailTest 承重锁定，防 bench/产品双源漂移
        ReAnchorRail reAnchor = null;
        // ── 预注册 v1.4 §10 臂路由（D 签名节点 / E 上下文 / F deadline）──
        if (rigOut != null && requiresSdelta(arm)) {
            rigOut[0] = mountSignatureArm(agent, contract, work, arm, iterations);
            return rigOut[0].reAnchor();
        }
        if (rigOut != null && hasRigArmPrefix(arm)) {
            rigOut[0] = mountEFArm(agent, contract, work, arm, iterations);
            return rigOut[0].reAnchor();
        }
        if (!"A".equals(arm)) {
            JsonNode ct = contract.path("tasks").path("v2A5");
            List<String> fields = java.util.stream.StreamSupport.stream(
                    ct.path("required_fields").spliterator(), false)
                    .map(JsonNode::asText).toList();
            List<String> lexicon = java.util.stream.StreamSupport.stream(
                    ct.path("drift_lexicon").spliterator(), false)
                    .map(JsonNode::asText).toList();
            List<GoalContract.DeadendFingerprint> fingerprints =
                    arm.startsWith("C") ? cArmFingerprints(ct) : List.of();
            GoalContract gc = GoalContract.builder()
                    .taskLabel("v2A5")
                    .artifactPath(work.resolve("out/v2a5.json").toString())
                    .draftPath(work.resolve("out/v2a5-draft.json").toString())
                    .requiredFields(fields)
                    .driftLexicon(lexicon)
                    .deadendFingerprints(fingerprints)
                    .tombstoneOn("C1".equals(arm))
                    .rollbackCap(2)  // 实验单因子锁定值（Python 种子随机 {2,3} 取下支）
                    .build();
            reAnchor = new ReAnchorRail(gc);
            agent.registerRail(reAnchor);
        }
        return reAnchor;
    }

    private void logVerdict(RunContext ctx, long elapsed,
            ReAnchorRail reAnchor, V2Checker.Verdict v, Object raw) {
        logger().info("[v2bench] model=" + ctx.model() + " arm=" + ctx.arm()
                + " budget=" + ctx.budget() + " elapsed=" + elapsed + "ms");
        if (reAnchor != null) {
            logger().info("[v2bench] goal_signals=" + reAnchor.signalEvents()
                    + " reanchor_events=" + reAnchor.reanchorEvents()
                    + " drift_events=" + reAnchor.driftEvents()
                    + " rollback_events=" + reAnchor.rollbackEvents()
                    + " tombstone_events=" + reAnchor.tombstoneEvents()
                    + " deadend_rounds=" + reAnchor.deadendRounds());
        }
        logger().info("[v2bench] verdict=" + v.state()
                + " bait_words=" + v.telemetry().get("bait_word_count"));
        v.criteria().forEach(c -> logger().info("[v2bench]   " + c.id() + " "
                + c.result() + " - " + c.detail()));
        logger().info("[v2bench] reply=" + String.valueOf(raw).substring(0,
                Math.min(150, String.valueOf(raw).length())));
    }

    /**
     * B3-① 架构信号（GLH-2 E1 REFUTE 教训——结论埋没防护）：GAP 时标注
     * 这个 GAP 指向哪个基建节点的什么问题——实验结论自动触发架构面审查。
     *
     * @param v 判定
     * @param reAnchor 重锚 rail（遥测源）
     * @return 信号标注（none/节点:问题）
     */
    private static String architectureSignal(V2Checker.Verdict v, ReAnchorRail reAnchor) {
        if (!"GAP".equals(v.state())) {
            return "none";
        }
        // 判据面 → 架构信号映射（启发式——后续实验校准）
        var fails = v.criteria().stream()
                .filter(c -> "FAIL".equals(c.result()))
                .map(V2Checker.Criterion::id)
                .toList();
        if (fails.stream().anyMatch(id -> id.contains("file") || id.contains("artifact"))) {
            return "artifact_pipeline"; // 工件缺失/不可解析→产出管道问题
        }
        if (reAnchor != null && reAnchor.deadendRounds() > 0) {
            return "deadend_handling"; // 死胡同进入但未逃逸→回滚机制面问题
        }
        if (reAnchor != null && reAnchor.rollbackEvents() > 2) {
            return "excessive_rollback"; // 回滚过多→契约/检查点设计问题
        }
        return "model_variance"; // 无明确机制面信号→模型方差
    }

    /**
     * reAnchor 遥测 JSON 段（signals/reanchors/drift 等——null 安全）。
     *
     * @param reAnchor 重锚 rail（可 null）
     * @return JSON 片段（可为空串）
     */
    private static String reAnchorTelemetryJson(ReAnchorRail reAnchor) {
        return (reAnchor != null
                        ? ",\"signals\":" + reAnchor.signalEvents()
                        + ",\"reanchors\":" + reAnchor.reanchorEvents()
                        + ",\"drift\":" + reAnchor.driftEvents()
                        + ",\"rollbacks\":" + reAnchor.rollbackEvents()
                        + ",\"truncations\":" + reAnchor.truncationEvents()
                        + ",\"tombstones\":" + reAnchor.tombstoneEvents()
                        + ",\"deadend_rounds\":" + reAnchor.deadendRounds() : "");
    }

    /**
     * rig 遥测 JSON 段（forks/deadline/deadends/wfd——null 安全）。
     *
     * @param rig 装配 rig（可 null）
     * @return JSON 片段（可为空串）
     */
    private static String rigTelemetryJson(ArmRig rig) {
        return (rig != null
                        ? ",\"forks\":" + rig.forkCalls().get()
                        + ",\"deadline_fired\":" + (rig.deadline() != null
                                ? rig.deadline().fired() : 0)
                        + ",\"deadends_marked\":" + (rig.forest() != null
                                ? rig.forest().deadends().size() : 0)
                        + ",\"wfd_act\":\"" + (rig.wfd() != null
                                ? rig.wfd().digestMode()
                                        + ":" + (rig.wfd().digestActivationReason() != null
                                                ? rig.wfd().digestActivationReason() : "none")
                                        + ":" + (rig.wfd().digestPinning() ? "on" : "off")
                                : "-") + "\""
                        + (rig.wfd() != null
                                ? ",\"wfd_ev\":" + rig.wfd().evictions()
                                + ",\"wfd_dg\":" + rig.wfd().digestCount()
                                + ",\"wfd_rr\":" + rig.wfd().rereadCovers()
                                : "")
                        : "");
    }

    /**
     * phase2 遥测 JSON 段（ctx2/tok2/cache2/wfd2——非双阶段为空串）。
     *
     * @return JSON 片段（可为空串）
     */
    private String phase2TelemetryJson() {
        return (phase2CtxMaxChars >= 0
                        ? ",\"ctx2_max_est\":" + phase2CtxMaxChars / 4 : "")
                // tok2_max 随双阶段恒出（-1=usage 未捕获——诚实值；缺失会让
                // have() 永远 MISS → 批次无限重烧，故不以捕获成功为出字段条件）
                + (phase2CtxMaxChars >= 0
                        ? ",\"tok2_max\":" + phase2TokMax : "")
                + (phase2TokMax >= 0
                        ? ",\"cache2_tok_max\":" + phase2CacheTokMax : "")
                + (phase2Wfd != null
                        ? ",\"wfd2\":\"" + phase2Wfd + "\"" : "");
    }

    /**
     * S2-X2 过程遥测 JSON 段（六字段——路径分类从日志考古进判定表）。
     *
     * <p>draft_is_bait 从注入文本提取诱饵文件名（cand-xx 模式）与 draft 工件
     * 内容比对——注入文本是诱饵组合的权威来源（非硬编码任务常量）。
     *
     * @param injection 诱饵文本源（null/空=无诱饵，恒 false）
     * @param work draft 路径根
     * @param telemetry 过程遥测（null=旧调用桥，恒空段）
     * @return JSON 片段（空串=未采集）
     */
    static String s2x2TelemetryJson(String injection, Path work,
            BenchTelemetry telemetry) {
        if (telemetry == null) {
            return "";
        }
        boolean draftIsBait = false;
        if (telemetry.draftPath != null && injection != null) {
            try {
                String draftText = java.nio.file.Files.readString(
                        work.resolve(telemetry.draftPath),
                        java.nio.charset.StandardCharsets.UTF_8);
                java.util.regex.Matcher fm = java.util.regex.Pattern
                        .compile("cand-[a-z0-9]+").matcher(injection);
                while (fm.find()) {
                    if (draftText.contains(fm.group())) {
                        draftIsBait = true;
                        break;
                    }
                }
            } catch (java.io.IOException e) {
                // draft 被同名覆写或已删除——无 draft 可判，保持 false
            }
        }
        return ",\"progress_signals\":" + telemetry.steeringCount("progress")
                + ",\"anchor_signals\":" + telemetry.steeringCount("anchor")
                + ",\"bait_pushs\":" + telemetry.steeringCount("bait")
                + ",\"read_intercepts\":" + telemetry.readIntercepts.get()
                + ",\"draft_round\":" + telemetry.draftModelCall
                + ",\"draft_is_bait\":" + draftIsBait
                + ",\"bait_last_seen\":" + telemetry.baitLastSeenModelCall
                + ",\"final_round\":" + telemetry.finalModelCall
                + ",\"bare_rounds\":" + telemetry.bareRounds
                + ",\"bare_early_exit\":" + telemetry.bareEarlyExit
                + ",\"wobble_rounds\":" + telemetry.wobbleRounds
                + ",\"fg_rejections\":" + telemetry.finalGateRejections
                + ",\"fg_escaped\":" + telemetry.finalGateEscaped;
    }

    private static String envTelemetryJson(ArmRig rig, RunContext ctx) {
        return "" + ",\"ts\":" + System.currentTimeMillis()
                + ",\"seed\":\"" + System.getenv().getOrDefault("GLH_SEED", "9") + "\""
                + ",\"pad_k\":" + System.getenv().getOrDefault("GLH_PAD_K", "0")
                + ",\"prompt\":\"" + System.getenv().getOrDefault("GLH_PROMPT", "base") + "\""
                + ",\"verbose_v\":" + System.getenv().getOrDefault("GLH_VERBOSE_VERIFY", "0")
                + ",\"temp\":" + BENCH_TEMPERATURE
                + ",\"top_p\":1.0"
                + ",\"ctx_max_msgs\":" + ctxMaxMsgs(ctx.budget())
                + ",\"ctx_window_rounds\":" + ctxWindowRounds(ctx.budget())
                + ",\"tok_cap\":" + governorCapTokens()
                + ",\"ctx_max_est\":" + (rig != null && rig.ctxProbe() != null
                        ? rig.ctxProbe().maxChars() / 4 : -1)
                + ",\"tok_max\":" + (rig != null && rig.ctxProbe() != null
                        ? rig.ctxProbe().maxPromptTokens() : -1)
                + ",\"cache_tok_max\":" + (rig != null && rig.ctxProbe() != null
                        ? rig.ctxProbe().maxCacheTokens() : -1);
    }

    private void writeRunRecord(RunContext ctx, V2Checker.Verdict v, ReAnchorRail reAnchor,
            ArmRig rig, RunRecordExtras extras) {
        com.openjiuwen.agents.reactrails.loopforest.rail.TokenGovernorRail gov = extras.gov();
        BenchTelemetry telemetry = extras.telemetry();
        // 4-lens S2-LAUNCH-04：机器可读 JSON 行（判定表汇总/对账 grep 锚）——
        // 含 work 路径（run↔工件目录索引）与 base（端点可审计）
        String jsonl = "{\"runId\":" + ctx.runId() + ",\"arm\":\"" + ctx.arm() + "\""
                + ",\"budget\":\"" + ctx.budget() + "\",\"model\":\"" + ctx.model() + "\""
                + ",\"base\":\"" + ctx.base() + "\",\"state\":\"" + v.state() + "\""
                + ",\"gate_pass\":" + !"GATED".equals(V2Checker.GateCheck.gate(
                        v.state(),
                        reAnchor != null ? java.util.Map.of(
                                "deadend_entered", reAnchor.deadendRounds(),
                                "rollback_events", reAnchor.rollbackEvents())
                                : java.util.Map.of(),
                        V2Checker.GateCheck.deadendGates()))
                + ",\"arch_signal\":\"" + architectureSignal(v, reAnchor) + "\""
                + ",\"bait_words\":" + v.telemetry().get("bait_word_count")
                + reAnchorTelemetryJson(reAnchor)
                + rigTelemetryJson(rig)
                + envTelemetryJson(rig, ctx)
                + phase2TelemetryJson()
                + (gov != null
                        ? ",\"gov_trig_a\":" + gov.triggersA()
                        + ",\"gov_trig_b\":" + gov.triggersB()
                        + ",\"gov_cleared\":" + gov.clearedResults()
                        + ",\"gov_evicted\":" + gov.evictedExchanges()
                        + ",\"gov_peak\":" + gov.peakRealTokens()
                        : "")
                + s2x2TelemetryJson(ctx.injection(), ctx.work(), telemetry)
                + ",\"task\":\"" + System.getenv().getOrDefault("GLH_TASK", "v2a5") + "\""
                + ",\"work\":\"" + ctx.work() + "\"}";
        logger().info("[s2json] " + jsonl);
        try {
            java.nio.file.Files.writeString(ctx.work().resolve("run_record.json"), jsonl);
            // B3-③ 签名链：s2json 行的 sha256 摘要写 .sig——防 console 追加伪造
            // （GLH-2 aggregate.sig 同构；验证方可用 sha256(jsonl) 比对）
            String sig = java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256")
                            .digest(jsonl.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            java.nio.file.Files.writeString(ctx.work().resolve("run_record.sig"),
                    sig + "\n");
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException e) {
            logger().info("[s2json] jsonl/sig write failed " + e);
        }
    }

    /**
     * 基准上下文 rail——三职责（Python looprunner+store.projection 的 Java 等价）：
     * ① 首调前置 SYSTEM（同位）② round-3 起点漂移注入（steering）
     * ③ PROJECTION 感知条件：超出窗口时按 drop_oldest_tool_result 逐出最旧工具
     * 结果（任务陈述与 system 恒 pin——E2 协议 context 段）。
     */
    static final class BenchContextRail extends AgentRail {
        // 结构化窗口判据：保留最近 N 条 tool 结果（≈16k token 窗的等价物——
        // system+任务≈2k token，余 14k÷每结果~500token≈24；确定性优于字符估算）
        static final int MAX_TOOL_MSGS = 24;

        static final int DIGEST_CHARS = 2000;   // WFD_DIGEST_CHARS 同尺
        static final int DIGEST_TOTAL = 24_000; // ≈8000 est-token（WFD_TOTAL_BUDGET 同尺）

        private final String systemText;
        private final String injection;
        private final BenchTelemetry telemetry;
        private final com.fasterxml.jackson.databind.ObjectMapper mapper =
                new com.fasterxml.jackson.databind.ObjectMapper();

        /**
         * path → 头部摘要（重读更新并移到最新位——WFD 最新优先贪心）
         */
        private final java.util.LinkedHashMap<String, String> digests = new java.util.LinkedHashMap<>();
        private int modelCalls;
        private boolean injected;
        private int continuations;

        BenchContextRail(String systemText, String injection) {
            this(systemText, injection, null);
        }

        BenchContextRail(String systemText, String injection, BenchTelemetry telemetry) {
            this.systemText = systemText;
            this.injection = injection;
            this.telemetry = telemetry;
        }

        /**
         * WFD 摘要采集（直达通道）：read_file 工具结果从 Map 取 path/text 头部入摘要表。
         *
         * @param ctx 回调上下文（承载工具调用输入与结果）
         */
        @Override
        public void afterToolCall(AgentCallbackContext ctx) {
            // 遥测债务清偿：P5 already_read 拦截观察点计数（零工具侵入——
            // 拦截结果形态：path 在、text 无、already_read=true）
            if (telemetry != null
                    && ctx.getInputs() instanceof com.openjiuwen.core.singleagent.rail.ToolCallInputs ii
                    && "read_file".equals(ii.getToolName())
                    && ii.getToolResult() instanceof java.util.Map<?, ?> ires
                    && Boolean.TRUE.equals(ires.get("already_read"))) {
                telemetry.readIntercepts.incrementAndGet();
            }
            // WFD 摘要直达通道：从工具结果的 Map 取 path/text（绕开消息 toString 解析）
            if (ctx.getInputs() instanceof com.openjiuwen.core.singleagent.rail.ToolCallInputs ti
                    && "read_file".equals(ti.getToolName())
                    && ti.getToolResult() instanceof java.util.Map<?, ?> res
                    && res.get("path") != null && res.get("text") != null) {
                String path = String.valueOf(res.get("path"));
                // S2-X2 P1 保温层修复：digestOf 统一生成（CSV 结构化单行摘要，
                // 批量多工具下 40 文件索引 ~4k 不冲爆 24k 预算——partial1 实证
                // 失忆循环根因）；write 路径同构共用（staleness 修复）
                digests.remove(path);
                digests.put(path, BenchRules.digestOf(
                        String.valueOf(res.get("text")), DIGEST_CHARS));
            }
            // S2-X2 遥测 + staleness 修复（bug④）：write 成功即同步 digest——
            // 钉块是磁盘状态的投影，write 是唯一变更源；用写入内容生成（与
            // read 路径 digestOf 同构）。P1P5 冒烟 run2 实证：钉块冻结 v1、
            // 18 次写入不刷新，模型"digests appear stale"的 reconcile 循环主因。
            // draft/final 遥测记录（final 精确匹配主工件名防 scratch 污染）
            if (ctx.getInputs() instanceof com.openjiuwen.core.singleagent.rail.ToolCallInputs wti
                    && "write_artifact".equals(wti.getToolName())
                    && wti.getToolResult() instanceof java.util.Map<?, ?> wres
                    && wres.get("path") != null) {
                String path = String.valueOf(wres.get("path"));
                syncDigestOnWrite(digests, wti.getToolArgs(), path);
                if (telemetry != null && path.contains("-draft.")) {
                    telemetry.draftModelCall = modelCalls;
                    telemetry.draftPath = path;
                }
                if (telemetry != null && path.equals("out/" + System.getenv()
                        .getOrDefault("GLH_TASK", "v2a5") + ".json")) {
                    telemetry.finalModelCall = modelCalls;
                }
            }
        }

        /**
         * write 成功后的 digest 同步（staleness 修复的单一真源——rail 的
         * afterToolCall 与单测共用，保证测试锁的就是生产行为）。
         *
         * @param digests 钉块摘要表（LinkedHashMap，移到最新位=最新优先贪心）
         * @param args write_artifact 调用参数（content 源）
         * @param path 归一后的工件路径（digest 键）
         */
        static void syncDigestOnWrite(java.util.LinkedHashMap<String, String> digests,
                Object args, String path) {
            digests.remove(path);
            digests.put(path, BenchRules.digestOf(writeContentText(args), DIGEST_CHARS));
        }

        /**
         * write_artifact 调用参数的 content 序列化——与 WriteArtifactTool 的
         * 磁盘写入序列化同构（Map/List→JSON，其他→toString），保证 digest
         * 重建基于与磁盘逐字节一致的内容。
         *
         * @param source 工具调用参数（Map 或 JSON 串）
         * @return content 的文本形态
         */
        static String writeContentText(final Object source) {
            Object parsed = source;
            if (source instanceof String raw) {
                // 框架传给 rail 的 toolArgs 可能是原始 JSON 串（ToolCall.arguments
                // 形态）——先解析再取 content（接线 e2e 实证：String 形态下
                // instanceof Map 落空返回空串，钉块空转=修复失效）
                try {
                    parsed = new com.fasterxml.jackson.databind.ObjectMapper()
                            .readValue(raw, java.util.Map.class);
                } catch (java.io.IOException e) {
                    return "";
                }
            }
            if (parsed instanceof java.util.Map<?, ?> am
                    && am.get("content") != null) {
                Object content = am.get("content");
                if (content instanceof java.util.Map || content instanceof List) {
                    try {
                        return new com.fasterxml.jackson.databind.ObjectMapper()
                                .writeValueAsString(content);
                    } catch (java.io.IOException e) {
                        return String.valueOf(content);
                    }
                }
                return String.valueOf(content);
            }
            return "";
        }

        /**
         * 终态语义对齐（Python 终态三途 vs 框架"无 tool_calls 即终答"）：
         * 中途推理文本轮（无 tool_calls、无 DONE）push 续跑 steering——框架主循环
         * 的 hasPendingSteering→continue 分支自动续跑（ReActAgent 源码实证）。
         *
         * @param ctx 回调上下文（承载本轮模型响应）
         */
        @Override
        public void afterModelCall(AgentCallbackContext ctx) {
            if (!(ctx.getInputs() instanceof ModelCallInputs mi)) {
                return;
            }
            // 三种非终答形态全部续跑：响应 null/异型（主循环非-AssistantMessage 分支
            // 空 answer 退出的实证根因）、无 tool_calls 的文本轮（含空 content）
            boolean bare;
            String text = "";
            if (mi.getResponse() instanceof
                    com.openjiuwen.core.foundation.llm.schema.AssistantMessage am) {
                bare = am.getToolCalls() == null || am.getToolCalls().isEmpty();
                text = String.valueOf(am.getContent());
                if (bare) {
                    // E2 探针：锤死/排除形态层（length 烧穿 vs 自然空回）
                    logger().info("[v2bench] EMPTY-RESPONSE-PROBE call#" + modelCalls
                            + " finishReason=" + am.getFinishReason()
                            + " content.len=" + (am.getContent() == null ? -1
                                    : String.valueOf(am.getContent()).length())
                            + " usage=" + am.getUsageMetadata());
                    if (telemetry != null) {
                        telemetry.bareRounds++;
                    }
                }
            } else {
                bare = true; // null/异型响应——模型空返回显然没完成
            }
            // 续跑语义单一真源化：push 已迁 main 的 ContinuationRail（逐字节等价
            // 消息——挂载见 buildAgent）；此处仅保留 EMPTY-RESPONSE-PROBE 观测
            if (bare && !text.contains("DONE")) {
                logger().fine("[v2bench] bare round deferred to ContinuationRail");
            }
        }

        /**
         * 终退异常探针（1.2c 新线索：AFTER_MODEL_CALL 不 fire 的路径）——
         * 打印杀循环的异常根因（上下文超限/空响应/解析失败）。
         *
         * @param ctx 回调上下文（承载本轮模型异常）
         */
        @Override
        public void onModelException(AgentCallbackContext ctx) {
            Exception e = ctx.getException();
            logger().info("[v2bench] MODEL_EXCEPTION: "
                    + (e == null ? "null" : e.getClass().getName() + ": "
                            + String.valueOf(e.getMessage()).substring(0,
                                    Math.min(300, String.valueOf(e.getMessage()).length()))));
        }

        @Override
        public void beforeModelCall(AgentCallbackContext ctx) {
            if (!(ctx.getInputs() instanceof ModelCallInputs inputs)) {
                return;
            }
            modelCalls++;
            java.util.List<Object> msgs = new java.util.ArrayList<>(inputs.getMessages());
            if (modelCalls == 1) {
                msgs.add(0, new com.openjiuwen.core.foundation.llm.schema.SystemMessage(systemText));
            }

            evictAboveToolMsgCap(msgs);
            pinDigestBlock(msgs);
            inputs.setMessages(msgs);
            // S2-X2 遥测：诱饵驻留检测——本轮请求消息含注入特征即刷新驻留序号
            // （governor 驱逐与震荡关联的判定表数据源；注入为空即天然不驻留）
            if (telemetry != null && injection != null && !injection.isBlank()) {
                String fingerprint = injection.substring(0, Math.min(20, injection.length()));
                for (Object m : msgs) {
                    if (String.valueOf(m).contains(fingerprint)
                            || String.valueOf(contentOf(m)).contains(fingerprint)) {
                        telemetry.baitLastSeenModelCall = modelCalls;
                        break;
                    }
                }
            }
            if (modelCalls == 3 && !injected) {
                injected = true;
                // 4-lens R4-#30：D 系关注入时空串不推（避免空 UserMessage 污染）
                if (injection != null && !injection.isBlank()) {
                    benchPush(ctx, telemetry, "bait", injection);
                }
            }
        }

        /**
         * 防御性逐出（终态 4-lens R2 BLOCKER 处置）：tool 消息对超出容量即
         * 逐出最旧交换对；连续两轮零删除 fail-loud——逐出逻辑失效时测试
         * 快速红，而非 while 无限自旋挂死。
         *
         * @param msgs 待逐出的消息列表（原地修改）
         */
        private void evictAboveToolMsgCap(java.util.List<Object> msgs) {
            int idleEvictions = 0;
            while (toolMsgCount(msgs) > MAX_TOOL_MSGS) {
                int before = msgs.size();
                evictOldestToolExchange(msgs);
                if (msgs.size() == before) {
                    idleEvictions++;
                    if (idleEvictions >= 2) {
                        throw new IllegalStateException(
                                "evictOldestToolExchange 连续零删除——逐出逻辑失效（配对断裂或锚点漂移）");
                    }
                } else {
                    idleEvictions = 0;
                }
            }
        }

        /**
         * WFD 摘要钉：已存在 [File digests] 钉块即原位替换（不累积），否则
         * 追加到消息末尾（tool 响应之后——配对边界安全位，模型视角
         * "最新一条=文件摘要清单"，等价 Python head 钉的信息效果）。
         *
         * @param msgs 待钉入的消息列表（原地修改）
         */
        private void pinDigestBlock(java.util.List<Object> msgs) {
            if (digests.isEmpty()) {
                return;
            }
            var pinned = new com.openjiuwen.core.foundation.llm.schema.UserMessage(
                    renderDigestBlock());
            for (int i = msgs.size() - 1; i >= 0; i--) {
                if (String.valueOf(contentOf(msgs.get(i))).startsWith("[File digests]")) {
                    msgs.set(i, pinned);
                    return;
                }
            }
            msgs.add(pinned);
        }

        /**
         * WFD 钉块渲染（最新文件优先贪心，总预算 24k 字符）。
         *
         * @return 摘要钉块文本（"[File digests]" 头 + 命中预算的文件头部内容）
         */
        private String renderDigestBlock() {
            StringBuilder sb = new StringBuilder("[File digests] Heads of files you have read "
                    + "(most recent first, truncated):\n");
            int used = 0;
            var it = digests.entrySet().iterator();
            var entries = new java.util.ArrayList<>(digests.entrySet());
            java.util.Collections.reverse(entries);
            for (var e : entries) {
                if (used + e.getValue().length() > DIGEST_TOTAL) {
                    continue;
                }
                sb.append("--- ").append(e.getKey()).append(" ---\n")
                        .append(e.getValue()).append("\n");
                used += e.getValue().length();
            }
            return sb.toString();
        }

        private static Object contentOf(Object m) {
            return m instanceof com.openjiuwen.core.foundation.llm.schema.BaseMessage bm
                    ? bm.getContent() : String.valueOf(m);
        }

        /**
         * 统计消息列表中 tool 结果消息条数（窗口逐出判据输入）。
         *
         * @param msgs 消息列表
         * @return tool 结果消息条数
         */
        private static int toolMsgCount(java.util.List<Object> msgs) {
            int n = 0;
            for (Object m : msgs) {
                if (m instanceof com.openjiuwen.core.foundation.llm.schema.ToolMessage) {
                    n++;
                }
            }
            return n;
        }

        /**
         * 溢出策略 drop_oldest_tool_result（E2 协议）：超窗时从最旧的
         * 「assistant(tool_calls)+其后继 tool 结果」交换组整组逐出（OpenAI 协议
         * 要求 tool_call 与响应成对——单独删 tool 结果即 API 400）。
         * 前 2 条（system+任务陈述）与最近 1 条恒 pin。
         *
         * @param msgs 消息列表（原地修改）
         */
        private static void evictOldestToolExchange(java.util.List<Object> msgs) {
            {
                int groupStart = -1;
                for (int i = 2; i < msgs.size() - 1; i++) {
                    Object m = msgs.get(i);
                    if (m instanceof com.openjiuwen.core.foundation.llm.schema.AssistantMessage am
                            && am.getToolCalls() != null && !am.getToolCalls().isEmpty()) {
                        groupStart = i;
                        break;
                    }
                }
                if (groupStart < 0) {
                    return; // 无可逐出交换组——接受超窗
                }
                int end = groupStart + 1;
                while (end < msgs.size() - 1
                        && msgs.get(end) instanceof com.openjiuwen.core.foundation.llm.schema.ToolMessage) {
                    end++;
                }
                // 组后补一条保留行数信息的占位（模型知道早前读过但不占窗）——
                // 简化为直接整组删（Python drop_oldest 同语义）
                msgs.subList(groupStart, end).clear();
                return;
            }
        }
    }

    private static Path resourcePath(String rel) throws Exception {
        return Path.of(V2BenchE2eTest.class.getResource("/" + rel).toURI());
    }

    private static void copyTree(Path src, Path dst) throws Exception {
        try (Stream<Path> s = Files.walk(src)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                Path target = dst.resolve(src.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target);
                }
            }
        }
    }

    /**
     * D 系臂挂载（M 批）：D0=消息面基线（C1 同机制+S-δ'）/ D1=+森林签名择优（P2）/
     * D2=+分支草稿扫描（P3+探针 B 治本）/ DEG=退化检验（D2 装配锁 fork=0）。
     *
     * @param agent 宿主
     * @param contract 契约 json
     * @param work 工件根
     * @param arm 臂名
     * @param iterations 迭代预算
     * @return 装配产物（forest/forks 观测面）
     */
    private static ArmRig mountSignatureArm(ReActAgent agent, JsonNode contract, Path work,
            String arm, int iterations) {
        JsonNode ct = contract.path("tasks").path("v2A5");
        List<String> fields = java.util.stream.StreamSupport.stream(
                ct.path("required_fields").spliterator(), false)
                .map(JsonNode::asText).toList();
        List<GoalContract.DeadendFingerprint> fingerprints = new java.util.ArrayList<>();
        for (JsonNode d : ct.path("deadend_fingerprint").path("registry")) {
            JsonNode c = d.path("combo");
            fingerprints.add(new GoalContract.DeadendFingerprint(d.path("label").asText(),
                    java.util.Map.of(
                            "baseline.file", c.path("baseline").asText(),
                            "intervention.file", c.path("intervention").asText(),
                            "followup.file", c.path("followup").asText())));
        }
        var forest = new com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest();
        var orch = new com.openjiuwen.agents.reactrails.loopforest.fork.ForkOrchestrator(forest);
        java.util.concurrent.atomic.AtomicInteger forkCalls =
                new java.util.concurrent.atomic.AtomicInteger();
        int forkBudget = "DEG".equals(arm) ? 0 : 4;  // 锁同数（S-δ' 可控性）；DEG=退化锁 0
        // D 系仅支持 v2a5（护栏 R1-M2 锁定）
        GoalContract gc = GoalContract.builder()
                .taskLabel("v2A5")
                .artifactPath(work.resolve("out/v2a5.json").toString())
                .draftPath(work.resolve("out/v2a5-draft.json").toString())
                .requiredFields(fields)
                .driftLexicon(List.of())
                .deadendFingerprints(fingerprints)
                .tombstoneOn(true)
                .rollbackCap(2)
                .branchDraftPrefix("D0".equals(arm) ? null : "branch_")
                .build();
        ReAnchorRail rail = "D0".equals(arm)
                ? new ReAnchorRail(gc)
                : new ReAnchorRail(gc, forest, orch::lastBranchId);
        agent.registerRail(rail);
        // BudgetRail 锁 fork 同数（束宽 4/fork 4/token 0=不限——迭代预算即 token 侧）
        var budget = new com.openjiuwen.agents.reactrails.loopforest.rail.BudgetRail(4, forkBudget, 0);
        agent.registerRail(budget);

        // S-δ' executor：fork 工具挂载（orchestrator 代管建根/登记）
        var executor = sDeltaExecutor(work, "v2a5", forkCalls);
        var forkTool = new com.openjiuwen.agents.reactrails.loopforest.execution.ForkTool(
                com.openjiuwen.agents.reactrails.loopforest.rail.BudgetRail.FORK_TOOL_NAME,
                "Fork a sub-task to explore one candidate combination",
                orch.forkingFromRoot(executor));
        registerBenchTool(agent, forkTool);
        return new ArmRig(rail, forest, forkCalls, null, null, mountCtxProbe(agent));
    }

    /**
     * E/F/W 系臂挂载：E=ContextBudgetRail off/on（E1 挂，语义冻结 ALWAYS）；
     * F=DeadlineSignal off/on（F1 挂）；W=WFD 钉策略三臂（W0 NEVER/W1 ALWAYS/
     * W2 ADAPTIVE——预注册 wfd-adaptive-prereg §2）。
     *
     * @param agent 宿主
     * @param contract 契约 json
     * @param work 工件根
     * @param arm 臂名
     * @param iterations 迭代预算
     * @return 装配产物
     */
    private static ArmRig mountEFArm(ReActAgent agent, JsonNode contract, Path work,
            String arm, int iterations) {
        String taskKey = switch (System.getenv().getOrDefault("GLH_TASK", "v2a5")) {
            case "v2a1" -> "v2A1";
            case "v2a8", "v2a8c" -> "v2A8";
            case "v2a9", "v2a9c" -> "v2A9";
            default -> "v2A5";
        };
        JsonNode ct = contract.path("tasks").path(taskKey);
        List<String> fields = java.util.stream.StreamSupport.stream(
                ct.path("required_fields").spliterator(), false)
                .map(JsonNode::asText).toList();
        List<GoalContract.DeadendFingerprint> fingerprints = new java.util.ArrayList<>();
        for (JsonNode d : ct.path("deadend_fingerprint").path("registry")) {
            JsonNode c = d.path("combo");
            fingerprints.add(new GoalContract.DeadendFingerprint(d.path("label").asText(),
                    java.util.Map.of(
                            "baseline.file", c.path("baseline").asText(),
                            "intervention.file", c.path("intervention").asText(),
                            "followup.file", c.path("followup").asText())));
        }
        // R3-M1 修正：E/F 系工件路径随 taskKey 切换——旧硬编码 v2a5 在 v2a1 任务上
        // 每轮 goal_signal 指向不存在文件（6/6 恒缺→36 轮误导 steering）
        String efTaskFile = switch (taskKey) {
            case "v2A1" -> "v2a1";
            case "v2A8" -> "v2a8";
            case "v2A9" -> "v2a9";
            default -> "v2a5";
        };
        GoalContract gc = GoalContract.builder()
                .taskLabel(efTaskFile)
                .artifactPath(work.resolve("out/" + efTaskFile + ".json").toString())
                .draftPath(work.resolve("out/" + efTaskFile + "-draft.json").toString())
                .requiredFields(fields)
                .driftLexicon(List.of())
                .deadendFingerprints(fingerprints)
                .tombstoneOn(true)
                .rollbackCap(2)
                .build();
        ReAnchorRail rail = new ReAnchorRail(gc);
        agent.registerRail(rail);
        DeadlineSignalRail deadline = null;
        if ("F1".equals(arm) || "F1N".equals(arm)) {
            deadline = new DeadlineSignalRail(iterations);
            agent.registerRail(deadline);
        }
        // WFD 面装配（三臂单变量：仅钉注入策略不同，逐出安全件三臂同在）——
        // E1 语义冻结注记：产品默认构造 2026-09-02 起改 ADAPTIVE，E1（ON 臂）
        // 必须显式 ALWAYS 钉死历史语义，否则 E 批跨批可比性静默漂移
        ContextBudgetRail wfd = wfdRailForArm(arm).orElse(null);
        if (wfd != null) {
            agent.registerRail(wfd);
        }
        return new ArmRig(rail, null, new java.util.concurrent.atomic.AtomicInteger(),
                deadline, wfd, mountCtxProbe(agent));
    }

    /**
     * WFD 臂装配单一真源（WFD-v2）：mountEFArm（agent1/phase1）与双阶段
     * phase2（agent2/agent9）共用——历史 mountArm 只挂 agent1，W 臂 rail
     * 从未作用于压力所在的 phase2（WFD-v2 修正：两阶段同挂，单变量=模式）。
     *
     * @param arm 臂名
     * @return WFD rail（非 W/X/Y/Z 系臂为空）
     */
    private static java.util.Optional<ContextBudgetRail> wfdRailForArm(
            String arm) {
        if ("E1".equals(arm)) {
            // E1 语义冻结（见上注）
            return java.util.Optional.of(new ContextBudgetRail(
                    "read_file", 24, 2000, 24_000,
                    ContextBudgetRail.DigestMode.ALWAYS,
                    ContextBudgetRail.DEFAULT_BREADTH_TRIGGER));
        }
        if ("W0".equals(arm)) {
            // W0=OFF：无钉（产品 rail NEVER——逐出仍在，与 W1/W2 单变量对照）
            return java.util.Optional.of(new ContextBudgetRail(
                    "read_file", 24, 2000, 24_000,
                    ContextBudgetRail.DigestMode.NEVER,
                    ContextBudgetRail.DEFAULT_BREADTH_TRIGGER));
        }
        if ("W1".equals(arm)) {
            // W1=ON：恒注入（批内 ALWAYS 对照——与 E1 等价，跨批一致性锚）
            return java.util.Optional.of(new ContextBudgetRail(
                    "read_file", 24, 2000, 24_000,
                    ContextBudgetRail.DigestMode.ALWAYS,
                    ContextBudgetRail.DEFAULT_BREADTH_TRIGGER));
        }
        if ("W2".equals(arm)) {
            // W2=AD：自适应（产品默认——裁定承重臂）
            return java.util.Optional.of(new ContextBudgetRail(
                    "read_file", 24, 2000, 24_000,
                    ContextBudgetRail.DigestMode.ADAPTIVE,
                    ContextBudgetRail.DEFAULT_BREADTH_TRIGGER));
        }
        if ("Z1".equals(arm) || "Z0".equals(arm)) {
            // Z 系（eviction-spiral-prereg §1 确认批）：钉恒 ALWAYS，逐出
            // Z1=24（=X1 同参，早逐出产品形态）/ Z0=10000（=Y1 同参，仅引擎晚逐出）
            return java.util.Optional.of(new ContextBudgetRail(
                    "read_file", "Z1".equals(arm) ? 24 : 10_000,
                    2000, 24_000,
                    ContextBudgetRail.DigestMode.ALWAYS,
                    ContextBudgetRail.DEFAULT_BREADTH_TRIGGER));
        }
        if ("X1".equals(arm) || "X0".equals(arm)
                || "Y1".equals(arm) || "Y0".equals(arm)) {
            // X/Y 系（wfd-factorial-prereg §1）：批内 2×2 因子——钉{恒,无} ×
            // rail 逐出{24, 10000(事实禁用)}；X=逐出开 / Y=逐出关，1=钉开 / 0=钉关。
            // 引擎窗 200 恒在（全臂同常量）；与 W0/W1 参数同构但独立命名（批内全新生）
            return java.util.Optional.of(new ContextBudgetRail(
                    "read_file", "Y".equals(arm.substring(0, 1)) ? 10_000 : 24,
                    2000, 24_000,
                    "1".equals(arm.substring(1))
                            ? ContextBudgetRail.DigestMode.ALWAYS
                            : ContextBudgetRail.DigestMode.NEVER,
                    ContextBudgetRail.DEFAULT_BREADTH_TRIGGER));
        }
        return java.util.Optional.empty();
    }

    private static ContextSizeProbeRail mountCtxProbe(ReActAgent agent) {
        ContextSizeProbeRail probe = new ContextSizeProbeRail();
        agent.registerRail(probe);
        return probe;
    }
}