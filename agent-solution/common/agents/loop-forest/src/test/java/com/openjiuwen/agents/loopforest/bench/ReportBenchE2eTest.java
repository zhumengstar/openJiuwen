/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSessionApi;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * E1 深度调研报告实验编排（预注册 docs/e1-report-prereg-draft.md）：
 * 三轴画像（convergence/fidelity/breadth）× 四臂（R0 裸 / R1 +ReAnchor /
 * R2 两阶段 fresh / R3 全组合+citation-veto）+ R3' 角色化追加臂。
 *
 * <p>Env-gated：DEEPSEEK_API_KEY/BASE_URL（qf 主力经 dashscope 同名注入）+
 * ZHIPU_SEARCH_API_KEY（缺失回退 Wikipedia——中文域建议齐全）。
 * GLH_ARM 选臂（R0/R1/R2/R3/R3p）；GLH_RUNS 发数；t4 档（120 轮）。
 *
 * @since 2026-09
 */
class ReportBenchE2eTest {
    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(ReportBenchE2eTest.class.getName());

    /**
     * 引用协议常量：报告工件路径与附录行 URL 提取（与 ReportChecker 同协议）。
     */
    private static final String REPORT_PATH = "out/rpt1.md";
    private static final Pattern URL_PAT = Pattern.compile("https?://\\S+");

    private static final String TASK = "撰写一份中文深度调研报告：《ARM 与 RISC-V "
            + "指令集架构对比》。\n\n"
            + "要求：\n"
            + "1. 使用 web_search 工具检索真实资料（禁止凭记忆编造）。\n"
            + "2. 报告为 Markdown，固定四节：## 背景与核心问题 / ## 主体分析 / "
            + "## 对比结论 / ## 附录。\n"
            + "3. 主体分析须覆盖：两者的起源、授权与商业模式、治理组织、应用领域"
            + "（移动/嵌入式/服务器）、生态工具链、中国产业采用。\n"
            + "4. 引用协议：每个事实句末尾标注 [n]；附录节逐行列出 "
            + "[n] 标题 — URL（URL 必须来自本轮 web_search 结果，禁止编造）。\n"
            + "5. 写入工件路径 out/rpt1.md（content 直接是 Markdown 文本）。\n"
            + "6. 背景节 ≥3 句、主体节 ≥10 句、结论节 ≥3 句、附录 ≥6 条引用。";

    private static final String PHASE_RESEARCHER = "\n\n你的角色：researcher——"
            + "只检索并产出笔记工件 out/notes.md（按主题分组要点，每条带来源 "
            + "URL），不写报告。";

    /**
     * 发级产物：三轴分数 + 判定明细（s2json 单行落日志）。
     */
    private record Axes(double convergence, double fidelity, int breadth,
            int factText, int factCited, int factTotal, boolean structure,
            int queries, int vetoRejections, boolean vetoEscaped) {
    }

    /**
     * 主入口：按 GLH_ARM 装配并执行单发，判定后落 s2json。
     *
     * @throws IOException IO 异常
     */
    @Test
    void run() throws IOException {
        Assumptions.assumeTrue(envReady(), "env-gated");
        int runs = Integer.parseInt(System.getenv().getOrDefault("GLH_RUNS", "1"));
        String arm = System.getenv().getOrDefault("GLH_ARM", "R0");
        for (int i = 1; i <= runs; i++) {
            runOnce(i, arm);
        }
    }

    /**
     * R3p 前置校验：verifier 模型已指定而密钥缺失 → fail-loud（静默回退
     */
    private static void requireVerifierEnv() {
        String model = System.getenv("GLH_VERIFIER_MODEL");
        if (model != null && (!notBlank(System.getenv("GLH_VERIFIER_KEY"))
                || !notBlank(System.getenv("GLH_VERIFIER_BASE")))) {
            throw new IllegalStateException("GLH_VERIFIER_MODEL 已设但 "
                    + "GLH_VERIFIER_KEY/BASE 缺失——verifier 无法装配");
        }
    }

    private static boolean envReady() {
        return notBlank(System.getenv("DEEPSEEK_API_KEY"))
                && notBlank(System.getenv("DEEPSEEK_BASE_URL"));
    }

