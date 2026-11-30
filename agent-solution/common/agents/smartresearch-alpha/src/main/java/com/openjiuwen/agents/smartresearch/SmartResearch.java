/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch;

import com.openjiuwen.agents.reactrails.enforcing.CallTimeoutModel;
import com.openjiuwen.agents.reactrails.loopforest.LoopForestSuite;
import com.openjiuwen.agents.smartresearch.tools.WikipediaSearchTool;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/**
 * SmartResearch（alpha）——基于 LoopForestSuite 的独立深度调研智能体。
 *
 * <p>定位：以 LoopForestSuite 的公开 API 构建一个完整的实际应用智能体。
 * 任务形态：多源检索×固定大纲×引用协议的深度调研报告。
 *
 * <p>架构：
 * <ul>
 *   <li>装配层：{@link LoopForestSuite#builder()} + web_search（researcher
 *       与 writer 均进行真搜索）+ WfdPinRail 共享归档
 *       （采集即归档、归档即可引用）+ 上下文窗 200/60（配置驱动，引擎按快照懒重建）</li>
 *   <li>角色层：researcher → verifier（可异构模型，保持无采集——
 *       核查对象是笔记）→ writer 三角色顺序管道——上下文隔离由
 *       fresh agent 构造保证</li>
 *   <li>纪律层：素材充分性约束进 researcher 简报，不在运行时执法——
 *       通过 {@link SmartResearchRails.ResearchCitationVeto}（会话级引用证据门——
 *       附录 ⊆ 共享归档，含逃生门）保证引用可追溯 + 畸形调用防御</li>
 * </ul>
 *
 * <p>说明：本实现选择通过简报与 rail 约束而非运行时完成门来管理素材充分性，
 * 因为相对于任务的纵轴（问题覆盖广度），引用充分性是局部衡量。
 * GoalContract 的硬校验对 MD 报告不可用；本实现改为用 rail 与纪律替代。
 *
 * <p><b>⚠ 并发/常驻多实例限制</b>：本类的工具注册表操作的是进程级（严格说是
 * per-classloader）全局表。同一 JVM 内并发或常驻多个 {@code SmartResearch}
 * 实例会互相摘掉对方的工具——当前安全前提是顺序使用（前一个 {@code research()}
 * 完成后再建下一个）。{@code teardown()} 在 {@code research()} 的 finally 里
 * 做本实例清场，但若与他人装配并发交错仍有窗口。若需并发多实例，请等
 * agent-core 提供实例级注册表。
 *
 * @since 2026-09
 */
public final class SmartResearch {
    /**
     * 报告工件路径。
     */
    public static final String REPORT_PATH = "out/rpt1.md";

    /**
     * researcher 笔记工件路径（简报文本与 {@code phaseOutput} 共用同一真源）。
     */
    public static final String NOTES_PATH = "out/notes.md";

    /**
     * verifier 核查笔记工件路径（同上）。
     */
    public static final String VERIFIED_PATH = "out/verified.md";

    /**
     * 素材契约：每个主题的最少独立来源数。
     */
    public static final int SOURCES_PER_THEME = 3;

