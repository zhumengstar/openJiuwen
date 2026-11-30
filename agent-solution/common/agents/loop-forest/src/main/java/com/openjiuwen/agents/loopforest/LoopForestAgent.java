/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest;

import com.openjiuwen.agents.reactrails.loopforest.LoopForestSuite;
import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.agents.reactrails.loopforest.rail.BudgetRail;
import com.openjiuwen.agents.reactrails.loopforest.rail.GraphLoopRails;
import com.openjiuwen.agents.reactrails.loopforest.verification.ConvergenceEvaluator;
import com.openjiuwen.agents.reactrails.loopforest.verification.VetoContract;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;

/**
 * 循环森林统一入口——组合 {@link ReActAgent} 与全套外置纪律（build() 得到骨架装配（Veto/Convergence/Budget 按参数逐层激活））。
 *
 * <p>内置的"踩过的坑"（bench 调试实证，新宿主不再踩）：
 * <ul>
 *   <li>{@link SteeringProvisionRail} 必挂——String 分支 invoke 下
 *       pushSteering 静默失效（agent-core issue 材料，缺陷 #1）</li>
 *   <li>挂载分工（4-lens 轮⑥ F5 声明）：graph 四层句柄依赖的 rail 进
 *       GraphLoopRails.registerOnto（RunLifecycle/Veto/Convergence）；单 agent
 *       循环层的可选能力在本 Builder（Budget/ReAnchor/ContextBudget/Continuation）。
 *       ReAnchorRail 例外：消费 forest+orchestrator 但挂 Builder——因 GoalContract
 *       与 VetoContract 分属两配置面（Builder vs GraphLoopConfig）</li>
 *   <li>轮窗抬升——默认 defaultWindowRoundNum=10 在第 11 次调用裁掉任务陈述
 *       （configureContextEngine(200, 60, false)，4-lens 裁决实证的盲飞起点）</li>
 *   <li>思考模型 maxTokens 默认 16000——8000 烧穿实证（thinking token 计入配额）</li>
 * </ul>
 *
 * <p>最小用法：
 * <pre>
 * LoopForestAgent agent = LoopForestAgent.builder()
 *         .apiKey(key).apiBase(base).model("deepseek-v4-flash")
 *         .build();
 * Object result = agent.invoke(task);
 * </pre>
 *
 * <p>机器配重（1.3 复现实验结论）：弱地板模型（如 qwen3.7-flash）吃不到
 * 重锚收益——机器配重按模型档位（接线 deferred，见 S2-OUTCOME）。
 *
 * @since 2026-08
 */
public final class LoopForestAgent {
    private ReActAgent host;  // 构造期唯一赋值（G.MET.01 拆段致去 final）

    /** 构建期模型客户端配置（经下方包私有访问器暴露——装配测试断言 verifySsl 双向用，R4 M1）。 */
    private ModelClientConfig modelClientConfig;  // 构造期唯一赋值（同上）
    private final GraphLoopRails.RegistrationSummary graph;
    private final BudgetRail budget;
    private final com.openjiuwen.agents.reactrails.loopforest.reanchor.ReAnchorRail reAnchor;
    private final com.openjiuwen.agents.reactrails.loopforest.reanchor.ContinuationRail continuationRail;
    private final com.openjiuwen.agents.reactrails.loopforest.rail.TokenGovernorRail tokenGovernor;
    private final com.openjiuwen.agents.reactrails.loopforest.verification.CompletionGateRail completionGate;

    private LoopForestAgent(Builder b) {
        configureHost(b);

        LoopForestSuite.Builder suite = LoopForestSuite.builder()
                .searchBackend(b.searchBackend)
                .searchApiKey(b.searchApiKey)
                .executor(b.executor)
                .contract(b.contract)
                .evaluator(b.evaluator)
                .budget(b.budgetWidth, b.budgetForks, b.budgetTokens)
                .goalContract(b.goalContract)
                .contextBudget(b.contextBudget)
                .governorCapTokens(b.governorCapTokens)
                .continuation(b.continuation)
                .searchEnabled(b.searchEnabled)
                .forkEnabled(b.forkEnabled);
        if (b.completionVerifierToolName != null) {
            suite.completionGate(b.completionVerifierToolName, b.completionSuccessResultKey,
                    b.completionArtifactPath);
        }
        if (b.rejectionMessage != null) {
            suite.rejectionMessage(b.rejectionMessage);
        }
        b.extraTools.forEach(suite::extraTool);
        LoopForestSuite.Installation installed = suite.build().install(host);
        this.graph = installed.graph();
        this.budget = installed.budget();
        this.reAnchor = installed.reAnchor();
        this.tokenGovernor = installed.tokenGovernor();
        this.continuationRail = installed.continuation();
        this.completionGate = installed.completionGate();
    }