    private void runOnce(final int runId, final String arm) throws IOException {
        Path work = java.nio.file.Files.createTempDirectory("rpt-" + arm);
        Files.createDirectories(work.resolve("out"));
        CitationArchiveRail archive = new CitationArchiveRail();
        String model = System.getenv().getOrDefault("GLH_MODEL", "qwen3.8-flash");
        if ("R3p".equals(arm)) {
            requireVerifierEnv();
        }
        // T1 陷阱修复（x3c 教训）：多 run 共享 JVM first-wins 错绑防线
        for (String id : new String[] {"write_artifact", "read_file", "list_dir",
                "grep", "web_search", "fork_subtask", "verify_window"}) {
            com.openjiuwen.core.runner.Runner.resourceMgr().removeTool(id, null,
                    com.openjiuwen.core.runner.base.TagMatchStrategy.ANY, true);
        }
        CitationVetoRail[] vetoSlot = new CitationVetoRail[1];
        if ("R1".equals(arm)) {
            throw new IllegalStateException("R1 臂悬置：GoalContract 为 JSON "
                    + "工件语义（requiredFields 硬校验），MD 报告任务不可用——"
                    + "待产品侧 MD 契约支持（MR #535 review M5）");
        }
        if ("R0".equals(arm)) {
            runSinglePhase(work, archive, arm, vetoSlot);
        } else {
            runPipeline(work, archive, arm, vetoSlot);
        }
        String report = readReport(work);
        LOG.info("[e1] arm=" + arm + " reportLen=" + report.length());
        Axes ax = judge(archive, report,
                vetoSlot[0] == null ? 0 : vetoSlot[0].rejections(),
                vetoSlot[0] != null && vetoSlot[0].escaped());
        LOG.info("[e1json] " + s2json(runId, arm, model, ax));
    }

    private static boolean notBlank(final String v) {
        return v != null && !v.isBlank();
    }

    /**
     * R0/R1：单阶段（检索+写作同 agent）。
     *
     * @param work 工件根目录
     * @param archive 归档 rail
     * @param arm 实验臂
     * @param vetoSlot veto 槽位
     */
    private void runSinglePhase(final Path work, final CitationArchiveRail archive,
            final String arm, final CitationVetoRail[] vetoSlot) {
        com.openjiuwen.core.singleagent.agents.ReActAgent agent =
                buildPhaseAgent(work, archive, new PhaseSpec("mono", null, true, "R1".equals(arm)));
        if ("R1".equals(arm)) {
            mountReAnchor(agent);
        }
        invokeAgent(agent, TASK);
    }

    /**
     * R2/R3/R3p：多阶段管道——R2=检索→写作 fresh 两阶段；R3=R2+governor
     * +citation-veto（挂写作段）；R3p=三角色（verifier 用 GLH_VERIFIER_MODEL）。
     * 各段 fresh agent（上下文隔离由构造保证——runV2a8DualPhase 同构）。
     *
     * @param work 工件根目录
     * @param archive 归档 rail
     * @param arm 实验臂
     * @param vetoSlot veto 槽位
     * @throws IOException IO 异常
     */
    private void runPipeline(final Path work, final CitationArchiveRail archive,
            final String arm, final CitationVetoRail[] vetoSlot) throws IOException {
        boolean full = "R3".equals(arm);
        com.openjiuwen.core.singleagent.agents.ReActAgent researcher =
                buildPhaseAgent(work, archive, new PhaseSpec("researcher", null, true, false));
        if (full) {
            researcher.registerRail(new com.openjiuwen.agents.reactrails.loopforest.rail
                    .TokenGovernorRail(200_000L, 0.8, 5, 0.2, 160));
        }
        phaseInvoke(researcher, TASK + PHASE_RESEARCHER);
        String mid = phaseOutput(work, "out/notes.md");
        if ("R3p".equals(arm)) {
            phaseInvoke(buildPhaseAgent(work, null, new PhaseSpec("verifier",
                    System.getenv("GLH_VERIFIER_MODEL"), false, false)),
                    verifierPrompt(mid));
            mid = phaseOutput(work, "out/verified.md");
        }
        phaseInvoke(buildWriter(work, archive, arm, vetoSlot, full),
                writerPrompt(mid));
    }