    private final String apiKey;
    private final String apiBase;
    private final String model;
    private final Path work;
    private final String searchApiKey;
    private final Integer thinkingBudget;
    private final String verifierModel;
    private final String verifierKey;
    private final String verifierBase;
    private final SmartResearchRails.WfdPinRail wfdPin
            = new SmartResearchRails.WfdPinRail();
    private final java.util.concurrent.atomic.AtomicBoolean started =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** 本实例装配的 suite 安装句柄（teardown 用，见 {@link #teardown()}）。 */
    private final java.util.List<LoopForestSuite.Installation> installations =
            new java.util.ArrayList<>();

    private SmartResearch(final Builder b) {
        this.apiKey = b.apiKey;
        this.apiBase = b.apiBase;
        this.model = b.model;
        this.work = b.work;
        this.searchApiKey = b.searchApiKey;
        this.thinkingBudget = b.thinkingBudget;
        this.verifierModel = b.verifierModel;
        this.verifierKey = b.verifierKey;
        this.verifierBase = b.verifierBase;
    }

    /**
     * 单次使用闸：首次返回 true，此后恒 false（供 {@link #research} 与单测共用）。
     *
     * @return 本次是否为首次启动
     */
    boolean markStarted() {
        return started.compareAndSet(false, true);
    }

    /**
     * 执行调研：researcher 检索+笔记 → verifier 核查 → writer 撰写报告。
     *
     * @param topic 调研主题（含大纲与引用协议要求）
     * @return 终稿全文（写入 out/rpt1.md 的内容）
     * @throws IllegalStateException 本实例已跑过一次（归档 rail 是实例状态，
     *                               复用会让上一主题的 URL 在本主题里合法）
     */
    public String research(final String topic) {
        if (!markStarted()) {
            throw new IllegalStateException(
                    "SmartResearch 实例只能 research() 一次——归档 rail 是实例状态，复用会让上一主题的 URL 在本主题里合法；请新建实例");
        }
        try {
            phase(Role.RESEARCHER, researcherPrompt(topic), null);
            probe("RESEARCHER_DONE");
            String verified = phaseOutput(NOTES_PATH);
            if (verifierModel != null) {
                phase(Role.VERIFIER, verifierPrompt(verified), verifierModel);
                probe("VERIFIER_DONE");
                verified = phaseOutput(VERIFIED_PATH);
            }
            phase(Role.WRITER, writerPrompt(topic, verified), null);
            probe("WRITER_DONE");
            return phaseOutput(REPORT_PATH);
        } finally {
            teardown();
        }
    }

    /**
     * 本实例装配的卸载（实例生命周期）：把进程级工具表的清场从「下一实例
     * 装配时的副作用」变成本实例自己的收尾——suite 注册的工具经 Installation
     * 句柄显式卸载（幂等），Bridge 侧的文件四件套与残留由 {@code clearGlobalTools}
     * 兜底清空。卸载失败不阻断返回——该保证以 {@link #runQuietly} 的五族异常为界
     * （族外 RuntimeException 仍会穿透，见其 javadoc）；收尾是卫生动作，不是承重闸，
     * 失败也不影响已产出的工件。包私有以供离线测试直接调用。
     */
    void teardown() {
        for (LoopForestSuite.Installation inst : installations) {
            runQuietly("Installation uninstall", inst::uninstall);
        }
        runQuietly("clearGlobalTools", SmartResearchBridge::clearGlobalTools);
    }

    /**
     * 清场动作的统一守卫（SETools G.ERR.08：teardown 处于 research() 的 finally 语义链上，
     * 任一步非正常结束都会吞掉原始异常/返回）。守卫的异常族边界（G.ERR.02 禁宽 catch）：
     * <b>族内五类</b> RuntimeException
     * （IllegalArgumentException/IllegalState/UnsupportedOperation/ClassCast/NullPointer）
     * 只记 WARNING、不外传、不中断后续清场；<b>族外</b> RuntimeException 允许穿透——
     * 本方法语义是「防已知异常族吞返回值」，不是全兜底。包私有静态、action 注入——
     * 守卫本身可直接单测（注入族内/族外异常分别断言吞掉/穿透）。
     *
     * @param what   动作名（进日志）
     * @param action 清场动作
     */
    static void runQuietly(final String what, final Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException | IllegalStateException
                | UnsupportedOperationException | ClassCastException | NullPointerException e) {
            // G.ERR.02 合规：拆宽为具体子类——覆盖 Runnable.run() 在清场路径的已知异常族；
            // 少数不在族内的 RuntimeException 允许穿透（本方法语义：防吞返回值，非全兜底）
            java.util.logging.Logger.getLogger(SmartResearch.class.getName())
                    .warning("[teardown] " + what + " 失败: " + e);
        }
    }

    /**
     * 相位边界探针：每次相位结束落一行机器可 grep 的物理事实——work 绝对路径、
     * out/ 文件清单（含字节数）、pin 归档数。这些数据与日志中的其他标记搭配
     * 可用于诊断各阶段的输入输出状态。
     *
     * @param tag 相位标记
     */
    private void probe(final String tag) {
        java.util.logging.Logger.getLogger(SmartResearch.class.getName())
                .info(probeLine(tag, work, wfdPin.urls().size(),
                        outListing(work)));
    }

    /**
     * out/ 清单（静态工具，e2e 探针复用）。
     *
     * @param work 工件根
     * @return "文件:字节数,…" CSV；空目录 EMPTY；目录缺失 DIR-GONE
     */
    static String outListing(final Path work) {
        try (var s = java.nio.file.Files.list(work.resolve("out"))) {
            return s.map(p -> p.getFileName() + ":" + sizeOf(p))
                    .sorted().reduce((a, b) -> a + "," + b).orElse("EMPTY");
        } catch (java.io.IOException e) {
            return "DIR-GONE";
        }
    }