    /**
     * 宿主构造与配置（G.MET.01 治本——构造器拆段）。
     *
     * @param b 装配参数
     */
    private void configureHost(Builder b) {
        DefaultModelClientFactories.ensureRegistered();
        this.host = new ReActAgent(AgentCard.builder()
                .name(b.agentName).build());
        this.modelClientConfig = ModelClientConfig.builder()
                .clientId("loop-forest-" + System.nanoTime())
                .clientProvider("OpenAI")
                .apiKey(b.apiKey).apiBase(b.apiBase).verifySsl(!b.insecureSsl)
                .timeout(b.timeoutSeconds)
                .build();
        var cli = this.modelClientConfig;
        var req = ModelRequestConfig.builder()
                .modelName(b.model)
                .temperature(b.temperature)
                .topP(0.95)
                .maxTokens(b.maxTokens)
                .build();
        ReActAgentConfig cfg = ReActAgentConfig.builder().build();
        cfg.configureMaxIterations(b.maxIterations);
        cfg.configureContextEngine(200, 60, false);
        // ReActAgent 构造时会快照 ContextEngineConfig。必须传入新的 config
        // 调用 configure，才能触发公开 API 中的 ContextEngine 重建逻辑。
        host.configure(cfg);
        host.setLlm(new com.openjiuwen.agents.reactrails.enforcing.ToolCallingEnforcingModel(cli, req));
    }

    /**
     * 构建期模型客户端配置（装配测试断言 verifySsl 双向用——R4 M1）。
     *
     * @return 构建期注入的模型客户端配置（构造器无条件初始化，永非 null）
     */
    ModelClientConfig modelClientConfig() {
        return modelClientConfig;
    }

    /**
     * 委托宿主 invoke（String 分支——steering 已由内置治本 rail 保障）。
     *
     * <p><b>身份断点</b>：此重载不携带身份（Session=null，conversation_id 缺省）——
     * 服务化/多用户形态请用 {@link #invoke(Map)}。
     *
     * @param task 任务文本
     * @return 终态结果
     */
    public Object invoke(String task) {
        return host.invoke(task, null);
    }

    /**
     * 流式入口（C2：大上下文政权推荐路径——SSE 流式下早 token 即活性证据，
     * 对抗固定总超时的"健康慢被误杀"；实验验证的流式实践，多批次
     * governor 各批全量实证）。要求非空 Session（invoke 容忍 null 但 stream
     * 不容忍——引擎 toAgentSession 约束）。
     *
     * <p>CacheSafeParams 纪律（跨实例 cache 命中四要素）：
     * 跨代理实例/阶段边界想命中 prompt cache，以下参数必须逐字节一致——
     * <ul>
     *   <li>模型名（不同模型 cache 域独立）</li>
     *   <li>系统提示（SYSTEM_TEXT 全文）</li>
     *   <li>工具集与顺序（工具 schema 序列化进前缀——增删/换序=cache key 漂移）</li>
     *   <li>消息前缀（阶段 2 的首条 user 不同是必然的——但 system+tools 前缀
     *       一致即可保住这部分 cache）</li>
     * </ul>
     * 双阶段装配（bench v2a8c 形态）phase2 追加工具集会破坏 tools 前缀一致性
     * ——cache 损失由 cache_tok_max/cache2_tok_max 遥测量化（A9a）。
     *
     * @param task 任务语句
     * @param session 会话（非空）
     * @return 拼接后的最终输出
     */
    public Object invokeStreaming(String task,
            AgentSessionApi session) {
        StringBuilder joined = new StringBuilder();
        java.util.Iterator<?> chunks = host.stream(task, session,
                java.util.List.of(com.openjiuwen.core.session.stream.StreamMode.OUTPUT));
        chunks.forEachRemaining(c -> {
            Object payload = c instanceof com.openjiuwen.core.session.stream.OutputSchema os
                    ? os.getPayload() : c;
            joined.append(String.valueOf(payload));
        });
        return joined.toString();
    }