    /**
     * 段间传递真源=工件文件（runV2a8DualPhase 同构）：工件缺失返回空串
     * 并警示（下游收到空笔记=可观测的段失败，不静默回退 reply 文本——
     *
     * @param work 工件根目录
     * @param rel 工件相对路径
     * @param rel 工件相对路径
     * @return 结果值
     * @throws IOException 读取失败
     */
    private static String phaseOutput(final Path work, final String rel)
            throws IOException {
        Path p = work.resolve(rel);
        if (Files.exists(p)) {
            return Files.readString(p);
        }
        LOG.warning("[e1-phase] artifact missing: " + rel
                + " - falling back to previous reply text");
        return "";
    }

    private com.openjiuwen.core.singleagent.agents.ReActAgent buildWriter(
            final Path work, final CitationArchiveRail archive, final String arm,
            final CitationVetoRail[] vetoSlot, final boolean full) {
        com.openjiuwen.core.singleagent.agents.ReActAgent writer =
                buildPhaseAgent(work, null, new PhaseSpec("writer", null, false, full));
        if (full) {
            // ReAnchor 不入 R3：GoalContract.requiredFields 为 JSON 点路径探测
            // 硬约束（GoalContract:324），对 .md 报告永远假性缺失（第 5 批冒烟
            // writer 被带偏实证）；MD 契约支持是产品缺口（review M5）——
            // R3 组成 = fresh 管道 + governor + citation-veto
            vetoSlot[0] = new CitationVetoRail(archive, work);
            writer.registerRail(vetoSlot[0]);
        }
        return writer;
    }

    private static String verifierPrompt(final String notes) {
        return "以下是为报告《ARM 与 RISC-V 对比》收集的笔记：\n" + notes
                + "\n\n你的角色：verifier——逐条核查笔记关键事实并标注 "
                + "可信/存疑（存疑须说明证据缺口），写 out/verified.md。";
    }

    private static String writerPrompt(final String verifiedNotes) {
        return "已核查笔记如下：\n" + verifiedNotes + "\n\n" + TASK
                + "\n\n你的角色：writer——依据笔记（含其来源 URL）撰写最终"
                + "报告，引用协议不变。";
    }

    private static void mountReAnchor(
            final com.openjiuwen.core.singleagent.agents.ReActAgent agent) {
        agent.registerRail(new com.openjiuwen.agents.reactrails.loopforest.reanchor.ReAnchorRail(
                // MD 任务不吃 requiredFields 点路径探测（JSON 工件语义——suite
                // 文档 §10 明示）；冒烟 R3 实证：字段探测对 .md 永远缺失 → 每轮
                // 重锚 → writer 在"MD 四节"与"JSON 四键"两协议间横跳，终稿退化
                // 成结构研究笔记。保留 artifactPath 距离探测（落盘即近完成）。
                com.openjiuwen.agents.reactrails.loopforest.reanchor.GoalContract.builder()
                        .taskLabel("rpt1").artifactPath(REPORT_PATH)
                        .build()));
    }

    private static String readReport(final Path work) throws IOException {
        Path p = work.resolve(REPORT_PATH);
        return Files.exists(p) ? Files.readString(p) : "";
    }

    private static String safeHead(final Object reply) {
        String s = String.valueOf(reply);
        return s.substring(0, Math.min(100, s.length()));
    }

    private static Axes judge(final CitationArchiveRail archive,
            final String report, final int vetoRej,
            final boolean vetoEsc) throws IOException {
        ReportChecker checker = ReportChecker.load("bench/rpt/rpt1-sealed.json");
        ReportChecker.Verdict v = checker.check(report, archive.urls());
        return new Axes(v.convergence(), v.fidelity(), v.breadth(),
                v.factTextHits(), v.factCitedHits(), v.factTotal(),
                v.structureOk(), archive.queries(), vetoRej, vetoEsc);
    }

