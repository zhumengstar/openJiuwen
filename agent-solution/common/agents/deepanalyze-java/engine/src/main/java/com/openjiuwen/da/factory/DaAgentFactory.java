/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.factory;

import com.openjiuwen.agents.reactrails.observability.ReactRailsObservability;
import com.openjiuwen.agents.reactrails.toolkit.DialogueSnapshotRail;
import com.openjiuwen.agents.reactrails.toolkit.NonStreamingToolEventsRail;
import com.openjiuwen.agents.reactrails.toolkit.ToolMessageOrderRail;
import com.openjiuwen.agents.reactrails.toolkit.TransientModelRetryRail;
import com.openjiuwen.agents.reactrails.toolkit.UnknownToolRail;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.runbudget.RunBudgetConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.da.assembly.compression.DaCompressionPromptRail;
import com.openjiuwen.da.budget.DaRunBudgetWirer;
import com.openjiuwen.da.compat.TodoProgressRail;
import com.openjiuwen.da.config.DaInitResult;
import com.openjiuwen.da.handler.DaSessionMemoryRail;
import com.openjiuwen.da.loopguard.DaLoopGuardRail;
import com.openjiuwen.da.loopguard.EmptySearchHintRail;
import com.openjiuwen.da.skill.DaSkillMaterializer;
import com.openjiuwen.da.toolcontext.DaToolContextRail;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.prompts.tools.TaskToolPromptToolProviders;
import com.openjiuwen.harness.rails.subagent.SubagentRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.subagents.SubAgentConfig;
import com.openjiuwen.harness.tools.subagent.TaskTool;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * DA per-Task Agent 工厂（DFX-002 并发模式）。
 *
 * <p>以原始（未经 HarnessFactory enrich 的）DeepAgentConfig 为模板创建 DeepAgent 实例；
 * 压缩 Rail 按 DaInitResult 中的装配成品为每个实例新建（不跨实例共享可变 Rail 状态）。
 * 循环收敛护栏（DaLoopGuardRail）同样按实例新建挂载——per-Task 实例不走
 * DaEngineConfiguration 的单例装配路径，护栏不在此挂载则执行期完全不生效。</p>
 *
 * <p>V1 线程纪律（EDP 先例）：create() 经 ReentrantLock 串行——HarnessFactory.createDeepAgent()
 * 与 DeepAgent.ensureInitialized() 写全局 Runner.resourceMgr() 的 HashMap（非线程安全）；
 * Agent 执行（模型调用、工具调用）在锁外全并行。</p>
 *
 * @since 0.1.1
 */
