/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import com.openjiuwen.agents.orchestration.ActivityAwareExecutor;
import com.openjiuwen.agents.orchestration.BlueprintResult;
import com.openjiuwen.agents.orchestration.BlueprintScheduler;
import com.openjiuwen.agents.orchestration.BlueprintSpec;
import com.openjiuwen.agents.orchestration.MemberActivity;
import com.openjiuwen.agents.orchestration.MemberActivityRail;
import com.openjiuwen.agents.orchestration.MemberAgentEquipment;
import com.openjiuwen.agents.orchestration.MemberSpec;
import com.openjiuwen.agents.orchestration.OutputArchive;
import com.openjiuwen.agents.orchestration.ReActAgentMember;
import com.openjiuwen.agents.orchestration.RunTranscripts;
import com.openjiuwen.agents.orchestration.SkillSubAgents;
import com.openjiuwen.agents.orchestration.TeamBlueprints;
import com.openjiuwen.agents.reactrails.enforcing.ToolCallingEnforcingModel;
import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.da.assembly.sysprompt.SubagentPromptCatalog;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextHolder;
import com.openjiuwen.da.toolcontext.DaToolContextRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Function;

/**
 * DA 工作流执行器——把编排引擎接进宿主模型配置（1030 §二.7 三件套的执行面）。
 *
 * <p>职责边界：图纸装载（fail-fast）→ 按成员绑定执行体 → 调度器照图执行。
 * 成员执行体经 {@code memberFactory} 注入：生产走 {@link #defaultMemberFactory(DaProperties)}
 * （每成员一 ReActAgent，模型面取宿主 backend 配置）；测试注入确定性桩。</p>
 *
 * <p>运行态按 DA 会话分区：每次运行一棵独立轨迹森林，登记在执行器自持的
 * {@link RunTranscripts}（按会话分区，r1、r2… 编号，subagent_transcript / workflow_status 的查询面）——
 * 编排调度器总把步骤挂到森林第一个根下，共用一棵森林时后续运行全混进第一次运行的根里；
 * 消息区为自持单例，收件箱按会话分区（send_message 写入、调度器 subGoal 投影时 drain 消费，两端同源）。
 * 每个步骤登记一份成员活动记录（收到的完整输入、送达的消息、工具调用与结果），subagent_transcript 按分支查；
 * 运行与成员的进度以 workflow_event 写进发起任务的 SSE（{@link DaWorkflowEvents}）。
 * 成员代理的采样参数与 maxTokens 由 model map 可选键单源供值（temperature/top_p/max_tokens，
 * 缺席回落 0.3/4000，非法值告警回落——见 {@link #memberRequestConfig}）。</p>
 *
 * @since 0.1.3
 */
