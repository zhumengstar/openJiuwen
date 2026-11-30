/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import com.openjiuwen.core.singleagent.runbudget.RunBudgetConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.da.plugin.DaPluginTools;
import com.openjiuwen.da.toolcontext.DaServiceTools;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider;

import java.util.Optional;

/**
 * DA 全量初始化产物：单例 Agent、原始 DeepAgentConfig、AgentCard 与装配产物句柄。
 *
 * <p>per-Task 工厂（DaAgentFactory）以原始（未经 HarnessFactory enrich 的）DeepAgentConfig
 * 为模板创建实例；压缩 Rail 不进入 config.rails（避免跨实例共享可变 Rail 状态），
 * 由构建方与工厂分别按 compressionPrompt 新建实例挂载。</p>
 *
 * @since 0.1.1
 */
public class DaInitResult {
    private final DeepAgent deepAgent;
    private final DeepAgentConfig deepAgentConfig;
    private final AgentCard agentCard;
    private final Object agentInstance;
    private final String compressionPrompt;
    private final DaServiceTools serviceTools;
    private final RunBudgetConfig runBudgetConfig;
    private final SkillHubRuntimeProvider skillHub;
    private final DaPluginTools pluginTools;

    /**
     * 构造初始化产物。
     *
     * @param deepAgent 单例 DeepAgent
     * @param deepAgentConfig 原始 DeepAgentConfig（per-Task 模板）
     * @param agentCard 固定 id 的 AgentCard（保证 Redis checkpoint key 稳定）
     * @param agentInstance DeepAgent 内部 Agent 实例（Handler 构造入参）
     * @param compressionPrompt 压缩提示词成品（开关关闭时为 null）
     */
    public DaInitResult(DeepAgent deepAgent, DeepAgentConfig deepAgentConfig, AgentCard agentCard,
            Object agentInstance, String compressionPrompt) {
        this(deepAgent, deepAgentConfig, agentCard, agentInstance, compressionPrompt, DaServiceTools.none());
    }

    /**
     * 构造初始化产物（含服务化工具，per-Task 路径复用同一批工具实例）。
     *
     * @param deepAgent 单例 DeepAgent
     * @param deepAgentConfig 原始 DeepAgentConfig（per-Task 模板）
     * @param agentCard 固定 id 的 AgentCard（保证 Redis checkpoint key 稳定）
     * @param agentInstance DeepAgent 内部 Agent 实例（Handler 构造入参）
     * @param compressionPrompt 压缩提示词成品（开关关闭时为 null）
     * @param serviceTools 服务化工具（工具组服务、知识服务）
     */
    public DaInitResult(DeepAgent deepAgent, DeepAgentConfig deepAgentConfig, AgentCard agentCard,
            Object agentInstance, String compressionPrompt, DaServiceTools serviceTools) {
        this(deepAgent, deepAgentConfig, agentCard, agentInstance, compressionPrompt, serviceTools, null, null);
    }

    /**
     * 构造初始化产物（含弹性预算配置快照、服务化工具与技能中心访问面，per-Task 路径复用同一份）。
     *
     * @param deepAgent 单例 DeepAgent
     * @param deepAgentConfig 原始 DeepAgentConfig（per-Task 模板）
     * @param agentCard 固定 id 的 AgentCard（保证 Redis checkpoint key 稳定）
     * @param agentInstance DeepAgent 内部 Agent 实例（Handler 构造入参）
     * @param compressionPrompt 压缩提示词成品（开关关闭时为 null）
     * @param serviceTools 服务化工具（工具组服务、知识服务）
     * @param runBudgetConfig 弹性预算配置（未生效时为 null；单例与 per-Task 两路径同源挂载）
     * @param skillHub 技能中心访问面（未配置时为 null）
     */
    public DaInitResult(DeepAgent deepAgent, DeepAgentConfig deepAgentConfig, AgentCard agentCard,
            Object agentInstance, String compressionPrompt, DaServiceTools serviceTools,
            RunBudgetConfig runBudgetConfig, SkillHubRuntimeProvider skillHub) {
        this(deepAgent, deepAgentConfig, agentCard, agentInstance, compressionPrompt, serviceTools,
                runBudgetConfig, skillHub, DaPluginTools.none());
    }

    /**
     * 构造初始化产物（含插件工具固定快照，单例与 per-Task 两路径复用）。
     *
     * @param deepAgent 单例 DeepAgent
     * @param deepAgentConfig 原始 DeepAgentConfig（per-Task 模板）
     * @param agentCard 固定 id 的 AgentCard（保证 Redis checkpoint key 稳定）
     * @param agentInstance DeepAgent 内部 Agent 实例（Handler 构造入参）
     * @param compressionPrompt 压缩提示词成品（开关关闭时为 null）
     * @param serviceTools 服务化工具（工具组服务、知识服务）
     * @param runBudgetConfig 弹性预算配置（未生效时为 null；单例与 per-Task 两路径同源挂载）
     * @param skillHub 技能中心访问面（未配置时为 null）
     * @param pluginTools 插件工具与共享运行时
     */
    public DaInitResult(DeepAgent deepAgent, DeepAgentConfig deepAgentConfig, AgentCard agentCard,
            Object agentInstance, String compressionPrompt, DaServiceTools serviceTools,
            RunBudgetConfig runBudgetConfig, SkillHubRuntimeProvider skillHub, DaPluginTools pluginTools) {
        this.deepAgent = deepAgent;
        this.deepAgentConfig = deepAgentConfig;
        this.agentCard = agentCard;
        this.agentInstance = agentInstance;
        this.compressionPrompt = compressionPrompt;
        this.serviceTools = serviceTools;
        this.runBudgetConfig = runBudgetConfig;
        this.skillHub = skillHub;
        this.pluginTools = pluginTools;
    }

    /**
     * 技能中心访问面（skill_hub_search / skill_hub_install 用；未配置时为 null）。
     *
     * @return 技能中心访问面
     */
    public SkillHubRuntimeProvider getSkillHub() {
        return skillHub;
    }

    /**
     * 弹性预算配置快照（单例装配时裁决，per-Task 工厂同源复用）。
     *
     * @return 预算配置（未生效为空）
     */
    public Optional<RunBudgetConfig> getRunBudgetConfig() {
        return Optional.ofNullable(runBudgetConfig);
    }

    /**
     * 服务化工具（工具组服务、知识服务）。
     *
     * @return 服务化工具集合
     */
    public DaServiceTools getServiceTools() {
        return serviceTools;
    }

    /**
     * 插件工具与共享运行时（单例和 per-Task 复用同一快照）。
     *
     * @return 插件工具集
     */
    public DaPluginTools getPluginTools() {
        return pluginTools;
    }

    /**
     * 单例 DeepAgent。
     *
     * @return DeepAgent 实例
     */
    public DeepAgent getDeepAgent() {
        return deepAgent;
    }

    /**
     * 原始 DeepAgentConfig。
     *
     * @return 配置模板
     */
    public DeepAgentConfig getDeepAgentConfig() {
        return deepAgentConfig;
    }

    /**
     * AgentCard。
     *
     * @return 卡片
     */
    public AgentCard getAgentCard() {
        return agentCard;
    }

    /**
     * DeepAgent 内部 Agent 实例。
     *
     * @return Agent 实例
     */
    public Object getAgentInstance() {
        return agentInstance;
    }

    /**
     * 压缩提示词成品。
     *
     * @return 成品字符串；装配线关闭时为 {@link Optional#empty()}
     */
    public Optional<String> getCompressionPrompt() {
        return Optional.ofNullable(compressionPrompt);
    }
}