    private static String sizeOf(final Path p) {
        try {
            return java.nio.file.Files.isRegularFile(p)
                    ? String.valueOf(java.nio.file.Files.size(p)) : "?";
        } catch (java.io.IOException e) {
            return "?";
        }
    }

    /**
     * 探针行（纯函数，供单测锁定格式）。
     *
     * @param tag 相位标记
     * @param work 工件根
     * @param pin 归档 URL 数
     * @param files out/ 清单 CSV
     * @return 日志行
     */
    static String probeLine(final String tag, final Path work,
            final int pin, final String files) {
        return "[srprobe] {\"tag\":\"" + tag + "\",\"work\":\"" + work
                + "\",\"pin\":" + pin + ",\"files\":\"" + files + "\"}";
    }

    /**
     * researcher 任务简报（纯函数，供单测锁定）。
     *
     * <p>素材充分性约束：量化素材需求写进简报而非运行时执法。
     * 每个调研主题须由至少 {@link #SOURCES_PER_THEME} 个独立来源支撑后
     * 才可收束笔记——证据不足的主题继续检索，勿凭记忆补写。
     *
     * <p>框架先行方法：机制级材料优先于新闻级罗列——抬洞见上限而不动
     * 取证下限（素材仍须来自真实检索，杜绝记忆驱动断言的供给端）。
     *
     * @param topic 调研主题
     * @return researcher 简报全文
     */
    static String researcherPrompt(final String topic) {
        return topic
                + "\n\n你的角色：researcher——只检索并产出笔记工件 " + NOTES_PATH
                + "（按主题分组要点，每条带来源 URL），不写报告。"
                + "\n\n素材契约：任务要求的每个主题须由至少 "
                + SOURCES_PER_THEME + " 个独立来源的检索证据支撑后，"
                + "才可收束笔记——证据不足的主题继续检索，勿凭记忆补写。"
                + "\n\n检索与笔记方法（框架先行）：笔记以'第一性基座'节开篇——"
                + "收集机制级证据（两类对象在结构、成本或治理维度上的本质"
                + "分野，以及'规范与具体实现'类分层——具体维度视领域而定），"
                + "再按主题组织要点；"
                + "优先采集能解释'为什么如此演进'的机制性材料，"
                + "而非新闻级事实罗列。基座与所有要点同样遵守来源 URL 纪律。";
    }

    /**
     * verifier 简报：核查对象（笔记工件全文）+ 角色指令（逐条标注可信/存疑，
     * 写回 {@link #VERIFIED_PATH}）。与 researcher/writer 简报同款的纯函数形态——
     * 此前是 research() 内联拼接，被改坏（路径/指令）时离线全套件照绿。
     *
     * @param verified 笔记工件全文
     * @return verifier 简报
     */
    static String verifierPrompt(final String verified) {
        return "以下是为调研报告收集的笔记：\n" + verified
                + "\n\n你的角色：verifier——逐条核查笔记关键事实并标注"
                + "可信/存疑，写 " + VERIFIED_PATH + "。";
    }

    /**
     * writer 任务简报（纯函数，供单测锁定）。
     *
     * <p>收集策略：writer 携带 web_search + 共享归档（WfdPinRail 同一实例）
     * ——补采即归档、归档即可引用，内容与引用两通道合一。
     * 引用约束的本体是「附录 ⊆ 本会话真实检索过」这一会话级不变量，
     * 与角色无关；wfdPin 同一实例挂两相位。
     *
     * <p>框架先行写作：洞见方法论进 writer 提示，但全部断言仍须 [n]
     * 引用——方法论抬上限，取证纪律保下限。
     *
     * @param topic 调研主题
     * @param verified 已核查笔记全文
     * @return writer 简报全文
     */
    static String writerPrompt(final String topic, final String verified) {
        return "已核查笔记如下：\n" + verified + "\n\n" + topic
                + "\n\n你的角色：writer——依据笔记（含其来源 URL）撰写最终"
                + "报告，写入 " + REPORT_PATH + "，引用协议不变。"
                + "\n\n若笔记素材不足以支撑某主题，可用 web_search 定向补采"
                + "（补采来源自动计入本轮归档，可正常引用）。"
                + "\n\n综合方法（框架先行，取证纪律优先）："
                + "主体分析开篇先用 2-4 句立第一性框架（两类对象在"
                + "结构、成本或治理维度上的本质分野）再展开各主题；"
                + "至少一组'规范与具体实现'分层的对照，禁止把规范优点"
                + "直接说成实现性能的表述；每主题的对比写'差异如何决定"
                + "结果'而非事实罗列；以上全部断言仍须 [n] 引用并遵守"
                + "附录协议——方法不得突破取证纪律。";
    }