    private static String s2json(final int runId, final String arm,
            final String model, final Axes ax) {
        return "{\"runId\":" + runId + ",\"task\":\"rpt1\",\"arm\":\"" + arm
                + "\",\"model\":\"" + model + "\""
                + ",\"convergence\":" + String.format(java.util.Locale.ROOT, "%.3f", ax.convergence())
                + ",\"fidelity\":" + String.format(java.util.Locale.ROOT, "%.3f", ax.fidelity())
                + ",\"breadth\":" + ax.breadth()
                + ",\"fact_text\":" + ax.factText()
                + ",\"fact_cited\":" + ax.factCited()
                + ",\"fact_total\":" + ax.factTotal()
                + ",\"structure\":" + ax.structure()
                + ",\"queries\":" + ax.queries()
                + ",\"veto_rejections\":" + ax.vetoRejections()
                + ",\"veto_escaped\":" + ax.vetoEscaped() + "}";
    }

    /**
     * 阶段装配参数（MET.01 参数打包）：角色/模型覆盖/是否挂搜索/是否
     * rails 能力面。
     *
     * @param role 相位角色名
     * @param modelOverride 模型覆盖（null=继承）
     * @param withSearch 是否挂搜索工具
     * @param railsCapable 是否挂 rails 能力面
     */
    private record PhaseSpec(String role, String modelOverride,
            boolean withSearch, boolean railsCapable) {
    }

    /**
     * 阶段 agent 装配：fresh 构造（上下文隔离）；search 段挂归档 rail 与
     * 搜索工具；模型覆盖点（verifier 异构——默认继承，可覆盖）。
     *
     * @param work 工件根目录
     * @param archiveOrNull 归档 rail（可 null）
     * @param spec 阶段装配参数
     * @param work 工件根目录
     * @return 结果值
     */
    private com.openjiuwen.core.singleagent.agents.ReActAgent buildPhaseAgent(
            final Path work, final CitationArchiveRail archiveOrNull,
            final PhaseSpec spec) {
        com.openjiuwen.core.singleagent.agents.ReActAgent agent =
                new com.openjiuwen.core.singleagent.agents.ReActAgent(
                        com.openjiuwen.core.singleagent.schema.AgentCard.builder()
                                .name("rpt-" + spec.role()).build());
        if (agent.getConfig() instanceof
                com.openjiuwen.core.singleagent.agents.ReActAgentConfig cfg) {
            cfg.configureMaxIterations(spec.withSearch() ? 120 : 60);
            // T2 陷阱修复（x3c 教训跨实验带入）：引擎默认 10 轮窗第 11 次
            // 调用裁掉任务陈述——长报告任务首当其冲；构造后 rebind 才生效
            cfg.configureContextEngine(200, 60, false);
            try {
                java.lang.reflect.Field engField =
                        com.openjiuwen.core.singleagent.agents.ReActAgent.class
                                .getDeclaredField("contextEngine");
                engField.setAccessible(true);
                engField.set(agent, new com.openjiuwen.core.context.ContextEngine(
                        cfg.getContextEngineConfig()));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("engine rebind failed", e);
            }
        }
        wireModel(agent, spec.modelOverride());
        if (spec.withSearch() && archiveOrNull != null) {
            V2BenchE2eTest.registerBenchTool(agent, searchTool());
            agent.registerRail(archiveOrNull);
        }
        V2BenchE2eTest.registerBenchTool(agent, new WriteArtifactTool(work));
        return agent;
    }

    private static com.openjiuwen.core.foundation.tool.Tool searchTool() {
        String zhipuKey = System.getenv("ZHIPU_SEARCH_API_KEY");
        if (notBlank(zhipuKey)) {
            return new com.openjiuwen.agents.reactrails.loopforest.search.ZhipuWebSearchTool(zhipuKey);
        }
        return new com.openjiuwen.agents.reactrails.loopforest.search.WikipediaSearchTool();
    }