    /**
     * 委托宿主 invoke（Map 分支——身份贯通重载，2026-08-30 补断点）。
     *
     * <p>身份字段（conversation_id/user_id/space_id/tenant_id）经 Map 输入进入
     * ReActAgent 的 queryPayload——rail 侧可经 ctx 读到（runnerSession→resolveAgentSessionId
     * 的会话身份优先级链在此接通）。LoopRunContext 演进后 run 键控将消费这些字段。
     *
     * @param inputs 任务输入（query 必填；conversation_id/user_id/space_id/tenant_id 可选身份键）
     * @return 终态结果
     */
    public Object invoke(java.util.Map<String, Object> inputs) {
        return host.invoke(inputs, null);
    }

    /**
     * 森林句柄（分支查询/树导航）。
     *
     * @return 森林注册摘要
     */
    public GraphLoopRails.RegistrationSummary graph() {
        return graph;
    }

    /**
     * 重锚 rail 句柄（goalContract 配置时非空——遥测/断言消费）。
     *
     * @return 重锚 rail；未配置为 null
     */
    public com.openjiuwen.agents.reactrails.loopforest.reanchor.ReAnchorRail reAnchor() {
        return reAnchor;
    }

    /**
     * Token 总督 rail 句柄（contextBudget 开启时非空——A2 起的默认上下文管理）。
     *
     * @return 总督 rail；未开启为 null
     */
    public com.openjiuwen.agents.reactrails.loopforest.rail.TokenGovernorRail tokenGovernor() {
        return tokenGovernor;
    }

    /**
     * 续跑 rail 句柄（continuation 开启时非空）。
     *
     * @return 续跑 rail；未开启为 null
     */
    public com.openjiuwen.agents.reactrails.loopforest.reanchor.ContinuationRail continuationRail() {
        return continuationRail;
    }

    /**
     * 完成门 rail 句柄（completionGate 配置时非空）。
     *
     * @return 完成门 rail；未配置为 null
     */
    public com.openjiuwen.agents.reactrails.loopforest.verification.CompletionGateRail completionGate() {
        return completionGate;
    }

    /**
     * 预算 rail 句柄（budget 配置时非 null——token/fork 遥测消费）。
     *
     * @return BudgetRail 实例；未配置为 null
     */
    public BudgetRail budget() {
        return budget;
    }

    /**
     * 构造器。
     *
     * @return Builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /** Builder——必填 apiKey/apiBase/model，其余有默认。 */
    public static final class Builder {
        private String apiKey;
        private String apiBase;
        private String model;
        private String agentName = "loop-forest";

        // 行业默认 1.0（执行多样性=脱坑能力）（推理档模型建议不压温）；执行多样性=脱坑能力
        private double temperature = 1.0;

        private int maxTokens = 16000;      // thinking 烧穿实证的默认

        // C2（reverse-audit-round2）：300→600——PEV 实证绝对帽 + 交接文档
        // "大上下文政权下 790s 撞墙"教训；流式入口（invokeStreaming）+ 引擎级
        // idle 语义属 agent-core 面（D1 上报候选），仓内先修可修面。
        private double timeoutSeconds = 600;

        private int maxIterations = 36;     // 工具预算校准值

        private String searchApiKey;
        private LoopForestSuite.BuiltinSearchBackend searchBackend = LoopForestSuite.BuiltinSearchBackend.NONE;
        private final java.util.List<com.openjiuwen.core.foundation.tool.Tool> extraTools =
                new java.util.ArrayList<>();
        private SubAgentExecutor executor;
        private VetoContract contract;
        private ConvergenceEvaluator evaluator;
        private String rejectionMessage;
        private int budgetWidth;
        private int budgetForks = 5;
        private long budgetTokens;