public final class DaWorkflowRunner {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaWorkflowRunner.class);

    /** workflow_run 单次运行的缺省工具超时（秒）。 */
    static final int DEFAULT_RUN_TIMEOUT_SECONDS = 1800;

    /** 成员与委托执行体可用的只读工具（资源管理器里已注册的才挂；实例与主 agent 共用）。 */
    static final List<String> MEMBER_TOOLS = List.of("read_file", "grep", "glob", "list_files", "notebook_read",
            "kb_search", "doc_grep", "expand", "web_search", "wikipedia", "wiki_browse", "scholar_search", "pdf_read",
            "run_sql");

    // 委托子任务 16 轮常常做不完：与复杂度估算的中档建议轮次对齐
    private static final int MEMBER_MAX_ITERATIONS = 30;

    /** 技能子 agent 输出原样回传的上限（字），超出落盘到会话目录 skill-runs/ 并只回传开头。 */
    private static final int SKILL_INLINE_CHARS = 6000;

    private static final SubagentPromptCatalog MEMBER_PROMPTS =
            new SubagentPromptCatalog(new org.springframework.core.io.DefaultResourceLoader());

    private final Function<MemberSpec, SubAgentExecutor> memberFactory;
    private final int parallelism;
    private final int runTimeoutSeconds;

    private final RunTranscripts transcripts = new RunTranscripts();

    private final SendMessageTool sendMessage = new SendMessageTool(this::memberStates);

    /**
     * 构造执行器。
     *
     * @param memberFactory 成员执行体工厂（memberId 声明 → 执行体）
     * @param parallelism 并行层最大并发
     */
    public DaWorkflowRunner(final Function<MemberSpec, SubAgentExecutor> memberFactory, final int parallelism) {
        this(memberFactory, parallelism, DEFAULT_RUN_TIMEOUT_SECONDS);
    }

    /**
     * 构造执行器（指定单次运行的工具超时）。
     *
     * @param memberFactory 成员执行体工厂（memberId 声明 → 执行体）
     * @param parallelism 并行层最大并发
     * @param runTimeoutSeconds workflow_run 单次运行的工具超时（秒）
     */
    public DaWorkflowRunner(final Function<MemberSpec, SubAgentExecutor> memberFactory, final int parallelism,
            final int runTimeoutSeconds) {
        this.memberFactory = Objects.requireNonNull(memberFactory, "memberFactory");
        if (parallelism < 1) {
            throw new IllegalArgumentException("parallelism must be >= 1, got " + parallelism);
        }
        this.parallelism = parallelism;
        this.runTimeoutSeconds = Math.max(1, runTimeoutSeconds);
    }

    /**
     * workflow_run 单次运行的工具超时（秒）。
     *
     * @return 超时秒数
     */
    public int getRunTimeoutSeconds() {
        return runTimeoutSeconds;
    }

    /**
     * 运行记录（执行器自持单例——每次运行一棵独立森林，按会话分区；
     * subagent_transcript / workflow_status 绑定此实例查询）。
     *
     * @return 运行记录（与调度器写入面同源）
     */
    public RunTranscripts getTranscripts() {
        return transcripts;
    }

    /**
     * 宿主级消息区（执行器自持单例；send_message 工具写入、调度器投影时
     * drain 消费——同一实例保证两端同源）。
     *
     * @return 消息工具实例（与调度器消费面同源）
     */
    public SendMessageTool getSendMessage() {
        return sendMessage;
    }

    /**
     * 照图执行（装载 fail-fast——坏图纸直接抛，不静默降级）。
     *
     * <p>SSE 事件纪律：workflowStart 已发出则 complete 必发出——catch 面内
     * （图纸异常/状态异常/参数异常/空指针——装载、绑定、调度期的可预期失败族）
     * 补发 failed 并原样上抛；catch 面外逃逸（其他运行时异常/Error）经 finally
     * 兜底同样补发 failed（finally 判定实现，不 catch RuntimeException，不触
     * 门禁 G.ERR.02——转测评审 #33 V2 口径）。totalDuration 为真实耗时而非占位。
     * 成员绑定期为每个成员预建消息收件箱（{@link SendMessageTool#registerMember}），
     * 保证广播可达全员；本会话的待投广播交给这次运行的每个成员，运行成功完成才销账，失败或被取消时留给下一次运行
     * （{@link SendMessageTool#handBroadcastsToRun}）。</p>
     *
     * <p>起止事件照旧发到推送总线 {@code workflow:{id}}（前端拿到 id 前订阅不了）；同时连同逐成员事件以
     * workflow_event 写进发起任务自己的 SSE（{@link DaWorkflowEvents}），运行期间前端即可看到成员进度。</p>
     *
     * @param blueprintYaml 图纸 YAML 全文
     * @param question 原始问题（根输入）
     * @return 运行回执（workflowId + 蓝图结果 + 真实耗时）
     */
    public DaWorkflowRunOutcome run(final String blueprintYaml, final String question) {
        return run(com.openjiuwen.agents.orchestration.BlueprintLoader.load(blueprintYaml), question);
    }

    /**
     * 照已装载的图纸执行（原版入参编译出的图纸、动态模板走这里），事件与轨迹口径同 {@link #run(String, String)}。
     *
     * @param spec 图纸规格
     * @param question 原始问题（根输入）
     * @return 运行回执
     */
    public DaWorkflowRunOutcome run(final BlueprintSpec spec, final String question) {
        String workflowId = "wf-" + System.nanoTime();
        long startNanos = System.nanoTime();
        // 会话键在工具线程上取：调度器在自己的线程池里回调消息消费面，那里取不到会话
        String owner = DaOrchestrationScope.currentKey();
        RunTranscripts.Run trace = transcripts.begin(owner, workflowId, question);
        DaWorkflowEvents events = DaWorkflowEvents.start(owner, workflowId,
                new DaWorkflowEvents.StartInfo(spec.id(), modeOf(spec), question, spec.members().size()));
        boolean completeSent = false;
        try {
            java.util.Map<String, SubAgentExecutor> bindings = new java.util.LinkedHashMap<>();
            for (MemberSpec member : spec.members()) {
                sendMessage.registerMember(owner, member.id());
                bindings.put(member.id(), memberFactory.apply(member));
            }
            java.util.List<WorkflowMessage> broadcasts = sendMessage.handBroadcastsToRun(owner,
                    java.util.List.copyOf(bindings.keySet()));
            BlueprintResult result;
            try (BlueprintScheduler scheduler = new BlueprintScheduler(trace.forest(), parallelism,
                    memberId -> sendMessage.drain(owner, memberId, workflowId).stream()
                            .map(WorkflowMessage::content).toList(), trace.observer(spec, events.listener()))) {
                result = scheduler.execute(spec, bindings, question == null ? "" : question);
            }
            sendMessage.settleBroadcasts(owner, broadcasts);
            trace.finish("completed", result.stepOutcomes().size());
            long durationMs = java.time.Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
            events.complete("completed", durationMs, result.stepOutcomes().size());
            completeSent = true;
            return new DaWorkflowRunOutcome(workflowId, result, durationMs, trace.prefix());
        } catch (com.openjiuwen.agents.orchestration.BlueprintException
                | IllegalStateException | IllegalArgumentException | NullPointerException ex) {
            trace.finish("failed", 0);
            long durationMs = java.time.Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
            events.complete("failed", durationMs, 0);
            completeSent = true;
            throw ex;
        } finally {
            if (!completeSent) {
                // catch 面外逃逸兜底(转测评审 #33 V2):start 已发出则 complete 必发——
                // finally 判定实现,不 catch RuntimeException,不触门禁 G.ERR.02
                trace.finish("failed", 0);
                long durationMs = java.time.Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
                events.complete("failed", durationMs, 0);
            }
        }
    }

    /**
     * 生产成员工厂——每成员一 ReActAgent，模型面取宿主 backend。
     *
     * @param properties DA 宿主配置（model.backend / model.model）
     * @return 成员工厂
     */
    public static Function<MemberSpec, SubAgentExecutor> defaultMemberFactory(final DaProperties properties) {
        return member -> memberExecutor(properties, member.id(), memberPrompt(member.id()), MEMBER_TOOLS, true);
    }

    /**
     * 单成员执行体（delegate_task 的生产执行面复用同一模型口径；后台委托，只在发起方会话被取消时停止）。
     *
     * @param properties DA 宿主配置
     * @param memberId 成员 id（agent 命名用）
     * @return 执行体
     */
    public static ActivityAwareExecutor memberExecutor(final DaProperties properties, final String memberId) {
        return memberExecutor(properties, memberId, memberPrompt(memberId), MEMBER_TOOLS, false);
    }

    // 发起方会话在工具线程上取（成员在调度器线程池里执行，那里取不到）；取不到会话时不挂工具，避免越过会话隔离。
    // 成员在下一次调模型前检查发起方：被取消即停；isTiedToCallerTask 时发起方任务结束（注销）也停
    static ActivityAwareExecutor memberExecutor(final DaProperties properties, final String memberId,
            final String prompt, final List<String> tools, final boolean isTiedToCallerTask) {
        ReActAgent agent = buildMemberAgent(properties, memberId);
        Optional<DaToolContext> caller = DaToolContextHolder.get();
        List<String> scoped = caller.map(context -> scopedTools(tools, context, properties.getToolContext()))
                .orElse(List.of());
        MemberAgentEquipment.equip(agent, prompt, scoped, MEMBER_MAX_ITERATIONS,
                () -> caller.map(context -> isTiedToCallerTask ? !DaToolContextRegistry.isActive(context)
                        : DaToolContextRegistry.isCancelled(context.sessionId())).orElse(false));
        com.openjiuwen.da.factory.DaAgentFactory.keepRunningOnToolError(agent);
        return (userInput, subGoal, activity) -> runMember(agent, caller, ReActAgentMember.memberInput(userInput,
                subGoal), activity);
    }

    // 成员工具按发起方会话范围收敛（同 DaToolContextRail）：成员是独立 ReActAgent，否则联网关闭后仍会调 web_search
    static List<String> scopedTools(final List<String> tools, final DaToolContext context,
            final DaProperties.ToolContext toolContext) {
        return tools.stream()
                .filter(tool -> context.webSearch() || !toolContext.getWebTools().contains(tool))
                .filter(tool -> context.hasKbScope() || !toolContext.getConditionalTools().contains(tool))
                .toList();
    }

    /**
     * skill_invoke 的 sub_agent / fork 执行面：与工作流成员同一模型口径与只读工具（技能声明的工具取交集），
     * 提示词 = 成员基础提示词 + 技能指导段；长输出落盘到会话目录 skill-runs/。
     *
     * @param properties DA 宿主配置
     * @param baseRoot 工作区基础根
     * @return 技能子 agent 执行面
     */
    public static com.openjiuwen.da.tools.DaSkillTools.SubAgentRunner skillRunner(final DaProperties properties,
            final java.nio.file.Path baseRoot) {
        return (guidance, declaredTools, task, archiveName) -> {
            List<String> tools = SkillSubAgents.toolsFor(declaredTools, MEMBER_TOOLS);
            SubAgentExecutor executor = memberExecutor(properties, "skill", memberPrompt("skill") + "\n\n" + guidance,
                    tools, true);
            return DaToolContextRegistry.awaitUnlessCancelled(() -> executor.execute("", task)).map(output -> {
                Map<String, Object> data = new java.util.LinkedHashMap<>(OutputArchive.view(output,
                        com.openjiuwen.da.tools.DaSessionWorkspace.effectiveRoot(baseRoot),
                        "skill-runs/" + archiveName + ".md", SKILL_INLINE_CHARS, false));
                data.put("tools", tools);
                data.put("unavailable_tools", SkillSubAgents.unavailableTools(declaredTools, MEMBER_TOOLS));
                return data;
            });
        };
    }

    // 成员用独立会话 id 调用，并把该 id 登记为发起方会话的别名：core 在工具线程里按会话 id 解析，
    // 成员的工具因此落到发起方的会话目录与请求头；带活动记录时按该 id 绑定（成员的工具调用记进去）
    static String runMember(final ReActAgent agent, final Optional<DaToolContext> caller, final String input,
            final MemberActivity activity) {
        String conversationId = caller.map(DaToolContext::sessionId).orElse("da-workflow") + "#member-"
                + java.util.UUID.randomUUID();
        caller.ifPresent(context -> DaToolContextRegistry.registerAlias(conversationId, context));
        try {
            Object result = MemberActivityRail.observe(conversationId, activity,
                    () -> agent.invoke(Map.of("query", input, "conversation_id", conversationId), null));
            Object output = result instanceof Map<?, ?> envelope && envelope.containsKey("output")
                    ? envelope.get("output") : result;
            return output == null ? "" : String.valueOf(output);
        } finally {
            DaToolContextRegistry.unregister(conversationId);
        }
    }

    // 按成员 id 选子 agent 角色提示词（检索 / 核验 / 汇编 / 协调）
    static String roleOf(final String memberId) {
        String id = memberId == null ? "" : memberId.toLowerCase(Locale.ROOT);
        if (id.matches(".*(verif|valid|check|review|audit).*")) {
            return "verify";
        }
        if (id.matches(".*(writ|compil|report|summar|synth).*")) {
            return "compile";
        }
        return id.matches(".*(coord|plan|lead).*") ? "coordinator" : "explore";
    }

    private static String memberPrompt(final String memberId) {
        try {
            return MEMBER_PROMPTS.assemble(roleOf(memberId), java.time.LocalDate.now());
        } catch (com.openjiuwen.da.assembly.DaAssetException ex) {
            return "";
        }
    }

    /**
     * delegate_task 的生产委托函数（两处装配路径共用单点）。goal 即完整任务文本，
     * 只走 subGoal 位、userInput 恒空串——{@code execute(goal, goal)} 会让
     * {@link ReActAgentMember} 把同一文本以 [user input] 段重复一遍（评审修复）。
     * 每调用新建执行体，防跨委托任务的会话态串扰。
     *
     * @param properties DA 宿主配置
     * @return 委托函数（goal → 产物文本；带活动记录调用时记执行体的工具调用）
     */
    public static Delegate delegateExecutor(final DaProperties properties) {
        Objects.requireNonNull(properties, "properties");
        return (goal, activity) -> delegateContract(memberExecutor(properties, "delegate"), goal, activity);
    }

    // delegate 输入契约单点（包级可见供契约 UT）：userInput 恒空串,goal 全量走
    // subGoal 位。
    static String delegateContract(final SubAgentExecutor executor, final String goal) {
        return executor.execute("", goal);
    }

    static String delegateContract(final ActivityAwareExecutor executor, final String goal,
            final MemberActivity activity) {
        return executor.execute("", goal, activity);
    }

    /**
     * delegate_task 的委托函数：goal → 产物文本；可带执行体的活动记录（{@link DelegateTaskTool} 传入）。
     */
    @FunctionalInterface
    public interface Delegate extends Function<String, String> {
        /**
         * 执行委托并把执行体的工具调用记进活动记录。
         *
         * @param goal 完整任务文本
         * @param activity 活动记录（null：不记）
         * @return 产物文本
         */
        String apply(String goal, MemberActivity activity);

        @Override
        default String apply(final String goal) {
            return apply(goal, null);
        }
    }

    /**
     * 前端显示的模式名（原版 DA 口径）：原版入参编译出的图纸 id 为 team-&lt;mode&gt;，模板按图纸类型映射。
     *
     * @param spec 图纸
     * @return pipeline / graph / council / parallel / single
     */
    static String modeOf(final BlueprintSpec spec) {
        String prefix = "team-";
        if (spec.id() != null && spec.id().startsWith(prefix)
                && TeamBlueprints.MODES.contains(spec.id().substring(prefix.length()))) {
            return spec.id().substring(prefix.length());
        }
        return switch (spec.type()) {
            case PIPELINE -> "pipeline";
            case DAG -> "graph";
            case SINGLE -> "single";
            default -> "parallel";
        };
    }

    // send_message 回执用：本会话各成员最近一次运行的状态（成员 id → {state, workflow_id}）
    private Map<String, Map<String, Object>> memberStates(final String owner) {
        Map<String, Map<String, Object>> states = new java.util.LinkedHashMap<>();
        for (RunTranscripts.Run run : transcripts.runsOf(owner)) {
            for (MemberActivity activity : run.activities()) {
                states.put(activity.memberId(), Map.of("state", activity.status(), "workflow_id", run.workflowId()));
            }
        }
        return states;
    }

    private static ReActAgent buildMemberAgent(final DaProperties properties, final String memberId) {
        DefaultModelClientFactories.ensureRegistered();
        java.util.Map<String, Object> backend = properties.getModel().getBackend();
        String baseUrl = String.valueOf(backend.getOrDefault("base_url", backend.get("api_base")));
        var cliCfg = com.openjiuwen.core.foundation.llm.schema.ModelClientConfig.builder()
                .clientId("da-workflow-" + memberId + "-" + System.nanoTime())
                .clientProvider(String.valueOf(backend.get("client_provider")))
                .apiKey(String.valueOf(backend.get("api_key")))
                .apiBase(baseUrl)
                .verifySsl(false)
                .timeout(properties.getWorkflow().getMemberTimeoutSeconds())
                .maxRetries(0)
                .build();
        // 采样参数单源（deepanalyze.model.model.*）：temperature/top_p/max_tokens 在场即用，
        // 缺席保持既有缺省——对采样参数有硬约束的端点（如仅收 temperature=1）经 model map
        // 配置即可兼容，成员工厂不再私设字面量（此前成员与探针测试各自为政的值漂移面）
        var reqCfg = memberRequestConfig(properties.getModel().getModel());
        ReActAgent agent =
                new ReActAgent(com.openjiuwen.core.singleagent.schema.AgentCard.builder()
                        .name("da-workflow-" + memberId).build());
        agent.setLlm(new ToolCallingEnforcingModel(cliCfg, reqCfg));
        // maxRetries(0) 只为不让超时翻倍；连接已断、还没收到任何响应的失败仍重试
        agent.registerRail(new com.openjiuwen.agents.reactrails.toolkit.TransientModelRetryRail());
        return agent;
    }

    /**
     * 读取 model map 的可选数值键（采样参数单源的解析面：有限数值的 Number 与可解析为有限
     * 数值的 CharSequence 返回数值，缺席返回空，非有限/非法非空值告警后返回空——非有限数值
     * 覆盖 YAML 载入的 .nan/.inf，Number 分支与文本分支同口径）。
     *
     * @param model model 配置 map
     * @param key 键名（snake_case，与 backend 键形态一致）
     * @param fallback 调用方实际使用的缺省值（仅用于告警）
     * @return 数值（缺席或非法值为空）
     */
    static OptionalDouble samplingDouble(final Map<String, Object> model, final String key,
            final double fallback) {
        Object value = model.get(key);
        if (value == null) {
            return OptionalDouble.empty();
        }
        if (value instanceof Number number) {
            if (!Double.isFinite(number.doubleValue())) {
                warnInvalidSampling(key, value, fallback);
                return OptionalDouble.empty();
            }
            return OptionalDouble.of(number.doubleValue());
        }
        if (value instanceof CharSequence text) {
            double parsed;
            try {
                parsed = Double.parseDouble(text.toString().trim());
            } catch (NumberFormatException ex) {
                warnInvalidSampling(key, value, fallback);
                return OptionalDouble.empty();
            }
            if (!Double.isFinite(parsed)) {
                warnInvalidSampling(key, value, fallback);
                return OptionalDouble.empty();
            }
            return OptionalDouble.of(parsed);
        }
        warnInvalidSampling(key, value, fallback);
        return OptionalDouble.empty();
    }

    /**
     * 读取 model map 的可选整型键（有限数值的 Number 与可解析为有限数值的 CharSequence 在场
     * 即用，缺席静默回落，非有限/非法非空值告警后回落缺省值）。
     *
     * @param model model 配置 map
     * @param key 键名
     * @param fallback 缺省值
     * @return 整值
     */
    static int samplingInt(final Map<String, Object> model, final String key, final int fallback) {
        Object value = model.get(key);
        if (value == null) {
            return fallback;
        }
        Number number;
        if (value instanceof Number numeric) {
            if (!Double.isFinite(numeric.doubleValue())) {
                warnInvalidSampling(key, value, fallback);
                return fallback;
            }
            number = numeric;
        } else if (value instanceof CharSequence text) {
            try {
                number = Double.valueOf(text.toString().trim());
            } catch (NumberFormatException ex) {
                warnInvalidSampling(key, value, fallback);
                return fallback;
            }
            if (!Double.isFinite(number.doubleValue())) {
                warnInvalidSampling(key, value, fallback);
                return fallback;
            }
        } else {
            warnInvalidSampling(key, value, fallback);
            return fallback;
        }
        if (number.doubleValue() != number.intValue()) {
            LOGGER.debug(
                    "model map key {} = {} truncated to int {}", key, number, number.intValue());
        }
        return number.intValue();
    }

    private static void warnInvalidSampling(final String key, final Object value, final Number fallback) {
        LOGGER.warn("model map key={} value={} type={} is invalid; using fallback={}",
                key, value, value.getClass().getName(), fallback);
    }

    /**
     * 成员工厂的模型请求配置（采样参数单源的接线面）：model map 可选键
     * temperature/top_p/max_tokens 在场即用（缺席回落 0.3/4000；top_p 缺席显式回落 builder
     * 同值缺省 0.1——core 的 topP 为原始 double，请求构造恒携带 top_p，设与不设线上等值）。
     * 数值域守卫（域外告警并回落缺省，与非法文本同口径）：temperature ≥ 0、top_p ∈ (0,1]、
     * max_tokens &gt; 0。包级可见＝工厂消费与测试直锁的同一单点（测试锁解析与缺省口径；
     * 工厂消费边由代码评审守）。
     *
     * @param model model 配置 map
     * @return 模型请求配置
     */
    static ModelRequestConfig memberRequestConfig(final Map<String, Object> model) {
        int maxTokens = samplingInt(model, "max_tokens", 4000);
        if (maxTokens <= 0) {
            warnInvalidSampling("max_tokens", model.get("max_tokens"), 4000);
            maxTokens = 4000;
        }
        double temperature = samplingDouble(model, "temperature", 0.3).orElse(0.3);
        if (temperature < 0) {
            warnInvalidSampling("temperature", model.get("temperature"), 0.3);
            temperature = 0.3;
        }
        double topPFallback = ModelRequestConfig.builder().build().getTopP();
        OptionalDouble rawTopP = samplingDouble(model, "top_p", topPFallback);
        double topP = rawTopP.orElse(topPFallback);
        if (rawTopP.isPresent() && (topP <= 0 || topP > 1)) {
            warnInvalidSampling("top_p", model.get("top_p"), topPFallback);
            topP = topPFallback;
        }
        return ModelRequestConfig.builder()
                .modelName(String.valueOf(model.get("model")))
                .maxTokens(maxTokens)
                .temperature(temperature)
                .topP(topP)
                .build();
    }
}