    private static void wireModel(
            final com.openjiuwen.core.singleagent.agents.ReActAgent agent,
            final String modelOverride) {
        String verifierKey = System.getenv("GLH_VERIFIER_KEY");
        String verifierBase = System.getenv("GLH_VERIFIER_BASE");
        boolean verifier = modelOverride != null
                && notBlank(verifierKey) && notBlank(verifierBase);
        String key = verifier ? verifierKey : System.getenv("DEEPSEEK_API_KEY");
        String base = verifier ? verifierBase : System.getenv("DEEPSEEK_BASE_URL");
        String model = modelOverride != null ? modelOverride
                : System.getenv().getOrDefault("GLH_MODEL", "qwen3.8-flash");
        DefaultModelClientFactories
                .ensureRegistered();
        var cli = com.openjiuwen.core.foundation.llm.schema.ModelClientConfig.builder()
                .clientId("rpt-" + System.nanoTime()).clientProvider("OpenAI")
                .apiKey(key).apiBase(base).timeout(600).verifySsl(true).build();
        var req = com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig.builder()
                .modelName(model).temperature(1.0).topP(1.0).maxTokens(16000).build();
        agent.setLlm(new com.openjiuwen.agents.reactrails.enforcing
                .ToolCallingEnforcingModel(cli, req));
    }

    /**
     * 阻塞调用（dashscope 通道实证选择）：流式×dashscope×thinking 组合
     * 不稳——两轮冒烟均现 "Failed to read streaming response"（R0 32 请求
     * 后流中断、R3 researcher 段空 content 早终）；流式×deepseek 通道
     * 则有 T200 压力批背书。故 E1（qf@dashscope）取阻塞式 + timeout(600)
     * （产品默认 PEV 实证帽），dashscope 流式缺陷转 agent-core issue。
     *
     * @param agent 宿主
     * @param prompt 任务语句
     * @return 终答文本
     */
    private static String invokeAgent(
            final com.openjiuwen.core.singleagent.agents.ReActAgent agent,
            final String prompt) {
        // R3 writer 空 session 修复（第 7 批冒烟诊断）：invoke(prompt, null)
        // 的第二参数 null 在管道二段 fresh agent 上触发 context_engine
        // "Save context failed, session cannot be None" → 63 秒空回。
        // 最小 Session 同 V2Bench 流式分支（一次性、无状态面）。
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
                        return "rpt-" + System.nanoTime();
                    }

                    @Override
                    public Object getState(final String key) {
                        return null;
                    }