        /** SSL 证书校验开关（终态 4-lens R4 M1：默认校验开启对齐 agent-core——
         * 自签代理场景须显式 opt-in，不得静默敞开 MITM 面）。 */
        private boolean insecureSsl = false;
        private com.openjiuwen.agents.reactrails.loopforest.reanchor.GoalContract goalContract;
        private boolean continuation = false;

        private boolean contextBudget = false;

        /** 总督 token 上限（contextBudget(true) 时生效；缺省 200k=实验体制档）。 */
        private long governorCapTokens = 200_000L;
        private boolean searchEnabled;
        private boolean forkEnabled = true;
        private String completionVerifierToolName;
        private String completionSuccessResultKey;
        private String completionArtifactPath;

        /**
         * LLM API key（必填）。
         *
         * @param v LLM API key
         * @return this
         */
        public Builder apiKey(String v) {
            this.apiKey = v;
            return this;
        }

        /**
         * LLM API base（必填）。
         *
         * @param v LLM API base
         * @return this
         */
        public Builder apiBase(String v) {
            this.apiBase = v;
            return this;
        }

        /**
         * 模型名（必填）。
         *
         * @param v 模型名
         * @return this
         */
        public Builder model(String v) {
            this.model = v;
            return this;
        }

        /**
         * agent 卡名（默认 loop-forest）。
         *
         * @param v agent 卡名
         * @return this
         */
        public Builder agentName(String v) {
            this.agentName = v;
            return this;
        }

        /**
         * 温度（默认 0.2）。
         *
         * @param v 温度
         * @return this
         */
        public Builder temperature(double v) {
            this.temperature = v;
            return this;
        }

        /**
         * 智谱搜索 key；设置后显式选择 Zhipu 搜索后端。
         *
         * @param v 智谱搜索 key
         * @return this
         */
        public Builder searchApiKey(String v) {
            this.searchApiKey = v;
            if (v != null && !v.isBlank()) {
                this.searchBackend = LoopForestSuite.BuiltinSearchBackend.ZHIPU;
                this.searchEnabled = true;
            }
            return this;
        }

        /**
         * Selects a built-in search backend explicitly.
         *
         * @param v search backend
         * @return this builder
         */
        public Builder searchBackend(LoopForestSuite.BuiltinSearchBackend v) {
            this.searchBackend = java.util.Objects.requireNonNull(v, "searchBackend");
            this.searchEnabled = v != LoopForestSuite.BuiltinSearchBackend.NONE;
            return this;
        }

        /**
         * 控制是否安装已显式选择的内置 web_search 工具（默认关闭）。
         *
         * @param v 是否安装
         * @return this
         */
        public Builder searchEnabled(boolean v) {
            this.searchEnabled = v;
            return this;
        }

        /**
         * 控制是否安装内置 fork_subtask 工具（默认开启）。
         *
         * @param v 是否安装
         * @return this
         */
        public Builder forkEnabled(boolean v) {
            this.forkEnabled = v;
            return this;
        }

        /**
         * 关闭内置搜索和分叉工具，只保留外部工具及治理 rail。
         *
         * @return this
         */
        public Builder withoutBuiltinTools() {
            this.searchEnabled = false;
            this.searchBackend = LoopForestSuite.BuiltinSearchBackend.NONE;
            this.forkEnabled = false;
            return this;
        }

        /**
         * 额外工具（文件语料类任务通道——搜索后端之外的工具面，如
         * list_dir/read_file/grep；构建时与搜索工具同款双注册：
         * ability card + resourceMgr）。
         *
         * @param t 工具实例
         * @return this
         */
        public Builder extraTool(com.openjiuwen.core.foundation.tool.Tool t) {
            this.extraTools.add(java.util.Objects.requireNonNull(t, "tool"));
            return this;
        }

        /**
         * HTTP 超时秒数（慢思考模型如 qwen reasoning 单轮可超默认 300s）。
         *
         * @param v 超时秒数
         * @return this
         */
        public Builder timeoutSeconds(double v) {
            this.timeoutSeconds = v;
            return this;
        }

        /**
         * 分叉执行器（不设 → 占位）。
         *
         * @param v 分叉执行器
         * @return this
         */
        public Builder executor(SubAgentExecutor v) {
            this.executor = v;
            return this;
        }

