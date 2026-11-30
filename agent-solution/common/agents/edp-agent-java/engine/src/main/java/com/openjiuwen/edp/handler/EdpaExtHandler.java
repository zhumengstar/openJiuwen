/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.handler;

import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayTargetResolver;
import com.openjiuwen.edp.assembly.WorkspaceAccessValidator;
import com.openjiuwen.edp.channel.ToolDataChannel;
import com.openjiuwen.edp.config.ActRuleConfig;
import com.openjiuwen.edp.config.EdpConfig;
import com.openjiuwen.edp.config.DeepAgentProperties;
import com.openjiuwen.edp.config.EdpConfigValidator;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;
import com.openjiuwen.edp.config.EdpaTodolist;
import com.openjiuwen.edp.config.GovernanceConfig;
import com.openjiuwen.edp.config.GovernanceConfigLoader;
import com.openjiuwen.edp.config.EdpaRedisAccess;
import com.openjiuwen.edp.config.InstanceConfigMerger;
import com.openjiuwen.edp.config.SandboxFallbackPolicy;
import com.openjiuwen.edp.config.SysScriptsConfig;
import com.openjiuwen.edp.enhancer.EdpaAgentEnhancer;
import com.openjiuwen.edp.lifecycle.EdpSandboxLifecycleHook;
import com.openjiuwen.edp.sandbox.SandboxInstanceSupport;
import com.openjiuwen.edp.sandbox.SandboxWorkspaceRegistry;
import com.openjiuwen.edp.stream.PlanrulePromptBuilder;
import com.openjiuwen.edp.stream.SkillScriptsCollector;
import com.openjiuwen.core.multitenant.TenantContext;
import com.openjiuwen.core.multitenant.TenantContextHolder;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.ContainerScope;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxIsolationConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.core.sysop.sandbox.SandboxClient;
import com.openjiuwen.core.sysop.sandbox.SandboxRegistryBootstrap;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.tools.TodoStorageFactory;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.ExtFailureCodes;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.ext.skill.SkillDirectoryBridge;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * EDPAgent 运行时适配器（标准化改造版）。
 *
 * <p>继承 {@link JiuwenCoreAgentExtHandler}，接入 agent-runtime-java 的 A2A 执行链路，
 * 并自动获得 RemoteA2aToolInstaller 的远程工具注入能力。
 * 远端 versatile-agent 通过 application.yml 的 openjiuwen.service.a2a.remote-agents 声明，
 * 框架自动注入 RemoteA2aInterruptRail，LLM 调用 versatile-agent 工具时触发 a2a_delegate 中断，
 * 由 A2AEnabledServeOrchestrator + RemoteInvocationBatchCoordinator 接管远端调用与续传。</p>
 *
 * <p>核心变化（标准化改造）：</p>
 * <ul>
 *     <li>使用 {@link EdpaSpringBootConfig}（合并了原 EdpAgentProperties）统一获取所有配置。</li>
 *     <li>model/versatile/mcpsse 配置从 EdpaSpringBootConfig 嵌套结构获取。</li>
 *     <li>调用完整10参数版 {@link EdpaAgentEnhancer#enhance}，
 *         包含 EdpaTodoRail/EdpaEventRail/ScriptsRail/EdpaToolRegistry 等全部业务增强。</li>
 *     <li>恢复 {@link EdpConfigValidator#validateModelConfig} 校验（Phase 1注释掉的）。
 *         versatile.url 校验已废弃（改用 A2A remote-agents）。</li>
 *     <li>Versatile 委派与续传改为标准 A2A 协议栈：VersatileDelegateRail 构造 a2a_delegate 中断，
 *         A2AEnabledServeOrchestrator 接管远端调用与续传，不再使用 VersatileInterruptRail / VersatilePassthroughBuffer / 自造续流分支。</li>
 * </ul>
 *
 * <p><b>排查指引（现场联调 / 问题定界定位）：</b></p>
 * <pre>
 *   grep "[EDP-LLM-EMPTY]"      → 快速定位 LLM 空 answer
 *   grep "[EDP-LLM-CONFIG]"     → 验证 LLM model/sampling 配置覆盖
 *   grep "[EDPA-DIAG]"          → 事件发射诊断 + 续流结果
 *   grep "[EDP-SANDBOX]"        → 沙箱初始化/执行诊断
 *   grep "EdpaExtHandler streamQuery" → 请求入口
 *   grep "RemoteA2aToolInstaller"     → 远端 A2A 工具自动注入
 * </pre>
 *
 * @since 2024-01-01
 *
 */

public class EdpaExtHandler extends JiuwenCoreAgentExtHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger(EdpaExtHandler.class);
    private static final java.util.Set<Object> TOOL_EVENT_EXECUTIONS = java.util.Collections.newSetFromMap(
            new java.util.IdentityHashMap<>());

    /**
     * ThreadLocal 携带当次请求的 original_body（metadata["body"]），
     * 在 streamQuery()/query() 入口设置，buildSkillInput() 阶段读取，
     * 绕过 session.state 避免 checkpointer recover() 的 setState() 覆盖。
     */
    private static final ThreadLocal<Object> ORIGINAL_BODY_HOLDER = new ThreadLocal<>();

    private final ThreadLocal<Object> toolEventExecution = new ThreadLocal<>();

    /**
     * DeepAgent 外观对象
     */
    private DeepAgent deepAgent;

    /**
     * EDPAgent 专有配置
     */
    private EdpConfig edpConfig;

    /**
     * Governance 配置
     */
    private GovernanceConfig governanceConfig;

    /**
     * EDPAgent Spring Boot 配置（合并版，含 model/versatile/mcpsse）
     */
    private EdpaSpringBootConfig springBootConfig;

    /**
     * 活动场景目录的绝对路径
     */
    private Path scenarioHomePath;

    /**
     * 多实例模式标记（单实例 false）。
     * 由 {@link com.openjiuwen.edp.assembly.EdpaMultiInstanceAssembler} 装配后调用
     * {@link #markMultiInstance()} 设置；四入口（query/streamQuery/prepareTask/completeTask）
     * 以此 gate 决定是否 bind/clear TenantContext。
     */
    private volatile boolean multiInstance;

    /** 当前实例工作空间路径（多实例模式从 InitResult.deepAgentConfig 获取，用于运行期路径校验） */
    private String instanceWorkspacePath;

    public EdpaExtHandler(Object agentInstance) {
        super(agentInstance != null ? agentInstance : new Object());
    }

    /**
     * Mark this handler as multi-instance mode.
     * Called by the assembler after {@code handler.applyInitResult()}.
     */
    public void markMultiInstance() {
        this.multiInstance = true;
    }

    /**
     * 绑定当前 handler 的实例名到 TenantContextHolder（多实例模式）。
     * FEAT-042 §4.2.3：四入口在 multiInstance=true 时调用，finally 中 clearCurrentTenant()。
     * 实例名取自 {@code deepAgent.getCard().getId()}（装配期 AgentCard.builder().id(instanceName)）。
     */
    private void bindInstanceTenantContext() {
        if (this.deepAgent != null && this.deepAgent.getCard() != null) {
            String instanceName = this.deepAgent.getCard().getId();
            TenantContext ctx = TenantContext.builder().tenantId(instanceName).build();
            TenantContextHolder.setCurrentTenant(ctx);
            LOGGER.debug("[EDPA-MULTI] bound tenant context: instanceName={}", instanceName);
        }
    }

    /**
     * performInit() 返回的初始化产物容器。
     *
     */

    public static class InitResult {
        /**
         * DeepAgent 内部 Agent 实例
         */
        private Object agentInstance;

        /**
         * DeepAgent 外观对象
         */
        private DeepAgent deepAgent;

        /**
         * 原始 DeepAgentConfig（未经 HarnessFactory enrich 的版本）。
         * per-Task 工厂必须使用该版本创建 agent，避免复用 enrich 后
         * 固化在 config 中的 rail/tool 实例。
         */
        private DeepAgentConfig deepAgentConfig;

        /**
         * EDPAgent 专有配置
         */
        private EdpConfig edpConfig;

        /**
         * Governance 配置
         */
        private GovernanceConfig governanceConfig;

        /**
         * EDPAgent Spring Boot 配置
         */
        private EdpaSpringBootConfig springBootConfig;

        /**
         * 活动场景目录的绝对路径
         */
        private Path scenarioHomePath;

        /**
         * SysOperation 双模式门面（sandbox.enabled=true 时非 null）。
         */
        private SysOperation sysOperation;

        /**
         * 沙箱网关配置（sandbox.enabled=true 时非 null）。
         */
        private SandboxGatewayConfig sandboxGatewayConfig;

        /**
         * 治理装饰 SandboxClient（需求2路径，sandboxClientFactory != null 时非 null）。
         */
        private SandboxClient decoratedSandboxClient;

        /**
         * 统一沙箱降级策略（sandbox.enabled=true 时非 null）。
         */
        private SandboxFallbackPolicy fallbackPolicy;

        /**
         * 沙箱工作区注册表（sandbox.enabled=true 时非 null）。
         */
        private SandboxWorkspaceRegistry workspaceRegistry;

        private Path skillsDir;

        private SysScriptsConfig sysScriptsConfig;

        /**
         * 网关目标解析器（edpa.agent.a2a-gateway.enabled=true 时注入，null 表示关闭开关）。
         */
        private EdpaA2aGatewayTargetResolver gatewayTargetResolver;

        /**
         * Gets the agent instance.
         *
         * @return the result
         */
        public Object getAgentInstance() {
            return agentInstance;
        }

        /**
         * Sets the agent instance.
         *
         * @param agentInstance the agentInstance value
         */
        public void setAgentInstance(Object agentInstance) {
            this.agentInstance = agentInstance;
        }

        /**
         * Gets the deep agent.
         *
         * @return the result
         */
        public DeepAgent getDeepAgent() {
            return deepAgent;
        }

        /**
         * Sets the deep agent.
         *
         * @param deepAgent the deepAgent value
         */
        public void setDeepAgent(DeepAgent deepAgent) {
            this.deepAgent = deepAgent;
        }

        /**
         * Gets the original deep agent config.
         *
         * @return the result
         */
        public DeepAgentConfig getDeepAgentConfig() {
            return deepAgentConfig;
        }

        /**
         * Sets the original deep agent config.
         *
         * @param deepAgentConfig the deepAgentConfig value
         */
        public void setDeepAgentConfig(DeepAgentConfig deepAgentConfig) {
            this.deepAgentConfig = deepAgentConfig;
        }

        public EdpaA2aGatewayTargetResolver getGatewayTargetResolver() {
            return gatewayTargetResolver;
        }

        public void setGatewayTargetResolver(EdpaA2aGatewayTargetResolver gatewayTargetResolver) {
            this.gatewayTargetResolver = gatewayTargetResolver;
        }

        /**
         * Gets the edp config.
         *
         * @return the result
         */
        public EdpConfig getEdpConfig() {
            return edpConfig;
        }

        /**
         * Sets the edp config.
         *
         * @param edpConfig the edpConfig value
         */
        public void setEdpConfig(EdpConfig edpConfig) {
            this.edpConfig = edpConfig;
        }

        /**
         * Gets the governance config.
         *
         * @return the result
         */
        public GovernanceConfig getGovernanceConfig() {
            return governanceConfig;
        }

        /**
         * Sets the governance config.
         *
         * @param governanceConfig the governanceConfig value
         */
        public void setGovernanceConfig(GovernanceConfig governanceConfig) {
            this.governanceConfig = governanceConfig;
        }

        /**
         * Gets the spring boot config.
         *
         * @return the result
         */
        public EdpaSpringBootConfig getSpringBootConfig() {
            return springBootConfig;
        }

        /**
         * Sets the spring boot config.
         *
         * @param springBootConfig the springBootConfig value
         */
        public void setSpringBootConfig(EdpaSpringBootConfig springBootConfig) {
            this.springBootConfig = springBootConfig;
        }

        /**
         * Gets the scenario home path.
         *
         * @return the result
         */
        public Path getScenarioHomePath() {
            return scenarioHomePath;
        }

        /**
         * Sets the scenario home path.
         *
         * @param scenarioHomePath the scenarioHomePath value
         */
        public void setScenarioHomePath(Path scenarioHomePath) {
            this.scenarioHomePath = scenarioHomePath;
        }

        /**
         * Gets the sys operation.
         *
         * @return the result
         */
        public SysOperation getSysOperation() {
            return sysOperation;
        }

        /**
         * Sets the sys operation.
         *
         * @param sysOperation the sysOperation value
         */
        public void setSysOperation(SysOperation sysOperation) {
            this.sysOperation = sysOperation;
        }

        /**
         * Gets the sandbox gateway config.
         *
         * @return the result
         */
        public SandboxGatewayConfig getSandboxGatewayConfig() {
            return sandboxGatewayConfig;
        }

        /**
         * Sets the sandbox gateway config.
         *
         * @param sandboxGatewayConfig the sandboxGatewayConfig value
         */
        public void setSandboxGatewayConfig(SandboxGatewayConfig sandboxGatewayConfig) {
            this.sandboxGatewayConfig = sandboxGatewayConfig;
        }

        /**
         * Gets the decorated sandbox client.
         *
         * @return the result
         */
        public SandboxClient getDecoratedSandboxClient() {
            return decoratedSandboxClient;
        }

        /**
         * Sets the decorated sandbox client.
         *
         * @param decoratedSandboxClient the decoratedSandboxClient value
         */
        public void setDecoratedSandboxClient(SandboxClient decoratedSandboxClient) {
            this.decoratedSandboxClient = decoratedSandboxClient;
        }

        /**
         * Gets the fallback policy.
         *
         * @return the result
         */
        public SandboxFallbackPolicy getFallbackPolicy() {
            return fallbackPolicy;
        }

        /**
         * Sets the fallback policy.
         *
         * @param fallbackPolicy the fallbackPolicy value
         */
        public void setFallbackPolicy(SandboxFallbackPolicy fallbackPolicy) {
            this.fallbackPolicy = fallbackPolicy;
        }

        /**
         * Gets the workspace registry.
         *
         * @return the result
         */
        public SandboxWorkspaceRegistry getWorkspaceRegistry() {
            return workspaceRegistry;
        }

        /**
         * Sets the workspace registry.
         *
         * @param workspaceRegistry the workspaceRegistry value
         */
        public void setWorkspaceRegistry(SandboxWorkspaceRegistry workspaceRegistry) {
            this.workspaceRegistry = workspaceRegistry;
        }

        public Path getSkillsDir() {
            return skillsDir;
        }

        public void setSkillsDir(Path skillsDir) {
            this.skillsDir = skillsDir;
        }

        public SysScriptsConfig getSysScriptsConfig() {
            return sysScriptsConfig;
        }

        public void setSysScriptsConfig(SysScriptsConfig sysScriptsConfig) {
            this.sysScriptsConfig = sysScriptsConfig;
        }
    }

    /**
     * Parameter object for {@link #performInit(EdpaInitParams, InstanceConfigMerger.MergedConfig)}.
     * Encapsulates the five init-time parameters to comply with G.MET.01 (params ≤ 4).
     */
    public static final class EdpaInitParams {
        private final EdpaSpringBootConfig config;
        private final DeepAgentProperties deepAgentProperties;
        private final String agentName;
        private final SandboxClient decoratedSandboxClient;
        private final EdpaA2aGatewayTargetResolver gatewayTargetResolver;
        private SandboxFallbackPolicy fallbackPolicy;
        private SandboxWorkspaceRegistry workspaceRegistry;
        private EdpSandboxLifecycleHook lifecycleHook;

        /**
         * Constructs init parameters.
         *
         * @param config EDPAgent merged config
         * @param deepAgentProperties DeepAgent standard properties
         * @param agentName agent name
         * @param decoratedSandboxClient decorated sandbox client (nullable)
         * @param gatewayTargetResolver A2A gateway target resolver (nullable)
         */
        public EdpaInitParams(EdpaSpringBootConfig config, DeepAgentProperties deepAgentProperties,
                String agentName, SandboxClient decoratedSandboxClient,
                EdpaA2aGatewayTargetResolver gatewayTargetResolver) {
            this.config = config;
            this.deepAgentProperties = deepAgentProperties;
            this.agentName = agentName;
            this.decoratedSandboxClient = decoratedSandboxClient;
            this.gatewayTargetResolver = gatewayTargetResolver;
        }

        /**
         * Get the EDPAgent config.
         *
         * @return the EDPAgent config
         */
        public EdpaSpringBootConfig getConfig() {
            return config;
        }

        /**
         * Get the DeepAgent properties.
         *
         * @return the DeepAgent properties
         */
        public DeepAgentProperties getDeepAgentProperties() {
            return deepAgentProperties;
        }

        /**
         * Get the agent name.
         *
         * @return the agent name
         */
        public String getAgentName() {
            return agentName;
        }

        /**
         * Get the decorated sandbox client.
         *
         * @return the decorated sandbox client
         */
        public SandboxClient getDecoratedSandboxClient() {
            return decoratedSandboxClient;
        }

        /**
         * Get the A2A gateway target resolver.
         *
         * @return the A2A gateway target resolver
         */
        public EdpaA2aGatewayTargetResolver getGatewayTargetResolver() {
            return gatewayTargetResolver;
        }

        /**
         * Get the unified sandbox fallback policy.
         *
         * @return the fallback policy, or null when sandbox is disabled
         */
        public SandboxFallbackPolicy getFallbackPolicy() {
            return fallbackPolicy;
        }

        /**
         * Set the unified sandbox fallback policy.
         *
         * @param fallbackPolicy the fallback policy
         */
        public void setFallbackPolicy(SandboxFallbackPolicy fallbackPolicy) {
            this.fallbackPolicy = fallbackPolicy;
        }

        /**
         * Get the sandbox workspace registry.
         *
         * @return the workspace registry, or null when sandbox is disabled
         */
        public SandboxWorkspaceRegistry getWorkspaceRegistry() {
            return workspaceRegistry;
        }

        /**
         * Set the sandbox workspace registry.
         *
         * @param workspaceRegistry the workspace registry
         */
        public void setWorkspaceRegistry(SandboxWorkspaceRegistry workspaceRegistry) {
            this.workspaceRegistry = workspaceRegistry;
        }

        /**
         * Get the sandbox lifecycle hook.
         *
         * @return the lifecycle hook, or null when not provided
         */
        public EdpSandboxLifecycleHook getLifecycleHook() {
            return lifecycleHook;
        }

        /**
         * Set the sandbox lifecycle hook.
         *
         * @param lifecycleHook the lifecycle hook
         */
        public void setLifecycleHook(EdpSandboxLifecycleHook lifecycleHook) {
            this.lifecycleHook = lifecycleHook;
        }
    }

    /**
     * 静态初始化方法（Phase 2 合并版）。
     *
     * <p>使用 EdpaSpringBootConfig 统一获取所有配置参数。
     * model/versatile 从 Spring Boot 绑定获取。
     * 不再需要 EnvOverrides（Spring Boot ${ENV_VAR:default} 自动处理）。</p>
     *
     * <p>Todo 存储由 agent-core 的 TodoStorage SPI 提供，通过 DeepAgentConfig 的
     * todoStorageType/kvStoreConfig 配置，不再需要外部传入 RedisTodoStore。</p>
     *
     * @param params init parameters encapsulating config, properties, agentName, etc.
     * @return InitResult containing the real agent instance and initialization artifacts
     */

    public static InitResult performInit(EdpaInitParams params) {
        return performInit(params, null);
    }

    /**
     * 多实例初始化入口（FEAT-042）。
     *
     * <p>当 {@code merged} 非空时，从 MergedConfig 读取 workspacePath，
     * 从 config.getMaxIterations() 读取全局/实例级 maxIterations 覆盖值，
     * 并将 instanceName 透传到 EnhanceSetupParams。</p>
     *
     * @param params init parameters encapsulating config, properties, agentName, etc.
     * @param merged 实例合并配置（单实例为 null）
     * @return InitResult 包含真实 agent 实例和初始化产物
     */
    public static InitResult performInit(EdpaInitParams params,
            InstanceConfigMerger.MergedConfig merged) {
        EdpaSpringBootConfig config = params.getConfig();
        DeepAgentProperties deepAgentProperties = params.getDeepAgentProperties();
        String agentName = params.getAgentName();
        SandboxClient decoratedSandboxClient = params.getDecoratedSandboxClient();
        EdpaA2aGatewayTargetResolver gatewayTargetResolver = params.getGatewayTargetResolver();
        LOGGER.info("EdpaExtHandler performInit start (Phase 2)");
        InitResult result = new InitResult();
        result.setSpringBootConfig(config);
        result.setGatewayTargetResolver(gatewayTargetResolver);
        result.setEdpConfig(new EdpConfig());
        Path yamlDir = Path.of("src/main/resources").toAbsolutePath().normalize();
        // 第三至五步：解析 scenarioHome、加载 Governance、配置校验 fail-fast。
        loadGovernanceAndValidate(result, config, deepAgentProperties, yamlDir);

        // 第六步：从 Governance actrule 加载 Todo 数据层。
        ActRuleConfig actrule = result.getGovernanceConfig() != null
                ? result.getGovernanceConfig().getActrule() : null;
        EdpaTodolist edpaTodolist = loadTodoDataLayer(actrule);

        // 第七步：按 Governance 的 planrule 拼接系统提示词。
        String systemPrompt = buildSystemPrompt(result);

        // 第八步：构造 DeepAgentConfig（FEAT-042：多实例传入 workspacePath/maxIterationsOverride）。
        Path skillsDir = result.getScenarioHomePath() != null ? result.getScenarioHomePath().resolve("skills") : null;
        String workspacePath = merged != null ? merged.getWorkspacePath() : null;
        Integer maxIterationsOverride = config.getMaxIterations();
        DeepAgentConfigBuildParams buildParams = new DeepAgentConfigBuildParams(
                systemPrompt, skillsDir, workspacePath, maxIterationsOverride);
        DeepAgentConfig deepAgentConfig = buildDeepAgentConfig(
                deepAgentProperties, result.getEdpConfig(), actrule, buildParams);

        // 第九步：通过 HarnessFactory 创建 DeepAgent。
        // 使用确定性的 agent card ID（基于 agentName），确保不同实例对同一 agent 定义
        // 使用相同的 Redis checkpoint key（格式: {sessionId}:agent:{agentId}:agent_state_blobs）。
        // 否则 HarnessFactory.ensureCardIdentity() 会为每个实例生成随机 UUID，导致跨实例会话无法共享。
        AgentCard agentCard = AgentCard.builder().id(agentName).name(agentName).description("EDPAgent instance")
                .build();
        result.setDeepAgent(HarnessFactory.createDeepAgent(agentCard, deepAgentConfig, null));
        result.setDeepAgentConfig(deepAgentConfig);
        LOGGER.info("[EDPA-DIAG] Created DeepAgent with deterministic card id={}, name={}", agentCard.getId(),
                agentCard.getName());

        // 第十步：注册 Skill 目录。
        registerSkills(result.getDeepAgent(), skillsDir, agentName);

        // 第十一步：加载框架级、场景级、Skill 级话术。
        SysScriptsConfig sysScriptsConfig = loadSysScripts(result, yamlDir, skillsDir);

        // 保存 per-Task agent 工厂所需的初始化产物。
        result.setSkillsDir(skillsDir);
        result.setSysScriptsConfig(sysScriptsConfig);

        // 第十二、十三步：注册内置业务工具和 Rails，并强制完成 DeepAgent 初始化。
        // FEAT-042：多实例模式下 merged 非空，instanceName = agentName（实例名）；单实例为 null
        String instanceName = merged != null ? agentName : null;
        EnhanceSetupParams setupParams = new EnhanceSetupParams(config, actrule, skillsDir, edpaTodolist,
                sysScriptsConfig, agentName, decoratedSandboxClient, instanceName);
        setupParams.fallbackPolicy = params.getFallbackPolicy();
        setupParams.workspaceRegistry = params.getWorkspaceRegistry();
        setupParams.lifecycleHook = params.getLifecycleHook();
        setupEnhanceContext(result, setupParams);
        result.getDeepAgent().ensureInitialized();
        result.setAgentInstance(result.getDeepAgent().getAgent());
        LOGGER.info("EdpaExtHandler performInit completed, agentId={}, deepAgent initialized={}, scenarioHome={}",
                agentName, result.getDeepAgent().isInitialized(), result.getScenarioHomePath());
        return result;
    }

    /**
     * 解析 scenarioHome 路径、加载 Governance 配置并执行配置校验（fail-fast）。
     *
     * <p>对应 performInit 的第三至五步：scenarioHome 解析、Governance 加载、
     * Model/Versatile/Scenario 配置校验。</p>
     *
     * @param result 初始化结果，承载 scenarioHomePath 与 governanceConfig
     * @param config EDPAgent 合并后配置
     * @param deepAgentProperties DeepAgent 标准配置属性（含 backend/model）
     * @param yamlDir 框架资源目录（src/main/resources）
     */
    private static void loadGovernanceAndValidate(InitResult result, EdpaSpringBootConfig config,
            DeepAgentProperties deepAgentProperties, Path yamlDir) {
        // 第三步：解析 scenarioHome 路径。
        String scenarioHome = config.getScenarioHome();
        if (scenarioHome != null && !scenarioHome.isBlank()) {
            result.setScenarioHomePath(Path.of(scenarioHome).toAbsolutePath().normalize());
            LOGGER.info("Scenario home resolved: {}", result.getScenarioHomePath());
        }

        // 第四步：加载 Governance 配置（框架级 + 场景级双路径合并）。
        Path frameworkGovernancePath = yamlDir.resolve("governance").toAbsolutePath().normalize();
        if (result.getScenarioHomePath() != null && Files.exists(result.getScenarioHomePath())) {
            Path scenarioGovernancePath = result.getScenarioHomePath()
                    .resolve("governance").toAbsolutePath().normalize();
            if (Files.exists(scenarioGovernancePath)) {
                try {
                    result.setGovernanceConfig(
                        GovernanceConfigLoader.loadWithPriority(scenarioGovernancePath, frameworkGovernancePath));
                    LOGGER.info("Governance loaded with priority: scenario={}, framework={}",
                        scenarioGovernancePath, frameworkGovernancePath);
                } catch (IllegalStateException e) {
                    LOGGER.warn("Failed to load governance config: {}", e.getMessage());
                }
            } else {
                try {
                    result.setGovernanceConfig(GovernanceConfigLoader.load(frameworkGovernancePath));
                    LOGGER.info("Governance loaded from framework only: {}", frameworkGovernancePath);
                } catch (IllegalStateException e) {
                    LOGGER.warn("Failed to load governance config: {}", e.getMessage());
                }
            }
        } else {
            try {
                result.setGovernanceConfig(GovernanceConfigLoader.load(frameworkGovernancePath));
                LOGGER.info("Governance loaded from framework only (no scenarioHome)");
            } catch (IllegalStateException e) {
                LOGGER.warn("Failed to load governance config: {}", e.getMessage());
            }
        }

        // 第五步：配置校验 fail-fast。
        EdpConfigValidator.validateModelConfig(deepAgentProperties);
        // versatile.url 已废弃（改用 A2A remote-agents），不再校验 VersatileUrl。
        EdpConfigValidator.validateSandboxConfig(config.getSandbox());
        if (result.getScenarioHomePath() != null) {
            EdpConfigValidator.validateScenarioConfig(result.getScenarioHomePath());
        }
    }

    /**
     * 从 Governance actrule 加载 Todo 数据层。
     *
     * <p>对应 performInit 的第六步：当 actrule 含有 todolist 条目时构造
     * {@link EdpaTodolist}，加载失败时记录告警并返回 null。</p>
     *
     * @param actrule Governance 的 actrule 配置，可为 null
     * @return 构造完成的 EdpaTodolist，无条目或加载失败时返回 null
     */
    private static EdpaTodolist loadTodoDataLayer(ActRuleConfig actrule) {
        EdpaTodolist edpaTodolist = null;
        if (actrule != null && actrule.getTodolistEntries() != null && !actrule.getTodolistEntries().isEmpty()) {
            try {
                edpaTodolist = new EdpaTodolist(actrule.getTodolistEntries(), actrule.getTodolistDynamicPaths());
                LOGGER.info("EdpaTodolist loaded from governance actrule: entries={}, dynamicPaths={}",
                        edpaTodolist.getEntries().size(), edpaTodolist.getDynamicPaths().size());
            } catch (IllegalStateException e) {
                LOGGER.warn("Failed to load EdpaTodolist from governance actrule: {}", e.getMessage());
            }
        }
        return edpaTodolist;
    }

    /**
     * 按 Governance 的 planrule 拼接系统提示词。
     *
     * <p>对应 performInit 的第七步：使用 PlanrulePromptBuilder 生成提示词片段，不可用时使用空串。</p>
     *
     * @param result 初始化结果，用于获取 governanceConfig
     * @return 拼接后的系统提示词字符串
     */
    private static String buildSystemPrompt(InitResult result) {
        String systemPrompt = "";
        if (result.getGovernanceConfig() != null && result.getGovernanceConfig().getPlanrule() != null) {
            systemPrompt = PlanrulePromptBuilder.buildSystemPromptFragment(result.getGovernanceConfig().getPlanrule());
            LOGGER.info("System prompt built from PlanrulePromptBuilder, length={}", systemPrompt.length());
        } else {
            LOGGER.info("No system prompt source available, using empty default");
        }
        return systemPrompt;
    }

    /**
     * 加载框架级、场景级、Skill 级话术配置。
     *
     * <p>对应 performInit 的第十一步：依次加载 framework scriptconfig.yaml、
     * scenario scriptconfig.yaml，并合并 Skill 目录下收集到的话术。</p>
     *
     * @param result 初始化结果，用于获取 scenarioHomePath
     * @param yamlDir 框架资源目录（src/main/resources）
     * @param skillsDir 场景 Skill 目录，可为 null
     * @return 合并后的 SysScriptsConfig
     */
    private static SysScriptsConfig loadSysScripts(InitResult result, Path yamlDir, Path skillsDir) {
        SysScriptsConfig sysScriptsConfig = new SysScriptsConfig();
        Path frameworkScriptsPath = yamlDir.resolve("governance").resolve("scriptconfig.yaml").toAbsolutePath()
                .normalize();
        if (Files.exists(frameworkScriptsPath)) {
            // 文件系统优先（开发态）
            sysScriptsConfig.load(frameworkScriptsPath.toString());
            LOGGER.info("Framework scripts loaded from {}", frameworkScriptsPath);
        } else {
            // 文件系统不存在 → classpath 回退（集成态，引擎 JAR 内有 governance）
            boolean loadedFromClasspath = sysScriptsConfig.loadFromClasspath();
            if (loadedFromClasspath) {
                LOGGER.info("Framework scripts loaded from classpath (engine JAR)");
            } else {
                LOGGER.warn("Framework scripts not found in filesystem or classpath, using defaults");
            }
        }
        if (result.getScenarioHomePath() != null) {
            Path scenarioScriptsPath = result.getScenarioHomePath().resolve("governance").resolve("scriptconfig.yaml")
                    .toAbsolutePath().normalize();
            if (Files.exists(scenarioScriptsPath)) {
                sysScriptsConfig.load(scenarioScriptsPath.toString());
                LOGGER.info("Scenario scripts loaded from {}", scenarioScriptsPath);
            }
        }
        if (skillsDir != null && Files.exists(skillsDir)) {
            Map<String, String> skillScripts = SkillScriptsCollector.collectSkillScripts(skillsDir);
            sysScriptsConfig.mergeSkillScripts(skillScripts);
            LOGGER.info("Skill scripts collected: {} entries from {}", skillScripts.size(), skillsDir);
        }
        LOGGER.info("SysScriptsConfig merged templates: {}", sysScriptsConfig.getTemplates().size());
        sysScriptsConfig.freezeIntentToolTexts();
        return sysScriptsConfig;
    }

    /**
     * 注册 EDPAgent 内置业务工具和业务 Rails，并构造 enhance 上下文执行增强。
     *
     * <p>对应 performInit 的第十二步：配置沙箱门面与 SysOperation、
     * 组装 EnhanceContext 并调用 {@link EdpaAgentEnhancer#enhance}。</p>
     *
     * @param result 初始化结果，承载 sandboxGatewayConfig/sysOperation/deepAgent 等
     * @param config EDPAgent 合并后配置
     * @param actrule Governance 的 actrule 配置，可为 null
     * @param skillsDir 场景 Skill 目录，可为 null
     * @param edpaTodolist Todo 数据层，可为 null
     * @param result the InitResult to populate
     * @param params the enhance setup parameters
     */
    private static void setupEnhanceContext(InitResult result, EnhanceSetupParams params) {
        // --- 第十二步：注册 EDPAgent 内置业务工具和业务 Rails（13参数版，含沙箱）。
        // Versatile 委派由 VersatileDelegateRail 拦截 call_versatile 构造 a2a_delegate 中断，
        // 框架 A2AEnabledServeOrchestrator 接管远端调用与续传。
        // --- 沙箱特性：创建SysOperation双模式门面 ---
        if (params.config.getSandbox() != null && params.config.getSandbox().isEnabled()) {
            result.setSandboxGatewayConfig(buildSandboxGatewayConfig(params.config.getSandbox(),
                    params.instanceName, params.lifecycleHook));
        }
        result.setSysOperation(createSysOperationIfNeeded(params.config, result.getSandboxGatewayConfig())
                .orElse(null));
        result.setDecoratedSandboxClient(params.decoratedSandboxClient);
        result.setFallbackPolicy(params.fallbackPolicy);
        result.setWorkspaceRegistry(params.workspaceRegistry);

        // --- enhance调用合并 ---
        EdpaAgentEnhancer.EnhanceContext enhanceCtx = new EdpaAgentEnhancer.EnhanceContext();
        enhanceCtx.setEdpConfig(result.getEdpConfig());
        enhanceCtx.setSpringBootConfig(params.config);
        enhanceCtx.setActrule(params.actrule);
        enhanceCtx.setToolDataChannel(new ToolDataChannel());
        enhanceCtx.setSkillsDir(params.skillsDir);
        enhanceCtx.setDeepAgent(result.getDeepAgent());
        enhanceCtx.setEdpaTodolist(params.edpaTodolist);
        enhanceCtx.setScripts(params.sysScriptsConfig);
        enhanceCtx.setAgentName(params.agentName);
        enhanceCtx.setInstanceName(params.instanceName);
        enhanceCtx.setSysOp(result.getSysOperation());
        enhanceCtx.setGatewayConfig(result.getSandboxGatewayConfig());
        enhanceCtx.setDecoratedSandboxClient(params.decoratedSandboxClient);
        enhanceCtx.setFallbackPolicy(params.fallbackPolicy);
        enhanceCtx.setWorkspaceRegistry(params.workspaceRegistry);
        enhanceCtx.setGatewayTargetResolver(result.getGatewayTargetResolver());
        EdpaAgentEnhancer.enhance(result.getDeepAgent(), enhanceCtx);
    }

    /**
     * 封装 setupEnhanceContext 所需的参数。
     */
    private static final class EnhanceSetupParams {
        private final EdpaSpringBootConfig config;
        private final ActRuleConfig actrule;
        private final Path skillsDir;
        private final EdpaTodolist edpaTodolist;
        private final SysScriptsConfig sysScriptsConfig;
        private final String agentName;
        private final SandboxClient decoratedSandboxClient;
        private final String instanceName;
        private SandboxFallbackPolicy fallbackPolicy;
        private SandboxWorkspaceRegistry workspaceRegistry;
        private EdpSandboxLifecycleHook lifecycleHook;

        EnhanceSetupParams(EdpaSpringBootConfig config, ActRuleConfig actrule, Path skillsDir,
                EdpaTodolist edpaTodolist, SysScriptsConfig sysScriptsConfig, String agentName,
                SandboxClient decoratedSandboxClient, String instanceName) {
            this.config = config;
            this.actrule = actrule;
            this.skillsDir = skillsDir;
            this.edpaTodolist = edpaTodolist;
            this.sysScriptsConfig = sysScriptsConfig;
            this.agentName = agentName;
            this.decoratedSandboxClient = decoratedSandboxClient;
            this.instanceName = instanceName;
        }
    }

    /**
     * 将 performInit() 返回的 InitResult 应用到当前实例。
     *
     * @param result the result value
     */

    public void applyInitResult(InitResult result) {
        this.deepAgent = result.getDeepAgent();
        this.edpConfig = result.getEdpConfig();
        this.governanceConfig = result.getGovernanceConfig();
        this.springBootConfig = result.getSpringBootConfig();
        this.scenarioHomePath = result.getScenarioHomePath();
        // 设置工作空间路径（InitResult.deepAgentConfig 已在 performInit 中赋值）
        if (result.getDeepAgentConfig() != null) {
            this.instanceWorkspacePath = result.getDeepAgentConfig().getWorkspacePath();
        }
    }

    /**
     * 对 per-Task DeepAgent 应用与单例相同的业务初始化（Skill 注册 + 业务增强）。
     *
     * <p>由 {@code EdpAgentFactory} 在 {@code createAgent()} 中调用，
     * 确保 per-Task agent 拥有与单例 agent 相同的业务能力。</p>
     *
     * @param agent 已通过 {@code ensureInitialized()} 完成核心初始化的 DeepAgent
     * @param initResult 单例初始化产物（含 skillsDir、sysScriptsConfig、Governance 等）
     */
    public static void initPerTaskAgent(DeepAgent agent, InitResult initResult) {
        String agentName = agent.getCard().getId();

        // 注册 Skill 目录（步骤 10）
        registerSkills(agent, initResult.getSkillsDir(), agentName);

        // 业务增强（步骤 12）
        ActRuleConfig actrule = initResult.getGovernanceConfig() != null
                ? initResult.getGovernanceConfig().getActrule() : null;
        EdpaTodolist edpaTodolist = loadTodoDataLayer(actrule);

        EdpaAgentEnhancer.EnhanceContext enhanceCtx = new EdpaAgentEnhancer.EnhanceContext();
        enhanceCtx.setEdpConfig(initResult.getEdpConfig());
        enhanceCtx.setSpringBootConfig(initResult.getSpringBootConfig());
        enhanceCtx.setActrule(actrule);
        enhanceCtx.setToolDataChannel(new ToolDataChannel());
        enhanceCtx.setSkillsDir(initResult.getSkillsDir());
        enhanceCtx.setDeepAgent(agent);
        enhanceCtx.setEdpaTodolist(edpaTodolist);
        enhanceCtx.setScripts(initResult.getSysScriptsConfig());
        enhanceCtx.setAgentName(agentName);
        // FEAT-042：initPerTaskAgent 为静态方法，单实例/per-Task 路径 instanceName=null（Redis key 不变）
        enhanceCtx.setInstanceName(null);
        enhanceCtx.setSysOp(initResult.getSysOperation());
        enhanceCtx.setGatewayConfig(initResult.getSandboxGatewayConfig());
        enhanceCtx.setDecoratedSandboxClient(initResult.getDecoratedSandboxClient());
        enhanceCtx.setFallbackPolicy(initResult.getFallbackPolicy());
        enhanceCtx.setWorkspaceRegistry(initResult.getWorkspaceRegistry());
        enhanceCtx.setGatewayTargetResolver(initResult.getGatewayTargetResolver());
        EdpaAgentEnhancer.enhance(agent, enhanceCtx);
    }

    // ===== 适配版 SPI 覆写方法 =====

    /**
     * 覆写为 true，确保 runnerSession() 返回 AgentSessionApi，
     * 使 Rail 可通过 ctx.getSession() 访问 session.state。
     *
     * @param request the serve request
     * @return true to force request-scoped AgentSessionApi
     */
    @Override
    protected boolean useRequestScopedSession(ServeRequest request) {
        return true;
    }

    /**
     * 适配版 SPI：流式查询，委托给父类。
     *
     * <p>标准化改造后，Versatile 委派与续传完全由框架接管：</p>
     * <ul>
     *     <li>JiuwenCoreAgentExtHandler.streamQuery 执行前调用 RemoteA2aToolInstaller.install()
     *         自动注入 RemoteA2aInterruptRail（工具名 = remote-agents[].name）</li>
     *     <li>LLM 调用 versatile-agent 工具时触发 _interrupt_kind=a2a_delegate 中断</li>
     *     <li>A2AEnabledServeOrchestrator + RemoteInvocationBatchCoordinator 接管远端调用</li>
     *     <li>续传基于 taskStore.get(shadow:agentId:parentTaskId)，parentTaskId 兜底用 conversationId，
     *         前端用相同 contextId + 递增 messageId 即可恢复中断的 a2a_delegate 调用</li>
     * </ul>
     *
     * @param request the request value
     * @param observer the observer value
     */

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        String conversationId = request.getConversationId();
        LOGGER.info("EdpaExtHandler streamQuery: conversationId={}", conversationId);
        validateInputSecurity(request);
        setOriginalBodyFromRequest(request);
        // FEAT-042 §4.2.3：多实例模式绑定 TenantContext
        if (multiInstance) {
            bindInstanceTenantContext();
        }
        try {
            super.streamQuery(request, observer);
        } finally {
            if (multiInstance) {
                TenantContextHolder.clearCurrentTenant();
            }
            ORIGINAL_BODY_HOLDER.remove();
            releaseToolEventExecution();
        }
    }

    /**
     * 适配版 SPI：同步查询。委托给父类。
     *
     * @param request the request value
     * @return the result
     */

    @Override
    public QueryResponse query(ServeRequest request) {
        validateInputSecurity(request);
        setOriginalBodyFromRequest(request);
        // FEAT-042 §4.2.3：多实例模式绑定 TenantContext
        if (multiInstance) {
            bindInstanceTenantContext();
        }
        try {
            return super.query(request);
        } finally {
            if (multiInstance) {
                TenantContextHolder.clearCurrentTenant();
            }
            ORIGINAL_BODY_HOLDER.remove();
            releaseToolEventExecution();
        }
    }

    @Override
    public Optional<Object> prepareTask(ServeRequest request) {
        // FEAT-042 §4.2.3：多实例模式绑定 TenantContext（异步任务循环路径）
        if (multiInstance) {
            bindInstanceTenantContext();
        }
        try {
            return super.prepareTask(request);
        } finally {
            if (multiInstance) {
                TenantContextHolder.clearCurrentTenant();
            }
        }
    }

    @Override
    public void completeTask(Optional<Object> taskToken) {
        // FEAT-042 §4.2.3：多实例模式绑定 TenantContext（异步任务循环路径）
        if (multiInstance) {
            bindInstanceTenantContext();
        }
        try {
            super.completeTask(taskToken);
        } finally {
            if (multiInstance) {
                TenantContextHolder.clearCurrentTenant();
            }
        }
    }

    @Override
    protected void installBeforeRun(Object agent) {
        synchronized (TOOL_EVENT_EXECUTIONS) {
            if (!TOOL_EVENT_EXECUTIONS.add(agent)) {
                throw new com.openjiuwen.service.spec.exception.AgentExecutionException(
                        "Agent busy: another request is executing on this instance",
                        new AgentFailureDescriptor(
                                ExtFailureCodes.CONVERSATION_BUSY, null, true),
                        new IllegalStateException("Concurrent shared-agent execution"));
            }
        }
        toolEventExecution.set(agent);
        super.installBeforeRun(agent);
    }

    private void releaseToolEventExecution() {
        Object owned = toolEventExecution.get();
        toolEventExecution.remove();
        if (owned != null) {
            synchronized (TOOL_EVENT_EXECUTIONS) {
                TOOL_EVENT_EXECUTIONS.remove(owned);
            }
        }
    }

    @Override
    protected Object runnerSession(ServeRequest request) {
        Object session = super.runnerSession(request);
        if (!(session instanceof AgentSession api)) {
            throw new IllegalStateException("EDPA-TOOL-EVENTS-SESSION-TYPE");
        }
        Map<String, Object> metadata = request.getMetadata() == null ? Map.of() : request.getMetadata();
        Object task = metadata.get("runtime.parentTaskId");
        java.util.Set<String> resultIds = new java.util.LinkedHashSet<>();
        if (metadata.get("runtime.remoteToolResults") instanceof Map<?, ?> results) {
            results.keySet().forEach(key -> {
                if (key instanceof String id && !id.isBlank()) {
                    resultIds.add(id);
                }
            });
        }
        var config = api.getInner().config();
        Map<String, Object> envs = new java.util.LinkedHashMap<>(config.getEnvs());
        envs.put(com.openjiuwen.edp.config.EdpaToolEventIngress.ENV_KEY,
                new com.openjiuwen.edp.config.EdpaToolEventIngress(task instanceof String id ? id : null, resultIds));
        config.setEnvs(envs);
        return api;
    }

    /**
     * 执行前装饰 runner inputs：把附件 manifest 追加进 query，使 LLM 能引用
     * run_context.request_parts 中的附件（raw 以 attachmentRef 引用，内容不进上下文）。
     *
     * @param inputs runner inputs（会被原地修改）
     * @param session 会话
     * @param streamModes 流模式
     * @return agent 流式输出迭代器
     */
    @Override
    protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
            List<StreamMode> streamModes) {
        EdpaAttachmentManifests.decorateInputs(inputs);
        EdpaRequestPartsRegistry.registerFromInputs(inputs);
        // 运行期工作空间路径校验（多实例防御机制，设计文档 §3.5）
        WorkspaceAccessValidator.validate(extractTargetPath(inputs).orElse(null), this.instanceWorkspacePath);
        return super.executeAgentStreaming(inputs, session, streamModes);
    }

    /**
     * 执行前装饰 runner inputs：把附件 manifest 追加进 query（同步执行路径）。
     *
     * <p>registry 注册不做 finally 清理：task 跨多次 interrupt-resume 循环，
     * 首次 executeAgent 中断挂起返回时 task 并未结束，清理会导致后续委托解析失败。
     * 条目由该会话的下一次新请求覆盖（见 EdpaRequestPartsRegistry.registerFromInputs）。</p>
     *
     * @param inputs runner inputs（会被原地修改）
     * @param session 会话
     * @return agent 执行结果
     */
    @Override
    protected Object executeAgent(Map<String, Object> inputs, Object session) {
        EdpaAttachmentManifests.decorateInputs(inputs);
        EdpaRequestPartsRegistry.registerFromInputs(inputs);
        // 运行期工作空间路径校验（多实例防御机制，设计文档 §3.5）
        WorkspaceAccessValidator.validate(extractTargetPath(inputs).orElse(null), this.instanceWorkspacePath);
        return super.executeAgent(inputs, session);
    }

    /**
     * 从 runner inputs 中提取工具执行的目标文件路径参数.
     *
     * <p>检查 inputs 中常见的路径类参数键（file_path/path/workspace 等），
     * 返回第一个非空路径值。无路径类参数时返回 {@link Optional#empty()}（不触发校验）。</p>
     *
     * @param inputs runner inputs
     * @return 目标路径的 Optional，无路径时返回 Optional.empty()
     */
    private Optional<String> extractTargetPath(Map<String, Object> inputs) {
        if (inputs == null) {
            return Optional.empty();
        }
        String[] pathKeys = {"file_path", "filepath", "path", "workspace"};
        for (String key : pathKeys) {
            Object value = inputs.get(key);
            if (value instanceof String pathValue && !pathValue.isEmpty()) {
                return Optional.of(pathValue);
            }
        }
        return Optional.empty();
    }

    /**
     * 从请求 metadata 中提取 original_body（metadata["body"]）到 ThreadLocal。
     *
     * <p>在调用 super 之前设置，在 finally 中清理。ThreadLocal 在同一线程内传递安全
     * （父类模板方法与入口方法在同一线程执行，见 JiuwenCoreAgentExtHandler 线程契约）。</p>
     *
     * @param request the serve request
     */
    private void setOriginalBodyFromRequest(ServeRequest request) {
        Object originalBody = request.getMetadata() != null
                ? request.getMetadata().get("body") : null;
        if (originalBody != null) {
            ORIGINAL_BODY_HOLDER.set(originalBody);
        }
    }

    /**
     * 供 McpInterruptRail 读取当次请求的 original_body（ThreadLocal）。
     *
     * @return ThreadLocal 中的 original_body，未设置时返回 null
     */
    public static Object getOriginalBody() {
        return ORIGINAL_BODY_HOLDER.get();
    }

    /**
     * 输入安全校验：限制 parts 总数量和单条文本长度。
     *
     * <p>A2A 协议入口校验，超限时抛出 {@link IllegalArgumentException}，
     * 上层 JSON-RPC 框架将其映射为 -32602 无效参数错误。</p>
     *
     * <p>校验维度：</p>
     * <ul>
     *     <li>parts 总数：遍历每条 Message 的 parts 数组，累加真实 parts 总数后与 maxPartsCount 比较</li>
     *     <li>文本长度：遍历每条 Message 的 parts 中 TextPart 的 text 字段，与 maxTextLength 比较</li>
     *     <li>content 长度：A2A 主路径上 runtime 已将 parts 拍平为 content 字符串（此时 parts 键不存在），
     *         对 content 字段同样按 maxTextLength 校验</li>
     * </ul>
     *
     * <p>注意：parts 个数与请求体大小的第一道防线在 {@link com.openjiuwen.edp.security.EdpaInputSecurityFilter}
     * （HTTP 层，parts 拍平之前）；本方法是 Handler 层的纵深防御兜底。</p>
     *
     * @param request the ServeRequest to validate
     */
    private void validateInputSecurity(ServeRequest request) {
        if (springBootConfig == null || springBootConfig.getInputSecurity() == null) {
            return;
        }
        EdpaSpringBootConfig.InputSecurityConfig inputSecurity = springBootConfig.getInputSecurity();

        List<Map<String, Object>> messages = request.getMessages();
        if (messages == null) {
            return;
        }

        int maxPartsCount = inputSecurity.getMaxPartsCount();
        int maxTextLength = inputSecurity.getMaxTextLength();
        int totalPartsCount = 0;

        // 遍历每条 Message，统计真实 parts 数量并校验文本长度
        for (Map<String, Object> message : messages) {
            // 统计真实 parts 数量
            Object partsObj = message.get("parts");
            if (partsObj instanceof List<?> parts) {
                totalPartsCount += parts.size();
                validatePartsTextLength(parts, maxTextLength);
            }
            // A2A 主路径：parts 已被 runtime 拍平为 content 字符串，校验拍平后的总长度
            Object contentObj = message.get("content");
            if (contentObj instanceof String content && content.length() > maxTextLength) {
                LOGGER.warn("[EDP-INPUT-SECURITY] content too long: {} > {}", content.length(), maxTextLength);
                throw new IllegalArgumentException(
                        "text_too_long: Text too long: " + content.length() + " > " + maxTextLength);
            }
        }

        // 校验真实 parts 总数
        if (totalPartsCount > maxPartsCount) {
            LOGGER.warn("[EDP-INPUT-SECURITY] parts count {} exceeds limit {}", totalPartsCount, maxPartsCount);
            throw new IllegalArgumentException(
                    "Too many parts: " + totalPartsCount + " > " + maxPartsCount);
        }
    }

    /**
     * 校验每个 Part 中的文本长度，超限时抛出 IllegalArgumentException。
     *
     * @param parts        消息的 parts 列表
     * @param maxTextLength 文本最大允许长度
     */
    private void validatePartsTextLength(List<?> parts, int maxTextLength) {
        for (Object part : parts) {
            if (part instanceof Map<?, ?> partMap) {
                Object textObj = partMap.get("text");
                if (textObj instanceof String text && text.length() > maxTextLength) {
                    LOGGER.warn("[EDP-INPUT-SECURITY] text too long: {} > {}", text.length(), maxTextLength);
                    throw new IllegalArgumentException(
                            "text_too_long: Text too long: " + text.length() + " > " + maxTextLength);
                }
            }
        }
    }

    // ===== 静态辅助方法 =====

    /**
     * 根据 SandboxConfig 创建 SysOperation（sandbox.enabled=true 时）。
     *
     * <p>SandboxInitHook 也会在 AgentLifecycleBootstrap 阶段创建 SysOperation 并注册到 AgentLifecycleContext，
     * 但 EdpaExtHandler.performInit() 运行在 Spring Bean 创建阶段，可能先于 Lifecycle 阶段。
     * 此处独立创建 SysOperation 供 Rail 注册使用，与 SandboxInitHook 的 ContainerManager.acquire() 互补。</p>
     *
     * @param config the config value
     * @param gatewayConfig the gatewayConfig value
     * @return the result
     */

    private static Optional<SysOperation> createSysOperationIfNeeded(EdpaSpringBootConfig config,
            SandboxGatewayConfig gatewayConfig) {
        if (config == null || config.getSandbox() == null || !config.getSandbox().isEnabled()) {
            return Optional.empty();
        }
        try {
            com.openjiuwen.edp.config.SandboxConfig sandboxConfig = config.getSandbox();

            LocalWorkConfig localWorkConfig = LocalWorkConfig.builder().workDir(System.getProperty("user.dir")).build();

            SysOperationCard sysOpCard = SysOperationCard.builder().id("edp_sysop").mode(OperationMode.SANDBOX)
                    .workConfig(localWorkConfig).gatewayConfig(gatewayConfig).build();

            SandboxRegistryBootstrap.ensureInitialized();
            SysOperation sysOp = new SysOperation(sysOpCard);
            LOGGER.info("[EDP-SANDBOX] SysOperation created in performInit: mode={}, serviceUrl={}", sysOp.getMode(),
                    sandboxConfig.getServiceUrl());
            return Optional.of(sysOp);
        } catch (IllegalStateException e) {
            LOGGER.warn("[EDP-SANDBOX] Failed to create SysOperation, falling back to ProcessBuilder: {}",
                    e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 构建 SandboxGatewayConfig（与 SandboxInitHook.buildGatewayConfig 逻辑一致）。
     *
     * <p>多实例形态下隔离键派生为 {@code {prefix}-{instanceName}}、部署路径派生为
     * {@code {path}/{instanceName}}（FR-09）；单实例形态保持原值。</p>
     *
     * @param config the config value
     * @param instanceName 实例名（null / default 为单实例形态）
     * @param lifecycleHook 生命周期回调（注入 extraParams，可为 null）
     * @return the result
     */
    private static SandboxGatewayConfig buildSandboxGatewayConfig(com.openjiuwen.edp.config.SandboxConfig config,
            String instanceName, EdpSandboxLifecycleHook lifecycleHook) {
        ContainerScope scope;
        try {
            scope = ContainerScope.valueOf(config.getContainerScope().toUpperCase());
        } catch (IllegalArgumentException e) {
            scope = ContainerScope.SESSION;
        }

        String customId = SandboxInstanceSupport.deriveCustomId(config.getSandboxIdPrefix(), instanceName);
        String skillDeployPath = SandboxInstanceSupport.deriveSkillDeployPath(config.getSkillDeployPath(),
                instanceName);

        SandboxIsolationConfig isolation = SandboxIsolationConfig.builder().containerScope(scope)
                .customId(customId).build();

        java.util.Map<String, Object> params = new java.util.HashMap<>();
        params.put("root_path", skillDeployPath);
        if (config.getExcludedCommands() != null && !config.getExcludedCommands().isBlank()) {
            params.put("excluded_commands", config.getExcludedCommands());
        }

        return SandboxGatewayConfig.builder().gatewayUrl(config.getServiceUrl())
                .timeoutSeconds(config.getExecTimeoutSeconds()).isolation(isolation)
                .launcherConfig(SandboxLauncherConfig.builder().launcherType("pre_deploy").sandboxType("jiuwenbox")
                        .baseUrl(config.getServiceUrl()).onStop(config.getOnStop())
                        .extraParams(buildSandboxPolicyExtraParams(skillDeployPath, lifecycleHook)).build())
                .params(params).build();
    }

    /**
     * 构建 jiuwenbox 沙箱文件系统策略 extraParams（与 SandboxInitHook 逻辑一致）。
     *
     * <p>jiuwenswarm 默认使用 code-agent-policy.yaml，该策略将整个根目录以只读方式挂载，
     * read_write 为空。此处通过 policy_mode=append 追加可写路径，
     * 使技能部署路径在沙箱内可写，否则 uploadFile 会因 Read-only file system 失败。</p>
     *
     * <p>注入点必须在本方法内部：governed 路径会用本方法返回值整体替换 delegate 的
     * extraParams，加在别处会被替换冲掉。本方法同时注入生命周期回调与
     * {@code fallback_on_failure=false}（core provider 恒不降级，降级决策统一在 rail 层）。</p>
     *
     * @param skillDeployPath 技能部署路径（如 /app/skills，多实例含实例名）
     * @param lifecycleHook 生命周期回调（可为 null，null 时不注入）
     * @return extraParams Map，包含 policy、policy_mode、lifecycle_hook、fallback_on_failure
     *
     */

    public static java.util.Map<String, Object> buildSandboxPolicyExtraParams(String skillDeployPath,
            EdpSandboxLifecycleHook lifecycleHook) {
        java.util.Map<String, Object> filesystemPolicy = new java.util.HashMap<>();
        filesystemPolicy.put("read_write", List.of(skillDeployPath));
        filesystemPolicy.put("directories", List.of(Map.of("path", skillDeployPath, "permissions", "0755")));

        java.util.Map<String, Object> policy = new java.util.HashMap<>();
        policy.put("filesystem_policy", filesystemPolicy);

        java.util.Map<String, Object> extraParams = new java.util.HashMap<>();
        extraParams.put("policy", policy);
        extraParams.put("policy_mode", "append");
        if (lifecycleHook != null) {
            extraParams.put("lifecycle_hook", lifecycleHook);
        }
        extraParams.put("fallback_on_failure", false);
        return extraParams;
    }

    /**
     * Parameter object for build-time configuration values.
     */
    private static final class DeepAgentConfigBuildParams {
        private final String systemPrompt;
        private final Path skillsDir;
        private final String workspacePath;
        private final Integer maxIterationsOverride;

        DeepAgentConfigBuildParams(String systemPrompt, Path skillsDir,
                String workspacePath, Integer maxIterationsOverride) {
            this.systemPrompt = systemPrompt;
            this.skillsDir = skillsDir;
            this.workspacePath = workspacePath;
            this.maxIterationsOverride = maxIterationsOverride;
        }

        String getSystemPrompt() {
            return systemPrompt;
        }

        Path getSkillsDir() {
            return skillsDir;
        }

        String getWorkspacePath() {
            return workspacePath;
        }

        Integer getMaxIterationsOverride() {
            return maxIterationsOverride;
        }
    }

    /**
     * 构造 DeepAgentConfig（使用 EdpaSpringBootConfig.ModelConfig，Phase 2 合并版）。
     *
     * @param deepAgentProperties DeepAgent 标准配置属性（含 backend/model）
     * @param edpConfig the edpConfig value
     * @param actrule the actrule value
     * @param buildParams build-time params (systemPrompt, skillsDir, workspacePath, maxIterationsOverride)
     * @return the result
     */
    private static DeepAgentConfig buildDeepAgentConfig(DeepAgentProperties deepAgentProperties, EdpConfig edpConfig,
            ActRuleConfig actrule, DeepAgentConfigBuildParams buildParams) {
        String systemPrompt = buildParams.getSystemPrompt();
        Path skillsDir = buildParams.getSkillsDir();
        String workspacePath = buildParams.getWorkspacePath();
        Integer maxIterationsOverride = buildParams.getMaxIterationsOverride();
        EdpaSpringBootConfig.BackendConfig backend = deepAgentProperties.getBackend();
        EdpaSpringBootConfig.ModelConfig model = deepAgentProperties.getModel();

        EdpConfig.LlmSampling sampling = edpConfig != null ? edpConfig.getLlmSampling() : null;

        Map<String, Object> backendMap = buildBackendMap(backend);
        Map<String, Object> modelMap = buildModelMap(model, sampling);

        if (backend == null && model == null) {
            LOGGER.warn("[EDP-LLM-CONFIG] backend/model config is null; LLM configuration SKIPPED");
        }

        List<String> skillDirs = (skillsDir != null && Files.exists(skillsDir))
                ? List.of(skillsDir.toString())
                : List.of();

        String skillMode = actrule != null && actrule.getSkillMode() != null ? actrule.getSkillMode() : "all";

        Map<String, Object> kvStoreConfig = buildKvStoreConfig();
        // EDPA 的 todo 持久化后端恒为统一 Redis KV。
        // SPI provider 缺失会导致 core TaskPlanningRail 静默回退 FileTodoStorage，
        // 形成 core 写文件、edp 读 KV 的半残状态且无明确报错可归因。
        // 故在启动路径 fail-fast，把 "todo=KV" 立为被守卫的不变量而非接线巧合。
        if (!TodoStorageFactory.hasProvider("kv")) {
            throw new IllegalStateException("EDPA-TODO-KV-PROVIDER-MISSING: TodoStorageFactory 未加载到 'kv' provider，"
                    + "请检查 agent-core jar 的 META-INF/services/com.openjiuwen.harness.tools.TodoStorageProvider "
                    + "是否在 classpath");
        }
        String todoStorageType = "kv";
        LOGGER.info("[EDPA-DIAG] DeepAgent todoStorageType=kv, kvStore=redis");

        // FEAT-042 §5.2 maxIterations 四级优先：
        // 实例声明 override > 全局 deep-agent.max-iterations > actrule.maxSteps > 默认 15
        int resolvedMaxIterations;
        if (maxIterationsOverride != null && maxIterationsOverride > 0) {
            resolvedMaxIterations = maxIterationsOverride;
        } else if (actrule != null && actrule.getMaxSteps() != null && actrule.getMaxSteps() > 0) {
            resolvedMaxIterations = actrule.getMaxSteps();
        } else {
            resolvedMaxIterations = 15;
        }
        LOGGER.info("[EDPA-DIAG] maxIterations resolved={} (override={}, actrule.maxSteps={})",
                resolvedMaxIterations, maxIterationsOverride,
                actrule != null ? actrule.getMaxSteps() : null);

        // FEAT-042 §5.3 workspacePath：声明值直接用，null 时维持 DeepAgentConfig 默认 "./"
        String resolvedWorkspacePath = workspacePath != null ? workspacePath : "./";

        return DeepAgentConfig.builder().systemPrompt(systemPrompt != null ? systemPrompt : "")
                .maxIterations(resolvedMaxIterations)
                .workspacePath(resolvedWorkspacePath)
                .enableTaskLoop(
                        actrule != null && actrule.getEnableTaskLoop() != null ? actrule.getEnableTaskLoop() : false)
                .enableTaskPlanning(true).skillDirectories(skillDirs).skillMode(skillMode).model(modelMap)
                // 不注入 permissions / permissionHost：权限拦截 Rail 由护栏插件构造并注册
                // （见 FEAT-040 §3.1），重复注入会形成两条并存的权限 Rail。
                .backend(backendMap).todoStorageType(todoStorageType).kvStoreConfig(kvStoreConfig).build();
    }

    /**
     * 构建后端配置 Map（provider/apiKey/apiBase/timeout 等）。
     *
     * @param backend 后端配置（可能为 null）
     * @return 后端配置 Map，若 backend 为 null 则返回空 Map
     */
    private static Map<String, Object> buildBackendMap(EdpaSpringBootConfig.BackendConfig backend) {
        Map<String, Object> backendMap = new LinkedHashMap<>();
        if (backend != null) {
            LOGGER.info(
                    "[EDP-LLM-CONFIG] applied backend config: clientProvider={}, apiBase={}, timeout={}, "
                            + "maxRetries={}, verifySsl={}",
                    backend.getClientProvider(), backend.getApiBase(), backend.getTimeout(),
                    backend.getMaxRetries(), backend.isVerifySsl());
            backendMap.put("provider", backend.getClientProvider());
            backendMap.put("client_provider", backend.getClientProvider());
            backendMap.put("apiKey", backend.getApiKey());
            backendMap.put("api_key", backend.getApiKey());
            backendMap.put("baseUrl", backend.getApiBase());
            backendMap.put("apiBase", backend.getApiBase());
            backendMap.put("api_base", backend.getApiBase());
            backendMap.put("timeout", backend.getTimeout());
            backendMap.put("max_retries", backend.getMaxRetries());
            backendMap.put("verify_ssl", backend.isVerifySsl());
            backendMap.put("headers", backend.getHeaders());
            LOGGER.info("[EDP-LLM-CONFIG] backend headers={}", backend.getHeaders());
            if (backend.getSslCert() != null && !backend.getSslCert().isBlank()) {
                backendMap.put("ssl_cert", backend.getSslCert());
            }
            if (backend.getClientId() != null && !backend.getClientId().isBlank()) {
                backendMap.put("client_id", backend.getClientId());
            }
        }
        return backendMap;
    }

    /**
     * 构建模型配置 Map（model/thinking/temperature/top_p）。
     *
     * @param model 模型配置（可能为 null）
     * @param sampling LLM 采样参数（可能为 null）
     * @return 模型配置 Map，若 model 为 null 则返回空 Map
     */
    private static Map<String, Object> buildModelMap(EdpaSpringBootConfig.ModelConfig model,
            EdpConfig.LlmSampling sampling) {
        Map<String, Object> modelMap = new LinkedHashMap<>();
        if (model != null) {
            modelMap.put("model", model.getModel());
            modelMap.put("model_name", model.getModel());
            if (model.getThinking() != null) {
                modelMap.put("thinking", Map.of("type", model.getThinking().getType()));
            }
            if (sampling != null) {
                modelMap.put("temperature", sampling.getTemperature());
                modelMap.put("top_p", sampling.getTopP());
            }
        }
        return modelMap;
    }

    /**
     * 构建面向 agent-core 的 kvStoreConfig（FEAT-053：经统一接口实例注入）。
     *
     * <p>结构: {type: "redis", conf: {redis_client}}。
     * agent-core 的 RedisKVStoreProvider.resolveRedisClient() 优先消费 conf.redis_client
     * （统一装配的 RuntimeRedisClient 实例，不再创建裸 Jedis 直连）；
     * 连接创建、池化与拓扑路由归 agent-runtime 适配层。统一装配在 EDPA 装配期完成，
     * 此处必取到非 null 实例，kvStore 确定性供给（不再回落 file 存储）。</p>
     *
     * @return kvStoreConfig Map（非空，恒含 redis_client）
     */
    private static Map<String, Object> buildKvStoreConfig() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("redis_client", EdpaRedisAccess.requireRedisClient());
        Map<String, Object> kvStoreConfig = new LinkedHashMap<>();
        kvStoreConfig.put("type", "redis");
        kvStoreConfig.put("conf", conf);
        LOGGER.info("[EDPA-DIAG] Injected unified Redis client (RuntimeRedisClient) into agent-core kvStore conf");
        return kvStoreConfig;
    }

    // 包级可见供单测直达（issue #420 评审：发布点在真实注册路径上需可验证）
    static void registerSkills(DeepAgent deepAgent, Path skillsDir, String agentName) {
        if (skillsDir == null || !Files.exists(skillsDir)) {
            LOGGER.info("Skill load skipped: skills directory not found or not configured");
            return;
        }
        ensureSkillSysOperationId(deepAgent, agentName);
        deepAgent.getAgent().registerSkill(skillsDir.toString());
        // issue #420：skill 注册成功即发布根目录，供 otel 侧 span 归属解析（SkillAttributionResolver）
        SkillDirectoryBridge.register(skillsDir);
        boolean hasSkill = deepAgent.getAgent().getSkillUtil() != null
                && deepAgent.getAgent().getSkillUtil().hasSkill();
        int skillCount = hasSkill ? deepAgent.getAgent().getSkillUtil().getSkillManager().count() : 0;
        List<String> skillNames = hasSkill
                ? deepAgent.getAgent().getSkillUtil().getSkillManager().getNames()
                : List.of();
        LOGGER.info("Skill load completed: hasSkill={}, skillCount={}, skillNames={}, dir={}", hasSkill, skillCount,
                skillNames, skillsDir);
    }

    private static void ensureSkillSysOperationId(DeepAgent deepAgent, String agentName) {
        Object config = deepAgent.getAgent().getConfig();
        if (config instanceof ReActAgentConfig reactConfig && reactConfig.getSysOperationId() == null) {
            reactConfig.setSysOperationId(agentName);
        }
    }

    // ===== 诊断方法 =====

    /**
     * Gets the deep agent.
     *
     * @return the result
     */
    public DeepAgent getDeepAgent() {
        return deepAgent;
    }

    /**
     * Gets the edp config.
     *
     * @return the result
     */
    public EdpConfig getEdpConfig() {
        return edpConfig;
    }

    /**
     * Gets the governance config.
     *
     * @return the result
     */
    public GovernanceConfig getGovernanceConfig() {
        return governanceConfig;
    }

    /**
     * Gets the spring boot config.
     *
     * @return the result
     */
    public EdpaSpringBootConfig getSpringBootConfig() {
        return springBootConfig;
    }

    /**
     * Gets the scenario home path.
     *
     * @return the result
     */
    public Path getScenarioHomePath() {
        return scenarioHomePath;
    }
}