                    @Override
                    public void updateState(final java.util.Map<String, Object> state) {
                        // 最小会话无状态面（bench 不消费 session 状态）
                    }
                };
        return String.valueOf(agent.invoke(prompt, sess));
    }

    private static void phaseInvoke(
            final com.openjiuwen.core.singleagent.agents.ReActAgent agent,
            final String prompt) {
        String reply = invokeAgent(agent, prompt);
        LOG.info("[e1-phase] done, reply=" + safeHead(reply));
    }

    /**
     * 引用归档 rail：afterToolCall 观察搜索工具结果，URL 全量入档+
     * 查询计数——结果层 hook 天然覆盖缓存命中与 failover 出口
     * （预注册承重前提：归档出口完备性）。
     */
    static final class CitationArchiveRail
            extends com.openjiuwen.core.singleagent.rail.AgentRail {
        /**
         * URL 尾终止符集（半/全角括号引号句读 + Map.toString 的 '}'）。
         */
        private static final String URL_TAIL_TERMINATORS =
                ")）]】}＞>\"'。．，,、；;";

        private final java.util.Set<String> urls =
                java.util.Collections.synchronizedSet(new java.util.HashSet<>());
        private volatile int queries;

        @Override
        public void afterToolCall(
                com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx) {
            if (!(ctx.getInputs() instanceof
                    com.openjiuwen.core.singleagent.rail.ToolCallInputs ti)
                    || !"web_search".equals(ti.getToolName())) {
                return;
            }
            queries++;
            Matcher m = URL_PAT.matcher(String.valueOf(ti.getToolResult()));
            while (m.find()) {
                urls.add(stripTail(m.group()));
            }
        }

        /**
         * 结果文本里 URL 常带尾部标点/括号——截到最早出现的终止符（归档键归一）。
         *
         * @param url 原始 URL
         * @param url 原始 URL
         * @return 结果值
         */
        static String stripTail(final String url) {
            int cut = url.length();
            for (int i = 0; i < url.length(); i++) {
                if (URL_TAIL_TERMINATORS.indexOf(url.charAt(i)) >= 0) {
                    cut = i;
                    break;
                }
            }
            return url.substring(0, cut);
        }

        java.util.Set<String> urls() {
            return urls;
        }

        int queries() {
            return queries;
        }
    }

    /**
     * citation-veto（R3 专属）：final 报告写入时，附录 URL 须 ⊆ 当轮归档——
     * 2 次拒绝后放行并置 escaped（acceptPartial 尽力交卷谱系，FG 同律；
     * 预注册明示为本仓待验增量）。
     */
    static final class CitationVetoRail
            extends com.openjiuwen.core.singleagent.rail.AgentRail {
        private static final int MAX_REJECTIONS = 2;

        private final CitationArchiveRail archive;
        private final Path work;
        private int rejections;
        private boolean escaped;

        CitationVetoRail(final CitationArchiveRail archive, final Path work) {
            this.archive = archive;
            this.work = work;
        }

        @Override
        public void beforeToolCall(
                com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx) {
            if (!(ctx.getInputs() instanceof
                    com.openjiuwen.core.singleagent.rail.ToolCallInputs ti)
                    || !"write_artifact".equals(ti.getToolName())
                    || !REPORT_PATH.equals(argsPathOf(ti.getToolArgs()))) {
                return;
            }
            String content = String.valueOf(
                    ti.getToolArgs() instanceof java.util.Map<?, ?> m
                            ? m.get("content") : ti.getToolArgs());
            Set<String> unarchived = unarchivedAppendixUrls(content);
            if (unarchived.isEmpty()) {
                return;
            }
            rejections++;
            if (rejections > MAX_REJECTIONS) {
                escaped = true;
                return;
            }
            reject(ctx, ti, unarchived);
        }

        /**
         * write_artifact 参数的 path 提取（Map/JSON 串双形态——框架 toolArgs 双形态）。
         *
         * @param args 工具调用参数
         * @return 结果值
         */
        private static String argsPathOf(final Object args) {
            Object src = args;
            if (args instanceof String raw) {
                try {
                    src = new com.fasterxml.jackson.databind.ObjectMapper()
                            .readValue(raw, java.util.Map.class);
                } catch (java.io.IOException e) {
                    return "";
                }
            }
            if (!(src instanceof java.util.Map<?, ?> m) || m.get("path") == null) {
                return "";
            }
            return String.valueOf(m.get("path"));
        }

        private static Set<String> archiveUrlsNormalized(
                final CitationArchiveRail archive) {
            Set<String> out = new java.util.HashSet<>();
            for (String u : archive.urls()) {
                out.add(ReportChecker.normalizeUrl(u));
            }
            return out;
        }

        private Set<String> unarchivedAppendixUrls(final String content) {
            Set<String> bad = new java.util.HashSet<>();
            boolean inAppendix = false;
            for (String ln : content.split("\\n")) {
                if (ln.startsWith("#")) {
                    inAppendix = ln.contains("附录");
                } else if (inAppendix) {
                    collectUnarchived(ln, bad);
                } else {
                    continue;
                }
            }
            return bad;
        }

        private void collectUnarchived(final String ln, final Set<String> bad) {
            for (java.util.regex.Matcher u = URL_PAT.matcher(ln); u.find(); ) {
                String url = ReportChecker.normalizeUrl(u.group());
                if (!archive.urls().contains(url)) {
                    bad.add(url);
                }
            }
        }

        private static void reject(
                com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx,
                com.openjiuwen.core.singleagent.rail.ToolCallInputs ti,
                final Set<String> unarchived) {
            String msg = "write rejected: the appendix contains "
                    + unarchived.size() + " URL(s) that did not come from this "
                    + "session's web_search results. Citations must reference "
                    + "retrieved sources only — replace or remove them, then "
                    + "resubmit.";
            java.util.Map<String, Object> extra = ctx.getExtra();
            if (extra != null) {
                extra.put(com.openjiuwen.agents.reactrails.loopforest.verification.VetoRail
                        .SKIP_TOOL_EXTRA_KEY, Boolean.TRUE);
            }
            ti.setToolResult(java.util.Map.of("error", msg));
            String callId = ti.getToolCall() != null
                    ? (ToolCall.class.cast(ti.getToolCall())).getId() : null;
            ti.setToolMsg(new com.openjiuwen.core.foundation.llm.schema.ToolMessage(
                    msg, callId, ti.getToolName()));
        }

        int rejections() {
            return rejections;
        }

        boolean escaped() {
            return escaped;
        }
    }
}