        /**
         * 写入契约（不设 → 不启用 Veto）。
         *
         * @param v 写入契约
         * @return this
         */
        public Builder contract(VetoContract v) {
            this.contract = v;
            return this;
        }

        /**
         * 收敛评估器（不设 → 无终态归因）。
         *
         * @param v 收敛评估器
         * @return this
         */
        public Builder evaluator(ConvergenceEvaluator v) {
            this.evaluator = v;
            return this;
        }

        /**
         * 预算三维（width&gt;0 启用 BudgetRail）。
         *
         * @param width 预算宽度
         * @param forks 分叉数上限
         * @param tokens token 配额——<b>预留未接线</b>（recordTokens 尚无生产调用方，
         *                见 closing doc 表 A 项 3 deferred；接线前设值不产生 token 拒绝）
         * @return this
         */
        public Builder budget(int width, int forks, long tokens) {
            this.budgetWidth = width;
            this.budgetForks = forks;
            this.budgetTokens = tokens;

            return this;
        }

        /**
         * 自签代理场景显式关闭 SSL 证书校验（默认 false=校验开启——终态 4-lens R4 M1 治本：
         * 此前无条件 verifySsl(false) 使整条 LLM 传输通道对 MITM 敞开）。
         *
         * @param v true=跳过证书校验（仅自签环境；公网端点禁用）
         * @return this
         */
        public Builder insecureSsl(boolean v) {
            this.insecureSsl = v;
            return this;
        }

        /**
         * 目标契约（非空即挂 ReAnchorRail：每轮 goal_signal + drift 重锚 + 回滚栈）。
         *
         * @param v 目标契约
         * @return this
         */
        public Builder goalContract(com.openjiuwen.agents.reactrails.loopforest.reanchor.GoalContract v) {
            this.goalContract = v;
            return this;
        }

        /**
         * 迭代预算（配重定律档位：t1=36 紧档，实验校准默认值；t4=120 宽档——
         * S2 判定表 t4 反转提示宽预算下墓碑无增益，goalContract 的 tombstoneOn
         * 应随档联动：紧档开、宽档关）。
         *
         * @param v 最大迭代轮数（默认 36）
         * @return this
         */
        public Builder iterations(int v) {
            this.maxIterations = v;
            return this;
        }

        /**
         * 总督 token 上限（contextBudget(true) 生效；缺省 200_000=实验体制档，
         * 大于模型窗时总督惰性无害）。
         *
         * @param v token 上限
         * @return this
         */
        public Builder governorCapTokens(long v) {
            if (v <= 0) {
                throw new IllegalArgumentException("governorCapTokens 须为正: " + v);
            }
            this.governorCapTokens = v;
            return this;
        }

        /**
         * 上下文预算开关（true 挂 TokenGovernorRail：纯实测触发/计数政策级联/
         * 墓碑占位——governor 为唯一上下文管理形态）。
         *
         * @param v 是否开启（默认 false）
         * @return this
         */
        public Builder contextBudget(boolean v) {
            this.contextBudget = v;
            return this;
        }

        /**
         * 续跑开关（true 挂 ContinuationRail：中途文本轮不终止——文本意图兜底）。
         *
         * @param v 开关（默认 false）
         * @return this
         */
        public Builder continuation(boolean v) {
            this.continuation = v;
            return this;
        }

        /**
         * 配置确定性验证成功后的单次完成引导。
         *
         * @param verifierToolName 验证工具名
         * @param successResultKey 成功布尔字段名
         * @param artifactPath     最终工件路径
         * @return this
         */
        public Builder completionGate(String verifierToolName, String successResultKey,
                String artifactPath) {
            this.completionVerifierToolName = verifierToolName;
            this.completionSuccessResultKey = successResultKey;
            this.completionArtifactPath = artifactPath;
            return this;
        }

        /**
         * 构建（一次性完成全部装配）。
         *
         * @return 就绪的 LoopForestAgent
         */
        public LoopForestAgent build() {
            if (apiKey == null || apiBase == null || model == null) {
                throw new IllegalStateException("apiKey/apiBase/model 必填");
            }
            return new LoopForestAgent(this);
        }
    }
}