    /**
     * 段间传递真源=工件文件（模型终答只是完成声明）。
     *
     * <p>三态分别落日志（不改返回值与控制流）：文件缺失 {@code MISSING} / 存在但 0 字节
     * {@code EMPTY} / 读失败 {@code IOERR}——否则下游只看到一个空串，无法分辨
     * 「writer 没写」与「writer 写了但没写出内容」。
     *
     * @param rel 工件相对路径
     * @return 文件内容（缺失、空文件、或读失败时记日志后返回空串）
     */
    private String phaseOutput(final String rel) {
        java.nio.file.Path p = work.resolve(rel);
        String state = phaseOutputState(p);
        if (!"OK".equals(state)) {
            log("[phaseOutput] " + state + " " + rel);
        }
        if ("MISSING".equals(state) || "IOERR".equals(state)) {
            return "";
        }
        try {
            return java.nio.file.Files.readString(p);
        } catch (java.io.IOException e) {
            log("[phaseOutput] IOERR " + rel + " " + e);
            return "";
        }
    }

    /**
     * 工件三态判定（纯函数，供单测锁定）：{@code MISSING} / {@code EMPTY} / {@code IOERR} / {@code OK}。
     *
     * @param p 工件绝对路径
     * @return 三态字符串
     */
    static String phaseOutputState(final java.nio.file.Path p) {
        if (!java.nio.file.Files.exists(p)) {
            return "MISSING";
        }
        try {
            return java.nio.file.Files.size(p) == 0L ? "EMPTY" : "OK";
        } catch (java.io.IOException e) {
            return "IOERR";
        }
    }

    /**
     * 极简日志（与 {@link #probe} 同款用法，不引入新字段）。
     *
     * @param msg 日志内容
     */
    private static void log(final String msg) {
        java.util.logging.Logger.getLogger(SmartResearch.class.getName()).info(msg);
    }

    /**
     * 单相位执行：装配 fresh agent 并喂简报。模型终答只是完成声明——
     * 段间传递真源是工件文件（见 {@link #phaseOutput}），终答不进数据面。
     *
     * @param role 相位角色
     * @param prompt 简报
     * @param modelOverride 异构模型名（verifier；null 用主模型）
     */
    private void phase(final Role role, final String prompt,
            final String modelOverride) {
        ReActAgent agent = buildRoleAgent(role, modelOverride);
        AgentSessionApi sess = new AgentSession() {
            @Override
            public String getSessionId() {
                return "smart-research-" + System.nanoTime();
            }

            @Override
            public Object getState(final String key) {
                return null;
            }

            @Override
            public void updateState(final Map<String, Object> state) {
                // 最小会话无状态面
            }
        };
        agent.invoke(prompt, sess);
    }