public class DaAgentFactory implements AgentFactory {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaAgentFactory.class);

    private final DaInitResult initResult;
    private final AgentCard agentCard;
    private final DeepAgentConfig deepAgentConfig;
    private final boolean isLoopGuardEnabled;
    private final boolean isWorkflowEnabled;
    private final com.openjiuwen.da.workflow.DaWorkflowRunner workflowRunner;
    private final com.openjiuwen.da.workflow.DaTaskBoard taskBoard;
    private final java.util.function.Function<String, String> workflowDelegate;
    private final com.openjiuwen.da.config.DaProperties daPropertiesForKb;

    private final java.util.function.UnaryOperator<com.openjiuwen.da.tools.env.SessionOutputChannel> channelDecorator;

    private final com.openjiuwen.da.ownstore.DaAgentSkillStore skillStore;

    private final org.springframework.beans.factory.ObjectProvider
            <DaSkillMaterializer> materializers;
    private final Lock creationLock = new ReentrantLock();

    /** 待办清单按会话跟踪，各 per-Task agent 共用一个实例（同一会话的任务前后接续）。 */
    private final TodoProgressRail todoProgressRail = new TodoProgressRail();

    /**
     * 构造工厂。
     *
     * @param initResult 单例初始化产物（含共享配置与装配成品）
     * @param isLoopGuardEnabled 循环收敛护栏开关（DaLoopGuardRail 挂载门控）
     * @param isWorkflowEnabled workflow_run 挂载开关（1030 §二.7 三件套首件）
     * @param workflowRunner 工作流执行器
     * @param taskBoard 委托任务板（共享单例）
     * @param workflowDelegate delegate_task 执行体（goal → 产物）
     * @param daPropertiesForKb 嵌入工具与请求级工具上下文配置消费面
     * @param channelDecorator 输出通道装饰器（报告落库，FEAT-069；恒等则无）
     * @param skillStore agent_skills 仓储（Hub 安装直写；null 不直写）
     * @param materializers 技能物化器 provider（Hub 装载登记标记）
     */
    public DaAgentFactory(DaInitResult initResult, boolean isLoopGuardEnabled,
            boolean isWorkflowEnabled, com.openjiuwen.da.workflow.DaWorkflowRunner workflowRunner,
            com.openjiuwen.da.workflow.DaTaskBoard taskBoard,
            java.util.function.Function<String, String> workflowDelegate,
            com.openjiuwen.da.config.DaProperties daPropertiesForKb,
            java.util.function.UnaryOperator<com.openjiuwen.da.tools.env.SessionOutputChannel> channelDecorator,
            com.openjiuwen.da.ownstore.DaAgentSkillStore skillStore,
            org.springframework.beans.factory.ObjectProvider<DaSkillMaterializer> materializers) {
        this.initResult = initResult;
        this.agentCard = initResult.getAgentCard();
        this.deepAgentConfig = initResult.getDeepAgentConfig();
        this.isLoopGuardEnabled = isLoopGuardEnabled;
        this.isWorkflowEnabled = isWorkflowEnabled;
        this.workflowRunner = workflowRunner;
        this.taskBoard = taskBoard;
        this.workflowDelegate = workflowDelegate;
        this.daPropertiesForKb = daPropertiesForKb;
        this.channelDecorator = channelDecorator;
        this.skillStore = skillStore;
        this.materializers = materializers;
    }

    /**
     * 创建 per-Task Agent 实例（锁内串行）。
     *
     * @return 初始化完成的 DeepAgent 实例
     */
    @Override
    public Object create() {
        creationLock.lock();
        try {
            LOGGER.info("DaAgentFactory creating per-Task DeepAgent agentId={}", agentCard.getId());
            return createAgent();
        } finally {
            creationLock.unlock();
        }
    }

    /**
     * 销毁 per-Task Agent 实例。
     *
     * @param agent 待销毁实例
     */
    @Override
    public void destroy(Object agent) {
        if (agent instanceof DeepAgent deepAgent) {
            LOGGER.info("DaAgentFactory destroying DeepAgent agentId={}", agentCard.getId());
            deepAgent.destroy();
        }
    }

    private DeepAgent createAgent() {
        DeepAgent agent = HarnessFactory.createDeepAgent(agentCard, deepAgentConfig, null);
        boolean isInitialized = false;
        try {
            agent.ensureInitialized();
            keepRunningOnToolError(agent.getAgent());
            Object mountedCompression = mountCompressionRoute(agent);
            LOGGER.debug("compression route mounted: {}", mountedCompression.getClass().getSimpleName());
            ReactRailsObservability.install(agent.getAgent());
            registerSharedRails(agent, todoProgressRail, initResult.getRunBudgetConfig());
            agent.getAgent().registerRail(new com.openjiuwen.da.toolcontext.DaRuntimeConfigRail());
            if (isLoopGuardEnabled) {
                agent.getAgent().registerRail(new DaLoopGuardRail());
            }
            if (isWorkflowEnabled) {
                com.openjiuwen.da.workflow.DaWorkflowTools.attach(agent, workflowRunner, taskBoard, workflowDelegate,
                        com.openjiuwen.da.tools.DaEmbeddedTools.resolveBaseRoot(agent, daPropertiesForKb));
            }
            com.openjiuwen.da.tools.DaEmbeddedTools.attachIfEnabled(daPropertiesForKb, agent,
                    deepAgentConfig.getSysOperation(),
                    new com.openjiuwen.da.tools.DaEmbeddedTools.DataPlaneAttachments(
                            channelDecorator, skillStore, materializers.getIfAvailable(), initResult.getSkillHub()));
            initResult.getServiceTools().attach(agent);
            com.openjiuwen.da.tools.DaProgressiveTools.attachIfEnabled(daPropertiesForKb.getProgressiveTool(), agent);
            initResult.getPluginTools().attach(agent);
            registerPluginTaskTool(agent);
            com.openjiuwen.da.config.DaProperties.ToolContext toolContext = daPropertiesForKb.getToolContext();
            if (toolContext.isEnabled()) {
                agent.getAgent().registerRail(new DaToolContextRail(Set.copyOf(toolContext.getConditionalTools()),
                        Set.copyOf(toolContext.getWebTools())));
                agent.getAgent().registerRail(new com.openjiuwen.da.toolcontext.DaReservedArgsRail());
            }
            isInitialized = true;
        } finally {
            if (!isInitialized) {
                agent.destroy();
            }
        }
        return agent;
    }

    /**
     * 给实际父 Agent 注册独立的 task_tool；没有子 Agent 时不暴露委派入口。
     *
     * @param parent 实际执行委派的父 Agent
     */
    public static void registerPluginTaskTool(final DeepAgent parent) {
        if (parent.getSubagents().isEmpty()) {
            return;
        }
        String language = parent.deepConfig().getLanguage();
        String availableAgents = buildAvailableAgentsDescription(parent);
        TaskToolPromptToolProviders.TaskMetadataProvider metadata =
                new TaskToolPromptToolProviders.TaskMetadataProvider();
        for (Tool tool : TaskTool.createTaskTool(parent, availableAgents, language)) {
            tool.getCard().setId(parent.getOwnerToken() + "_task_tool");
            tool.getCard().setDescription(metadata.getDescription(language)
                    .replace("{available_agents}", availableAgents));
            tool.getCard().setInputParams(metadata.getInputParams(language));
            parent.registerHarnessTool(tool);
        }
    }

    private static String buildAvailableAgentsDescription(final DeepAgent parent) {
        SubagentRail canonical = new SubagentRail();
        List<String> descriptions = new ArrayList<>();
        for (Object subagent : parent.getSubagents().values()) {
            if (subagent instanceof SubAgentConfig config) {
                descriptions.add(describePluginSubagent(config));
            } else {
                descriptions.add(canonical.buildAvailableAgentsDescription(List.of(subagent)));
            }
        }
        return String.join("\n", descriptions);
    }

    private static String describePluginSubagent(final SubAgentConfig config) {
        String name = config.getAgentCard() == null ? DeepAgentConfig.GENERAL_PURPOSE_AGENT_NAME
                : config.getAgentCard().getName();
        String description = config.getAgentCard() == null || config.getAgentCard().getDescription() == null
                ? "DeepAgent instance" : config.getAgentCard().getDescription();
        return "- " + name + ": " + description + " (Tools: " + resolvedToolNames(config) + ")";
    }

    private static String resolvedToolNames(final SubAgentConfig config) {
        List<String> names = new ArrayList<>();
        for (Object candidate : config.getTools()) {
            if (candidate instanceof Tool tool && tool.getCard() != null && tool.getCard().getName() != null) {
                names.add(tool.getCard().getName());
            }
        }
        return names.isEmpty() ? "All tools" : String.join(", ", names);
    }

    /**
     * 压缩面三态互斥挂载（与单例路径 DaEngineConfiguration.attachCompressionRail
     * 同一优先级）：structured 开启挂结构化处理器路线；否则装配线有成品挂成品、
     * 无成品挂 core 原生 preset。
     *
     * <p>包私有并返回挂载产物是给同包测试的观察缝（三态互斥在 per-Task 路径的回归锁）。</p>
     *
     * @param agent per-Task 新建实例
     * @return 挂载的 rail（结构化/原生 preset 为 ContextProcessorRail，装配成品为 DaCompressionPromptRail）
     */
    com.openjiuwen.core.singleagent.rail.AgentRail mountCompressionRoute(DeepAgent agent) {
        com.openjiuwen.da.config.DaProperties.Compression compression = daPropertiesForKb.getCompression();
        com.openjiuwen.da.config.DaProperties.Compression.Structured structured = compression.getStructured();
        if (structured.isEnabled()) {
            if (initResult.getCompressionPrompt().isPresent()) {
                LOGGER.warn("structured compression enabled, assembled compression prompt ignored");
            }
            return DaCompressionPromptRail.installStructured(agent,
                    new DaCompressionPromptRail.StructuredCompactSettings(structured.getTriggerTotalTokens(),
                            structured.getCompressionCallMaxTokens(), structured.getMessagesToKeep(),
                            structured.getIdentifierLimit(), structured.getMinMiddleRetentionRatio()),
                    compression.isEnableReload());
        }
        Optional<String> assembledPrompt = initResult.getCompressionPrompt();
        if (assembledPrompt.isPresent()) {
            return DaCompressionPromptRail.install(agent, assembledPrompt.get(), compression.isEnableReload());
        }
        return DaCompressionPromptRail.installNativePreset(agent, compression.isEnableReload());
    }

    /**
     * 单例与 per-Task 两条装配路径共用的 rail，两边按同一顺序挂载。
     *
     * @param agent 目标 agent
     * @param todoProgressRail 待办进度 rail（per-Task 路径各实例共用一个）
     * @param runBudget 紧跟会话记忆 rail 挂的预算 rail（单例路径已紧跟压缩 rail 挂过，传空）
     */
    public static void registerSharedRails(final DeepAgent agent, final TodoProgressRail todoProgressRail,
            final Optional<RunBudgetConfig> runBudget) {
        ReActAgent core = agent.getAgent();
        core.registerRail(new UnknownToolRail());
        core.registerRail(new EmptySearchHintRail());
        core.registerRail(todoProgressRail);
        core.registerRail(new DaSessionMemoryRail());
        runBudget.ifPresent(budget -> DaRunBudgetWirer.registerRail(core, budget));
        core.registerRail(new NonStreamingToolEventsRail());
        core.registerRail(new DialogueSnapshotRail());
        core.registerRail(new ToolMessageOrderRail());
        // 模型调用在收到任何响应前因连接已断而失败时重试（core 把它算作不可重试，整轮失败）
        core.registerRail(new TransientModelRetryRail());
    }

    /**
     * 工具报错交回模型处理、不结束整轮（core 缺省任一工具抛错即强制收尾，整轮失败、用户收不到回答）。
     *
     * @param core core agent
     */
    public static void keepRunningOnToolError(Object core) {
        if (core instanceof com.openjiuwen.core.singleagent.agents.ReActAgent reactAgent
                && reactAgent.getConfig() instanceof com.openjiuwen.core.singleagent.agents.ReActAgentConfig config) {
            config.setShouldFailTaskOnToolError(false);
        }
    }
}