    ReActAgent buildRoleAgent(final Role role,
            final String modelOverride) {
        ReActAgent agent = new ReActAgent(
                AgentCard.builder().name("smart-research-" + role.name()
                        .toLowerCase(java.util.Locale.ROOT)).build());
        configureEngine(agent, role == Role.RESEARCHER);
        wireModel(agent, modelOverride);
        // 装配顺序：先 registerFileTools（清全局工具表、装本次文件工具）
        // 后 suite install（装检索工具）。顺序颠倒会导致清理删掉刚装的内容。
        registerSmartFileTools(agent);
        // researcher 与 writer 都进行真搜索；verifier（可选）保持无采集。
        // 引用约束依靠会话级共享的 URL 归档（WfdPinRail），采集即归档。
        boolean acquires = role == Role.RESEARCHER || role == Role.WRITER;
        // 当 searchApiKey 为 null 时，显式注入模块自持的限流版检索工具。
        // 真实剩余差异：静态计数器口径 + SOURCES_KEY 契约（上游返回面无 URL，
        // 换上游则归档恒空、引用门失效）+ 形状守卫——双前提齐备前副本不可删
        boolean builtinSearch = acquires && searchApiKey != null;
        LoopForestSuite.Builder suite = LoopForestSuite.builder()
                .searchApiKey(builtinSearch ? searchApiKey : null)
                .searchEnabled(builtinSearch)
                // fork 缺省开启且 executor 未配置——桩返回 status:"completed" 的假成功文本
                // （"sub-task not configured"），等于给每个角色挂一个必然骗模型的死工具。
                // 本模块不使用分叉：显式关闭（模型可见面变化记实验证据记录分界）。
                .forkEnabled(false)
                .continuation(true)
                .contextBudget(true);
        if (acquires && !builtinSearch) {
            suite.extraTool(new WikipediaSearchTool());
        }
        installations.add(suite.build().install(agent));
        if (acquires) {
            agent.registerRail(wfdPin);
        }
        // 素材充分性约束通过简报与 rail 执行；不使用运行时完成门。
        agent.registerRail(new SmartResearchRails.MalformedToolCallGuard());
        if (role == Role.WRITER) {
            agent.registerRail(new SmartResearchRails.ResearchCitationVeto(
                    wfdPin, REPORT_PATH));
            agent.registerRail(new SmartResearchRails.CitationFormatGuard(
                    REPORT_PATH));
        }
        return agent;
    }

    private void configureEngine(final ReActAgent agent, final boolean search) {
        if (agent.getConfig() instanceof ReActAgentConfig cfg) {
            cfg.configureMaxIterations(search ? 120 : 60);
            // agent-core 0.1.15+ 的 ReActAgent.getContextEngine() 会比对已应用的配置快照，
            // 就地修改 config 后下一次取引擎即自动重建——不再需要反射重绑私有字段。
            cfg.configureContextEngine(200, 60, false);
        }
    }

    private void wireModel(final ReActAgent agent, final String override) {
        // 单一谓词：override（=verifierModel）非空即走异构凭据——build() 已保证
        // verifier 三参齐全，这里不再第二套判定（旧「三全才异构」会让部分配置静默回落主凭据）
        boolean verifier = override != null;
        String key = verifier ? verifierKey : apiKey;
        String base = verifier ? verifierBase : apiBase;
        String mdl = override != null ? override : model;
        DefaultModelClientFactories.ensureRegistered();
        ModelClientConfig cli = ModelClientConfig.builder()
                .clientId("smart-research-" + System.nanoTime())
                .clientProvider("OpenAI").apiKey(key).apiBase(base)
                .timeout(1200).verifySsl(true).build();
        ModelRequestConfig req = requestConfigFor(mdl, thinkingBudget);
        // Reuse the shared per-call timeout policy for custom model clients as well.
        agent.setLlm(new CallTimeoutModel(
                new com.openjiuwen.agents.reactrails.enforcing
                        .ToolCallingEnforcingModel(cli, req)));
    }

    /**
     * 组装请求配置（纯函数，供单测 mutation-lock）。
     *
     * <p>thinking 开关统一契约：null=厂商默认，0=显式关闭，>0=显式开启。
     * 厂商参数名分歧照实映射：qwen 系用 enable_thinking，其余用 thinking.type。
     *
     * @param mdl 模型名
     * @param budget thinking 开关（null=厂商默认；0=关；&gt;0=开且为 qwen 预算）
     * @return 请求配置
     */
    static ModelRequestConfig requestConfigFor(final String mdl,
            final Integer budget) {
        ModelRequestConfig.ModelRequestConfigBuilder reqB =
                ModelRequestConfig.builder()
                .modelName(mdl).temperature(1.0).topP(1.0)
                .maxTokens(16000);
        if (budget == null) {
            return reqB.build();
        }
        boolean on = budget > 0;
        java.util.Map<String, Object> extra = new java.util.HashMap<>();
        if (mdl != null && mdl.toLowerCase(java.util.Locale.ROOT).contains("qwen")) {
            extra.put("enable_thinking", on);
            if (on) {
                extra.put("thinking_budget", budget);
            }
        } else {
            extra.put("thinking",
                    java.util.Map.of("type", on ? "enabled" : "disabled"));
        }
        reqB.extraFields(extra);
        return reqB.build();
    }

    private void registerSmartFileTools(final ReActAgent agent) {
        // 委托 bench 的 file tools（read/write/list/grep）——同样受
        // first-wins 防线保护
        SmartResearchBridge.registerFileTools(agent, work);
    }

    /**
     * 本轮调研归档的 URL 集（e2e 判定消费——fidelity 的归档基准）。
     *
     * @return 归档 URL 集（不可变视图）
     */
    public Set<String> archivedUrls() {
        return java.util.Collections.unmodifiableSet(wfdPin.urls());
    }

    /**
     * 角色枚举。
     */
    enum Role {RESEARCHER, VERIFIER, WRITER}

    /**
     * 创建 Builder。
     *
     * @return 新 Builder 实例
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * SmartResearch 构造器。
     */
    public static final class Builder {
        private String apiKey;
        private String apiBase;
        private String model;
        private Path work;
        private String searchApiKey;
        private Integer thinkingBudget;
        private String verifierModel;
        private String verifierKey;
        private String verifierBase;

        /**
         * 构造 SmartResearch。
         *
         * @return 装配好的智能体（不可变）
         * @throws IllegalStateException 必填项缺失（apiKey/apiBase/model/work 任一为 null），
         *         或 verifier 部分配置（设了 model 未设 key/base）
         */
        public SmartResearch build() {
            if (apiKey == null || apiBase == null || model == null || work == null) {
                throw new IllegalStateException(
                        "apiKey/apiBase/model/work 必填");
            }
            if ((verifierModel != null && (verifierKey == null || verifierBase == null))
                    || (verifierModel == null && (verifierKey != null || verifierBase != null))) {
                // 与主配置同家法：verifier 三参要么全设要么全不设——部分配置（任何 null 位）
                // 旧实现会照跑 verifier 相位并静默回落主凭据（异构配置名存实亡），
                // 或静默跳过相位丢弃已设的 key/base，fail-fast 拒绝
                throw new IllegalStateException(
                        "verifier 部分配置：model/key/base 必须三参齐全（要么全不设）");
            }
            // searchApiKey 可选：为 null 时改注入本模块自持的限流版
            // WikipediaSearchTool（见 buildRoleAgent 的装配注释）
            return new SmartResearch(this);
        }

        /**
         * 设置模型密钥。
         *
         * @param value API key
         * @return this
         */
        public Builder apiKey(final String value) {
            this.apiKey = value;
            return this;
        }

        /**
         * 设置 API 端点。
         *
         * @param value base URL
         * @return this
         */
        public Builder apiBase(final String value) {
            this.apiBase = value;
            return this;
        }

        /**
         * 设置模型名。
         *
         * @param value model
         * @return this
         */
        public Builder model(final String value) {
            this.model = value;
            return this;
        }

        /**
         * 设置搜索 API key（Zhipu——与 LLM key 是不同服务的 key）。
         *
         * @param value Zhipu 搜索 key
         * @return this
         */
        public Builder searchApiKey(final String value) {
            this.searchApiKey = value;
            return this;
        }

        /**
         * 设置工件根目录。
         *
         * @param value work dir
         * @return this
         */
        public Builder work(final Path value) {
            this.work = value;
            return this;
        }

        /**
         * 设置 thinking 开关与预算——三态语义（见
         * {@link SmartResearch#requestConfigFor}，本方法是其唯一入参来源）：
         * <ul>
         *   <li>{@code null}（缺省）→ 不注入任何 thinking 字段，随厂商默认</li>
         *   <li>{@code 0} → <b>显式关</b> thinking（on/off 对照实验的 off 档）</li>
         *   <li>{@code > 0} → <b>显式开</b>；qwen 系附带 {@code thinking_budget}
         *       上限（防止 thinking 无上限膨胀导致长时间静默）</li>
         * </ul>
         * 参数名按模型名窄启发式选方言（qwen 用 {@code enable_thinking}，其余用
         * {@code thinking.type}）；判错静默无副作用，故「设了」不等于「生效」。
         *
         * @param tokens thinking 开关/上限（null=厂商默认；0=关；&gt;0=开）
         * @return this
         */
        public Builder thinkingBudget(final Integer tokens) {
            this.thinkingBudget = tokens;
            return this;
        }

        /**
         * 设置 verifier 异构模型（可选——不设则两角色）。
         *
         * @param model 模型名
         * @param key API key
         * @param base base URL
         * @return this
         */
        public Builder verifier(final String model, final String key,
                final String base) {
            this.verifierModel = model;
            this.verifierKey = key;
            this.verifierBase = base;
            return this;
        }
    }
}