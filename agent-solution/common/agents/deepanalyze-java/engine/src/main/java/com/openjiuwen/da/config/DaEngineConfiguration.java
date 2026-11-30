/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import com.openjiuwen.agents.reactrails.observability.ReactRailsObservability;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.singleagent.runbudget.RunBudgetConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxIsolationConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.core.sysop.sandbox.SandboxClient;
import com.openjiuwen.da.assembly.asset.ResourceText;
import com.openjiuwen.da.assembly.compression.DaCompressionPromptRail;
import com.openjiuwen.da.assembly.sysprompt.BaseSystemPromptTemplateSource;
import com.openjiuwen.da.assembly.sysprompt.DaSystemPromptAssembler;
import com.openjiuwen.da.autoconfigure.DaDataPlaneAutoConfiguration.DaOwnDataSourceBridgeMarker;
import com.openjiuwen.da.autoconfigure.DaDataPlaneAutoConfiguration.DaReportChannelSupport;
import com.openjiuwen.da.autoconfigure.DaRecordProperties;
import com.openjiuwen.da.budget.DaRunBudgetWirer;
import com.openjiuwen.da.compat.DaSharedPgRepository;
import com.openjiuwen.da.compat.TodoProgressRail;
import com.openjiuwen.da.estimation.DaComplexityEstimator;
import com.openjiuwen.da.estimation.EstimationThresholds;
import com.openjiuwen.da.factory.DaAgentFactory;
import com.openjiuwen.da.handler.DaAgentHandler;
import com.openjiuwen.da.loopguard.DaLoopGuardRail;
import com.openjiuwen.da.ownstore.DaAgentSkillStore;
import com.openjiuwen.da.plugin.DaPluginLoader;
import com.openjiuwen.da.plugin.DaPluginTools;
import com.openjiuwen.da.record.DaExecutionRecordWriter;
import com.openjiuwen.da.record.DaRecordingObserverFactory;
import com.openjiuwen.da.security.DaFileWhitelistValidator;
import com.openjiuwen.da.skill.DaBuiltinSkillInstaller;
import com.openjiuwen.da.skill.DaSkillMaterializer;
import com.openjiuwen.da.todos.DaOwnDataSourceBridge;
import com.openjiuwen.da.todos.DaOwnPgTodoStorageProvider;
import com.openjiuwen.da.toolcontext.DaReservedArgsRail;
import com.openjiuwen.da.toolcontext.DaServiceTools;
import com.openjiuwen.da.toolcontext.DaToolContextRail;
import com.openjiuwen.da.workflow.DaWorkflowRunner;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.rails.ProgressiveToolRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.subagents.SubAgentConfig;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubRuntimeAccess;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreExternalProperties;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreSandboxClientFactory;
import com.openjiuwen.service.adapters.agentcore.external.DefaultAgentCoreSandboxClientFactory;
import com.openjiuwen.service.adapters.common.security.ExternalOutboundSecuritySupport;
import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;
import com.openjiuwen.service.spec.spi.AgentHandler;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * DA Agent Spring Bean 配置（EDP 先例 EdpEngineConfiguration 形态）。
 *
 * <p>注册 {@link AgentHandler} Bean（单实例单 Handler 约束，容器只认一个）；
 * 暴露 DaInitResult / AgentCard / DeepAgentConfig 三 Bean 供 per-Task 工厂使用。
 * 装配产物的最终承载：系统提示词成品写入 systemPrompt；压缩面三态互斥——
 * 结构化压缩开启时挂 StructuredCompactProcessor 路线，否则装配线开关开启时经
 * DaCompressionPromptRail 挂载装配成品、关闭时装配 core 原生 ContextProcessorRail
 * （preset），逐字节红线由互斥装配从机制上保证。</p>
 *
 * @since 0.1.1
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DaProperties.class)
public class DaEngineConfiguration {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaEngineConfiguration.class);
    private static final String BASE_SYSTEM_PROMPT_LOCATION =
            "classpath:prompt-assets/system-prompt/base-system-prompt.md";
    private static final String FRAMEWORK_ACTRULE_LOCATION = "classpath:governance/actrule.yaml";
    private static final String SCENARIOS_ROOT = "scenarios";
    private static final String ACTRULE_RELATIVE_PATH = "governance/actrule.yaml";
    private static final String KV_TYPE_REDIS = "redis";
    private static final String REDIS_TYPE_STANDALONE = "standalone";
    private static final String SYSOP_ID = com.openjiuwen.da.tools.DaSkillToolsMount.SYSOP_ID;
    private static final String SYSOP_OWNER = "deepanalyze-host";
    private static final String PROVIDER_KEY = "client_provider";
    private static final String API_KEY_KEY = "api_key";
    private static final String BASE_URL_KEY = "base_url";
    private static final String API_BASE_KEY = "api_base";
    private static final String BACKEND_CONNECT_TIMEOUT_KEY = "connect_timeout_seconds";
    private static final String BACKEND_STREAM_IDLE_KEY = "stream_idle_seconds";
    private static final String BACKEND_MAX_RETRIES_KEY = "max_retries";
    private static final Set<String> READ_ONLY_PLUGIN_TOOLS = Set.of("doc_grep", "expand", "glob", "grep",
            "kb_search", "list_directories", "list_files", "list_pushed_content", "list_skills", "notebook_read",
            "read_file", "search_files", "wiki_browse");

    @Autowired
    private ObjectProvider<MiddlewareProperties> middlewarePropertiesProvider;

    @Autowired
    private ObjectProvider<AgentCoreExternalProperties> externalPropertiesProvider;

    @Autowired
    private ObjectProvider<AgentCoreSandboxClientFactory> sandboxClientFactoryProvider;

    @Autowired
    private ObjectProvider<CredentialDecryptor> credentialDecryptorProvider;

    @Autowired
    private org.springframework.core.env.Environment environment;

    /** ext 技能中心运行期访问组件（runtime-access.enabled=true 时由 ext 自动装配建好并启动）。 */
    @Autowired
    private ObjectProvider<SkillHubRuntimeAccess> skillHubAccessProvider;

    private DaInitResult cachedInitResult;
    private DaPluginTools cachedPluginTools = DaPluginTools.none();

    /**
     * 启动期工具契约校验——shipped tool-metadata.yaml 装载即校验（fail-fast：
     * 契约表腐坏不带上线；消费面入口 {@code ToolMetadataLoader}）。
     *
     * @param daToolContracts 工具契约清单（tool-metadata.yaml 已装载）
     * @return 契约条目数（仅用于启动日志观测）
     */
    @Bean
    int daToolContractCount(java.util.List<com.openjiuwen.agents.reactrails.toolkit.ToolContract> daToolContracts) {
        int count = daToolContracts.size();
        LOGGER.info("da tool contracts loaded count={} (tool-metadata.yaml)", count);
        return count;
    }

    /**
     * 工具契约清单（tool-metadata.yaml 装载一次,tools manifest 端点复用）。
     *
     * @param resourceLoader 资源加载器
     * @return 契约清单
     */
    @Bean
    java.util.List<com.openjiuwen.agents.reactrails.toolkit.ToolContract> daToolContracts(
            org.springframework.core.io.ResourceLoader resourceLoader) {
        String yaml = com.openjiuwen.da.assembly.asset.ResourceText.read(resourceLoader,
                "classpath:tools/tool-metadata.yaml");
        return com.openjiuwen.agents.reactrails.toolkit.ToolMetadataLoader.load(yaml);
    }

    /**
     * 装配输入组聚合 bean（daAgentHandler 参数收拢）。
     *
     * @param products 提示词装配产物
     * @param resourceLoader 资源加载器
     * @param agentName Agent 名称（spring.application.name）
     * @return 装配输入组
     */
    @Bean
    AssemblyInputs daAssemblyInputs(DaPromptAssemblyProducts products,
            ResourceLoader resourceLoader,
            @Value("${spring.application.name:deepanalyze-agent}") String agentName) {
        return new AssemblyInputs(products, resourceLoader, agentName);
    }

    /**
     * Handler 数据面依赖组聚合 bean（daAgentHandler 参数收拢）。
     *
     * @param recordingFactories 记录装饰工厂
     * @param reportSupport 报告通道支撑
     * @param recordWriters 记录写者
     * @param recordProps 记录配置
     * @param skillPlane 技能面依赖组（仓储＋物化器）
     * @return 依赖组
     */
    @Bean
    HandlerDataPlane daHandlerDataPlane(
            ObjectProvider<DaRecordingObserverFactory> recordingFactories,
            ObjectProvider<DaReportChannelSupport> reportSupport,
            ObjectProvider<DaExecutionRecordWriter> recordWriters,
            ObjectProvider<DaRecordProperties> recordProps,
            SkillPlaneProviders skillPlane) {
        return new HandlerDataPlane(recordingFactories, reportSupport, recordWriters,
                recordProps, skillPlane.skillStores(), skillPlane.materializers());
    }

    /**
     * 技能面依赖组聚合 bean（daHandlerDataPlane 参数收拢）。
     *
     * @param skillStores 技能仓储
     * @param materializers 技能物化器
     * @return 技能面依赖组
     */
    @Bean
    SkillPlaneProviders daSkillPlaneProviders(ObjectProvider<DaAgentSkillStore> skillStores,
            ObjectProvider<DaSkillMaterializer> materializers) {
        return new SkillPlaneProviders(skillStores, materializers);
    }

    /**
     * 创建并初始化 DA AgentHandler Bean。
     *
     * @param properties DA 宿主配置
     * @param assembly 装配输入组（提示词产物＋资源加载器＋Agent 名称）
     * @param bridgeMarkers todos 数据源桥标记（装配序前提）
     * @param dataPlane Handler 数据面依赖组（记录装饰/报告通道/写者/配置/
     *                  技能仓储与物化器，FEAT-069）
     * @param sharedRepositories 共享 PG 仓储（无 Bean 时保持文件加载语义）
     * @return 已初始化的 AgentHandler Bean
     */
    @Bean
    AgentHandler daAgentHandler(DaProperties properties, AssemblyInputs assembly,
            ObjectProvider<DaOwnDataSourceBridgeMarker> bridgeMarkers,
            HandlerDataPlane dataPlane, ObjectProvider<DaSharedPgRepository> sharedRepositories) {
        // B5 修复：先强制桥标记初始化（数据源注入先于三段式推导）
        bridgeMarkers.ifAvailable(marker -> {
        });
        prepareBuiltinSkills(properties, dataPlane.materializers(), dataPlane.skillStores());
        DaPluginLoader.LoadResult pluginLoadResult = preparePlugins(properties, dataPlane.skillStores(),
                sharedRepositories.getIfAvailable());
        validateBackend(properties);
        Optional<RunBudgetConfig> runBudget = resolveRunBudget(properties);
        DaAgentBuildContext context = new DaAgentBuildContext(DeepAgentConfig.builder());
        List<SubAgentConfig> pluginSubagents = selectPluginSubagents(pluginLoadResult,
                environment.getProperty("deepanalyze.subagents.enabled", Boolean.class, true));
        context.getConfigBuilder().subagents(new ArrayList<>(pluginSubagents));
        DeepAgentConfig config = buildDeepAgentConfig(properties, assembly.products(),
                assembly.resourceLoader(), context, runBudget);
        enrichPluginSubagents(pluginSubagents, config, properties);
        AgentCard card = AgentCard.builder().id(assembly.agentName())
                .name(assembly.agentName()).description("DeepAnalyze Agent instance")
                .build();
        DeepAgent deepAgent = HarnessFactory.createDeepAgent(card, config, null);
        deepAgent.ensureInitialized();
        DaAgentFactory.keepRunningOnToolError(deepAgent.getAgent());
        attachCompressionRail(context, assembly.products(), deepAgent, properties.getCompression());
        runBudget.ifPresent(budget -> DaRunBudgetWirer.registerRail(deepAgent.getAgent(), budget));
        ReactRailsObservability.install(deepAgent.getAgent());
        registerAgentRails(deepAgent, properties);
        attachWorkflow(properties, deepAgent);
        com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider skillHub =
                com.openjiuwen.da.tools.DaSkillHubAccess.resolve(
                        skillHubAccessProvider == null ? null : skillHubAccessProvider.getIfAvailable());
        LOGGER.info("skill hub access {}", skillHub == null ? "absent (skill_hub_* report not configured)"
                : "wired (" + skillHub.getClass().getSimpleName() + ")");
        attachEmbeddedTools(properties, deepAgent, config,
                new HandlerDataPlane(dataPlane.recordingFactories(),
                        dataPlane.reportSupport(), dataPlane.recordWriters(), dataPlane.recordProps(),
                        dataPlane.skillStores(), dataPlane.materializers()), skillHub);
        DaServiceTools serviceTools = DaServiceTools.load(properties.getToolServices());
        serviceTools.attach(deepAgent);
        com.openjiuwen.da.tools.DaProgressiveTools.attachIfEnabled(properties.getProgressiveTool(), deepAgent);
        DaPluginTools pluginTools = DaPluginTools.start(pluginLoadResult.tools(), properties.getPlugins());
        cachedPluginTools = pluginTools;
        pluginTools.attach(deepAgent);
        resolvePluginSubagentTools(pluginSubagents);
        DaAgentFactory.registerPluginTaskTool(deepAgent);
        DaAgentHandler handler = buildHandler(properties, assembly.products(), deepAgent, assembly.agentName(),
                dataPlane.recordingFactories().getIfAvailable());
        cachedInitResult = new DaInitResult(deepAgent, config, card, deepAgent.getAgent(),
                assembly.products().compressionPrompt().orElse(null), serviceTools, runBudget.orElse(null),
                skillHub, pluginTools);
        return handler;
    }

    @PreDestroy
    void closePluginTools() {
        cachedPluginTools.close();
    }

    // 内置技能安装：先完成 DB 启动对账；已有 DB 行名（含停用行）不由随包资产复活
    static DaBuiltinSkillInstaller.InstallReport prepareBuiltinSkills(DaProperties properties,
            ObjectProvider<DaSkillMaterializer> materializers, ObjectProvider<DaAgentSkillStore> skillStores) {
        materializers.ifAvailable(materializer ->
                LOGGER.debug("skill materializer initialized before built-in skill install"));
        String configured = properties.getSkills().getLocalFallbackDir();
        DaAgentSkillStore store = skillStores.getIfAvailable();
        Set<String> databaseSkillNames = store == null ? Set.of() : store.findAllNames();
        return DaBuiltinSkillInstaller.install(
                java.nio.file.Path.of(configured.isBlank() ? "skills" : configured), databaseSkillNames);
    }

    // 声明式插件与内置技能共用聚合目录，在技能注册前完成固定快照安装
    static DaPluginLoader.LoadResult preparePlugins(DaProperties properties,
            ObjectProvider<DaAgentSkillStore> skillStores) {
        return preparePlugins(properties, skillStores, null);
    }

    static DaPluginLoader.LoadResult preparePlugins(DaProperties properties,
            ObjectProvider<DaAgentSkillStore> skillStores, DaSharedPgRepository repository) {
        String configuredSkills = properties.getSkills().getLocalFallbackDir();
        Path skillsRoot = Path.of(configuredSkills.isBlank() ? "skills" : configuredSkills);
        String configuredPlugins = properties.getPlugins().getRoot();
        Path pluginsRoot = Path.of(configuredPlugins.isBlank() ? "./plugins" : configuredPlugins);
        DaAgentSkillStore store = skillStores.getIfAvailable();
        Set<String> databaseSkillNames = store == null ? Set.of() : store.findAllNames();
        DaPluginLoader.LoadResult result = DaPluginLoader.load(pluginsRoot, skillsRoot, databaseSkillNames, repository);
        LOGGER.info("declarative plugins loaded plugins={} skills={} subagents={}",
                result.pluginCount(), result.skillCount(), result.subagents().size());
        return result;
    }

    static List<SubAgentConfig> selectPluginSubagents(DaPluginLoader.LoadResult result, boolean isEnabled) {
        if (isEnabled) {
            return result.subagents();
        }
        if (!result.subagents().isEmpty()) {
            LOGGER.warn("plugin subagents disabled by configuration count={}", result.subagents().size());
        }
        return List.of();
    }

    static void enrichPluginSubagents(List<SubAgentConfig> subagents, DeepAgentConfig mainConfig,
            DaProperties properties) {
        for (SubAgentConfig subagent : subagents) {
            subagent.setSysOperation(mainConfig.getSysOperation());
            propagatePermissionConfig(subagent, mainConfig);
            if (properties.getToolContext().isEnabled()) {
                List<Object> rails = new ArrayList<>(subagent.getRails());
                addRailIfAbsent(rails, new DaToolContextRail(
                        Set.copyOf(properties.getToolContext().getConditionalTools()),
                        Set.copyOf(properties.getToolContext().getWebTools())));
                addRailIfAbsent(rails, new DaReservedArgsRail());
                subagent.setRails(rails);
            }
        }
    }

    // 权限经 SubAgentConfig 字段下沉：core 在每个子 Agent 实例上独立构建
    // PermissionInterruptRail/PermissionEngine（工作目录取子 Agent 自己的
    // workspace 根，宿主与策略沿用主 Agent 同一份），不再向子 Agent rails
    // 塞共享 rail 实例，避免并发子 Agent 的许可判定与中断状态互相串扰
    private static void propagatePermissionConfig(SubAgentConfig subagent, DeepAgentConfig mainConfig) {
        if (mainConfig.getPermissions() == null || subagent.getPermissions() != null) {
            return;
        }
        subagent.setPermissions(new LinkedHashMap<>(mainConfig.getPermissions()));
        subagent.setPermissionHost(mainConfig.getPermissionHost());
    }

    private static void addRailIfAbsent(List<Object> rails, Object rail) {
        if (rail != null && rails.stream().noneMatch(rail.getClass()::isInstance)) {
            rails.add(rail);
        }
    }

    // 自定义子 Agent 不继承父工具；主工具全部挂载后按声明名解析为实际工具实例
    static void resolvePluginSubagentTools(List<SubAgentConfig> subagents) {
        for (SubAgentConfig subagent : subagents) {
            Object declared = subagent.getMetadata().get(DaPluginLoader.DECLARED_TOOLS_METADATA);
            if (!(declared instanceof List<?> toolNames)) {
                continue;
            }
            List<Object> resolved = new ArrayList<>();
            boolean isReadOnly = Boolean.TRUE.equals(
                    subagent.getMetadata().get(DaPluginLoader.READ_ONLY_METADATA));
            for (Object toolName : toolNames) {
                if (!(toolName instanceof String name)) {
                    continue;
                }
                if (isReadOnly && !READ_ONLY_PLUGIN_TOOLS.contains(name)) {
                    LOGGER.warn("read-only plugin subagent tool rejected agent={} tool={}",
                            subagent.getAgentCard().getName(), name);
                    continue;
                }
                Tool tool = com.openjiuwen.core.runner.Runner.resourceMgr().getTool(name);
                if (tool == null) {
                    LOGGER.warn("plugin subagent tool unavailable agent={} tool={}",
                            subagent.getAgentCard().getName(), name);
                    continue;
                }
                resolved.add(tool);
            }
            subagent.setTools(resolved);
        }
    }

    // 单例路径 rail 挂载组（循环护栏/工具上下文/内置五件 + 会话记忆 rail）
    private static void registerAgentRails(DeepAgent deepAgent, DaProperties properties) {
        if (properties.getLoopGuard().isEnabled()) {
            deepAgent.getAgent().registerRail(new DaLoopGuardRail());
            LOGGER.info("DaLoopGuardRail registered (loop-guard.enabled=true)");
        }
        if (properties.getToolContext().isEnabled()) {
            deepAgent.getAgent().registerRail(
                    new DaToolContextRail(Set.copyOf(properties.getToolContext().getConditionalTools()),
                            Set.copyOf(properties.getToolContext().getWebTools())));
            // 会话 / 租户保留键只进本次执行，不进历史和权限确认问句
            deepAgent.getAgent().registerRail(new com.openjiuwen.da.toolcontext.DaReservedArgsRail());
            LOGGER.info("DaToolContextRail registered (tool-context.enabled=true)");
        }
        // 与 per-Task 路径共用的 rail；预算 rail 在本路径已紧跟压缩 rail 挂过
        DaAgentFactory.registerSharedRails(deepAgent, new TodoProgressRail(), Optional.empty());
        deepAgent.getAgent().registerRail(new com.openjiuwen.da.toolcontext.DaRuntimeConfigRail());
    }

    // 工作流运行器装配（开关关闭时仅建运行器不挂工具）
    private void attachWorkflow(DaProperties properties, DeepAgent deepAgent) {
        DaWorkflowRunner workflowRunner = new DaWorkflowRunner(
                DaWorkflowRunner.defaultMemberFactory(properties), properties.getWorkflow().getParallelism(),
                properties.getWorkflow().getRunTimeoutSeconds());
        if (properties.getWorkflow().isEnabled()) {
            com.openjiuwen.da.workflow.DaWorkflowTools.attach(deepAgent, workflowRunner, daTaskBoard(properties),
                    DaWorkflowRunner.delegateExecutor(properties),
                    com.openjiuwen.da.tools.DaEmbeddedTools.resolveBaseRoot(deepAgent, properties));
        }
    }

    /**
     * 委托任务板 Bean（进程级单例；close 由 Spring 推断销毁——shutdown 线程池）。
     *
     * @param properties DA 宿主配置（并发取 workflow.parallelism）
     * @return 任务板
     */
    @Bean(destroyMethod = "close")
    com.openjiuwen.da.workflow.DaTaskBoard daTaskBoard(DaProperties properties) {
        return new com.openjiuwen.da.workflow.DaTaskBoard(properties.getWorkflow().getParallelism());
    }

    /**
     * 暴露全量初始化产物 Bean（per-Task 工厂输入，依赖 Handler Bean 保证初始化先行）。
     *
     * @param daAgentHandler Handler Bean（确保初始化完成）
     * @return 初始化产物
     */
    @Bean
    DaInitResult daInitResult(AgentHandler daAgentHandler) {
        return cachedInitResult;
    }

    /**
     * 暴露 AgentCard Bean（固定 id，保证 Redis checkpoint key 稳定）。
     *
     * @param daAgentHandler Handler Bean（确保初始化完成）
     * @return AgentCard
     */
    @Bean
    AgentCard daAgentCard(AgentHandler daAgentHandler) {
        return cachedInitResult.getAgentCard();
    }

    /**
     * 暴露原始 DeepAgentConfig Bean（per-Task 模板）。
     *
     * @param daAgentHandler Handler Bean（确保初始化完成）
     * @return 原始 DeepAgentConfig
     */
    @Bean
    DeepAgentConfig daDeepAgentConfig(AgentHandler daAgentHandler) {
        return cachedInitResult.getDeepAgentConfig();
    }

    /**
     * LOCAL 模式工作目录解析（配置根在场优先；缺省口径——"./"≈user.dir）。
     *
     * @param properties DA 宿主配置（workspace 基础根单源）
     * @return 工作目录路径（非空）
     */
    private static String resolveLocalWorkDir(DaProperties properties) {
        String configuredRoot = properties == null ? "" : properties.getWorkspace().getRoot();
        if (configuredRoot != null && !configuredRoot.isBlank()) {
            return configuredRoot;
        }
        String workspacePath = System.getProperty("user.dir");
        return workspacePath == null || workspacePath.isBlank() ? "./" : workspacePath;
    }

    /**
     * restrict-to-work-dir 解析（DA 未暴露配置面——core 默认 false）。
     *
     * @return 目录约束开关（当前恒 false；机制化读取点，将来开放配置只改此处）
     */
    private static boolean resolveRestrictToWorkDir() {
        return false;
    }

    private void attachEmbeddedTools(final DaProperties properties, final DeepAgent deepAgent,
            final DeepAgentConfig config, final HandlerDataPlane dataPlane,
            final com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider skillHub) {
        com.openjiuwen.da.tools.DaEmbeddedTools.attachIfEnabled(properties, deepAgent,
                config.getSysOperation(),
                new com.openjiuwen.da.tools.DaEmbeddedTools.DataPlaneAttachments(
                        reportChannelDecorator(dataPlane.reportSupport(), dataPlane.recordWriters(),
                                dataPlane.recordProps()),
                        dataPlane.skillStores().getIfAvailable(), dataPlane.materializers().getIfAvailable(),
                        skillHub));
    }

    private java.util.function.UnaryOperator<com.openjiuwen.da.tools.env.SessionOutputChannel> reportChannelDecorator(
            org.springframework.beans.factory.ObjectProvider<DaReportChannelSupport> supportProvider,
            org.springframework.beans.factory.ObjectProvider<DaExecutionRecordWriter> writerProvider,
            org.springframework.beans.factory.ObjectProvider<DaRecordProperties> recordPropertiesProvider) {
        var support = supportProvider.getIfAvailable();
        return com.openjiuwen.da.record.DaReportChannelDecorator.of(
                support == null ? null : support.reportRepo(),
                writerProvider.getIfAvailable(),
                recordPropertiesProvider.getIfAvailable(DaRecordProperties::new).isReportsEnabled());
    }

    private DaAgentHandler buildHandler(DaProperties properties, DaPromptAssemblyProducts products,
            DeepAgent deepAgent, String agentName,
            DaRecordingObserverFactory recordingFactory) {
        DaProperties.Estimation estimation = properties.getTurnBudget().getEstimation();
        DaComplexityEstimator estimator = new DaComplexityEstimator(estimation.getSimpleRounds(),
                estimation.getMediumRounds(), estimation.getComplexRounds(), 0,
                new EstimationThresholds(estimation.getThresholds().getScoreMedium(),
                        estimation.getThresholds().getScoreComplex()));
        DaFileWhitelistValidator whitelistValidator =
                new DaFileWhitelistValidator(properties.getSecurity().getFileWhitelist());
        Optional<SandboxClient> decoratedSandbox = resolveDecoratedSandboxClient();
        LOGGER.info("daAgentHandler initialized agentId={} compressionAssembled={} sandboxPath={}", agentName,
                products.compressionPrompt().isPresent(),
                decoratedSandbox.isPresent() ? "governed" : "direct-or-local");
        return new DaAgentHandler(deepAgent.getAgent(), estimator, whitelistValidator,
                properties.getTurnBudget().getEstimation().isEnabled(),
                properties.getToolContext().isEnabled(), recordingFactory);
    }

    private static void attachCompressionRail(DaAgentBuildContext context, DaPromptAssemblyProducts products,
            DeepAgent deepAgent, DaProperties.Compression compression) {
        DaProperties.Compression.Structured structured = compression.getStructured();
        if (structured.isEnabled()) {
            if (products.compressionPrompt().isPresent()) {
                LOGGER.warn("structured compression enabled, assembled compression prompt ignored");
            }
            DaCompressionPromptRail.installStructured(deepAgent,
                    new DaCompressionPromptRail.StructuredCompactSettings(structured.getTriggerTotalTokens(),
                            structured.getCompressionCallMaxTokens(), structured.getMessagesToKeep(),
                            structured.getIdentifierLimit(), structured.getMinMiddleRetentionRatio()),
                    compression.isEnableReload());
            return;
        }
        if (products.compressionPrompt().isPresent()) {
            for (Object rail : context.getAdditionalRails()) {
                if (rail instanceof DaCompressionPromptRail compressionRail) {
                    compressionRail.attachTo(deepAgent);
                }
            }
        } else {
            DaCompressionPromptRail.installNativePreset(deepAgent, compression.isEnableReload());
        }
    }

    /**
     * backend map 合成：把模型超时分层与重试配置并入连接参数 map。
     *
     * <p>键名按 core LlmClientFactory 消费口径（connect_timeout_seconds /
     * stream_idle_seconds / max_retries）；部署面在 backend map 里显式写同键时以
     * 显式值为准（putIfAbsent 不覆盖）；重试键未声明（null）时不写入，取 core
     * 默认值。Map 通道对未知键静默忽略——消费侧未发布时接线不报错不生效，
     * 制品升线后行为自动生效。</p>
     *
     * @param properties DA 宿主配置
     * @return 合并后的 backend map（不改动属性对象持有的原 map）
     */
    static Map<String, Object> mergeBackendChannel(DaProperties properties) {
        Map<String, Object> merged = new LinkedHashMap<>(properties.getModel().getBackend());
        merged.putIfAbsent(BACKEND_CONNECT_TIMEOUT_KEY, properties.getModel().getTimeout().getConnectSeconds());
        merged.putIfAbsent(BACKEND_STREAM_IDLE_KEY, properties.getModel().getTimeout().getStreamIdleSeconds());
        Integer maxRetries = properties.getModel().getRetry().getMaxRetries();
        if (maxRetries != null) {
            merged.putIfAbsent(BACKEND_MAX_RETRIES_KEY, maxRetries);
        }
        return merged;
    }

    /**
     * 弹性预算解析（启动期单点）：显式 max-iterations 压制时给运行期信号
     * （配置面存在该键即算显式，含随包 yml 基线值；判定环境字段注入）。
     *
     * @param properties DA 宿主配置
     * @return 预算配置（未生效为空）
     */
    private Optional<RunBudgetConfig> resolveRunBudget(DaProperties properties) {
        boolean isMaxIterationsExplicit = environment.getProperty("deepanalyze.model.max-iterations") != null;
        if (properties.getTurnBudget().isElasticEnabled() && isMaxIterationsExplicit) {
            LOGGER.warn("elastic turn budget suppressed by explicit deepanalyze.model.max-iterations");
        }
        return DaRunBudgetWirer.resolve(properties, isMaxIterationsExplicit);
    }

    /**
     * 两键关系声明（#476 残余面，2026-10-25 裁定 WARN 级）：轮次完成上限
     * （task-loop.run-timeout-seconds）小于工具卡承诺（workflow.run-timeout-seconds）是
     * 弱不一致而非错误态——启动只告警不打停，两键现值随日志可见供部署方校正。
     *
     * @param taskLoopSeconds 轮次完成上限（秒）
     * @param workflowSeconds 工具卡承诺上限（秒）
     * @return true＝键序倒挂（已告警）
     */
    static boolean warnIfTimeoutKeysInverted(final long taskLoopSeconds, final int workflowSeconds) {
        if (taskLoopSeconds < workflowSeconds) {
            LOGGER.warn("run-timeout keys inverted: deepanalyze.task-loop.run-timeout-seconds={} < "
                    + "deepanalyze.workflow.run-timeout-seconds={} - rounds may abort before the "
                    + "tool-card promise elapses (issue #476 residual face)", taskLoopSeconds, workflowSeconds);
            return true;
        }
        return false;
    }

    private DeepAgentConfig buildDeepAgentConfig(DaProperties properties, DaPromptAssemblyProducts products,
            ResourceLoader resourceLoader, DaAgentBuildContext context, Optional<RunBudgetConfig> runBudget) {
        DaRunTimeout.useSeconds(properties.getTaskLoop().getRunTimeoutSeconds());
        warnIfTimeoutKeysInverted(properties.getTaskLoop().getRunTimeoutSeconds(),
                properties.getWorkflow().getRunTimeoutSeconds());
        products.systemPromptLine().getInjector().inject(resolveSystemPrompt(products, resourceLoader), context);
        products.compressionPrompt()
                .ifPresent(prompt -> products.compressionLine().getInjector().inject(prompt, context));
        DeepAgentConfig.DeepAgentConfigBuilder builder = context.getConfigBuilder()
                .maxIterations(runBudget.map(DaRunBudgetWirer::fallbackMaxIterations)
                        .orElse(properties.getModel().getMaxIterations()))
                .enableTaskLoop(properties.getTaskLoop().isEnabled())
                .enableTaskPlanning(properties.getTaskLoop().isPlanningEnabled())
                // 单轮总时长上限：不设时 core 等一轮完成只等 600 秒，到点截断还报不出原因
                .completionTimeout((double) properties.getTaskLoop().getRunTimeoutSeconds())
                .model(properties.getModel().getModel())
                .backend(mergeBackendChannel(properties))
                .mcps(mergeMcps(properties));
        // 技能目录不交给 core：core 0.1.17 据此挂 SkillUseRail，其兜底注册的 read_file / bash 与 DA 同 id 工具
        // 定义冲突，per-Task 建 agent 即失败；DA 的技能八件直接读 deepanalyze.skills.local-fallback-dir
        applyTodoStorageDerivation(builder, properties);
        SysOperation sysOperation = buildSysOperation(properties);
        // 权限宿主按 sysop 的命令白名单预检 bash：白名单只在 LOCAL 模式生效，SANDBOX 模式传空表
        List<String> shellAllowlist = sysOperation.getMode() == OperationMode.LOCAL
                && sysOperation.getRunConfig() instanceof LocalWorkConfig workConfig
                && workConfig.getShellAllowlist() != null ? workConfig.getShellAllowlist() : List.of();
        buildPermissions(resourceLoader).ifPresent(permissions -> builder.permissions(permissions)
                .permissionHost(DaPermissionHost.create(Path.of(resolveLocalWorkDir(properties)), shellAllowlist,
                        sysOperation)));
        builder.sysOperation(sysOperation);
        List<Object> rails = new ArrayList<>();
        buildProgressiveToolRail(properties).ifPresent(rail -> {
            logProgressiveRail(rail, properties.getProgressiveTool());
            rails.add(rail);
        });
        rails.addAll(buildAskUserRails(properties));
        if (!rails.isEmpty()) {
            builder.rails(List.copyOf(rails));
        }
        attachAskUserToolCard(properties, builder);
        return builder.build();
    }

    /**
     * ask_user 中断 rail 构建（同门控；rail 拦截 ask_user 工具调用发中断挂起，
     * 用户回答经会话 continuation 由 rail 解析回填）。
     *
     * @param properties DA 宿主配置
     * @return rail 单例列表（关闭时为空）
     */
    static List<Object> buildAskUserRails(final DaProperties properties) {
        if (!properties.getAskUser().isEnabled()) {
            return List.of();
        }
        return List.of(new com.openjiuwen.agents.reactrails.toolkit.AskUserArgsNormalizingRail());
    }

    /**
     * ask_user 工具卡挂载（随 config.tools 流入单例与 per-Task 两路径）。
     *
     * @param properties DA 宿主配置
     * @param builder 待挂入的配置构建器
     */
    static void attachAskUserToolCard(final DaProperties properties,
            final DeepAgentConfig.DeepAgentConfigBuilder builder) {
        if (properties.getAskUser().isEnabled()) {
            builder.tools(List.of(new com.openjiuwen.da.tools.DaAskUserTools.AskUserTool()));
            LOGGER.info("ask_user assembled (tool card + AskUserRail)");
        }
    }

    /**
     * 渐进工具披露装配（延迟加载 rail 经 config.rails 通路进入——初始化序列以
     * DeepAgent 为 owner 调 init，事后 registerRail 通路会因 owner 类型不符失败，
     * 故必须在 config 构建期挂入）。
     *
     * @param rail 已构建的渐进披露 rail
     * @param config agent configuration
     */
    private static void logProgressiveRail(final ProgressiveToolRail rail, final DaProperties.ProgressiveTool config) {
        if (rail != null) {
            LOGGER.info("ProgressiveToolRail assembled defaultVisible={} alwaysVisible={} maxLoaded={}",
                    config.getDefaultVisibleTools().size(), config.getAlwaysVisibleTools().size(),
                    config.getMaxLoadedTools());
        }
    }

    /**
     * 按配置构建渐进披露 rail（关闭时返回 null；开启而可见名单全空时 fail-fast——
     * 白名单制过滤下空集等于隐藏全部真工具，属配置腐坏，不带上线）。
     *
     * <p>core 0.1.17 的 rail 只放行"meta 工具 + 常显集 + 会话已装载集"：两个 meta 工具由 DA 挂载
     * （{@link com.openjiuwen.da.tools.DaProgressiveTools}），rail 认不出，须并入常显集；默认可见集也不进
     * 可调用集，一并并入常显集，否则配置为默认可见的工具调不到。</p>
     *
     * @param properties DA 宿主配置
     * @return rail 实例；未启用时为 null
     */
    static java.util.Optional<ProgressiveToolRail> buildProgressiveToolRail(final DaProperties properties) {
        DaProperties.ProgressiveTool config = properties.getProgressiveTool();
        if (!config.isEnabled()) {
            return java.util.Optional.empty();
        }
        List<String> defaultVisible = config.getDefaultVisibleTools();
        List<String> alwaysVisible = config.getAlwaysVisibleTools();
        if (defaultVisible.isEmpty() && alwaysVisible.isEmpty()) {
            throw new IllegalStateException("deepanalyze.progressive-tool.enabled=true requires non-empty "
                    + "default-visible-tools or always-visible-tools "
                    + "(reason=empty-whitelist-hides-all-tools, fail-fast)");
        }
        com.openjiuwen.harness.schema.DeepAgentConfig progressiveConfig =
                new com.openjiuwen.harness.schema.DeepAgentConfig();
        java.util.LinkedHashSet<String> callable = new java.util.LinkedHashSet<>(alwaysVisible);
        callable.addAll(defaultVisible);
        callable.addAll(com.openjiuwen.da.tools.DaProgressiveTools.META_TOOLS);
        progressiveConfig.setProgressiveToolDefaultVisibleTools(defaultVisible);
        progressiveConfig.setProgressiveToolAlwaysVisibleTools(List.copyOf(callable));
        progressiveConfig.setProgressiveToolMaxLoadedTools(config.getMaxLoadedTools());
        return java.util.Optional.of(
                new ProgressiveToolRail(progressiveConfig));
    }

    private static List<com.openjiuwen.core.foundation.tool.mcp.McpServerConfig> mergeMcps(
            final DaProperties properties) {
        List<com.openjiuwen.core.foundation.tool.mcp.McpServerConfig> merged =
                new ArrayList<>(properties.getMcps());
        merged.addAll(DaMcpsFileLoader.load(properties.getMcpsFile()));
        if (!merged.isEmpty()) {
            LOGGER.info("mcps merged: spring={} file={} total={}", properties.getMcps().size(),
                    merged.size() - properties.getMcps().size(), merged.size());
        }
        return List.copyOf(merged);
    }

    private String resolveSystemPrompt(DaPromptAssemblyProducts products, ResourceLoader resourceLoader) {
        return products.systemPrompt().orElseGet(() -> new DaSystemPromptAssembler()
                .assemble(new BaseSystemPromptTemplateSource(
                        ResourceText.read(resourceLoader, BASE_SYSTEM_PROMPT_LOCATION)).load(), List.of()));
    }

    static void validateBackend(DaProperties properties) {
        Map<String, Object> backend = properties.getModel().getBackend();
        List<String> missing = new ArrayList<>();
        if (isBlankValue(backend.get(PROVIDER_KEY))) {
            missing.add(PROVIDER_KEY);
        }
        if (isBlankValue(backend.get(API_KEY_KEY))) {
            missing.add(API_KEY_KEY);
        }
        if (isBlankValue(backend.get(BASE_URL_KEY)) && isBlankValue(backend.get(API_BASE_KEY))) {
            missing.add(BASE_URL_KEY);
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("deepanalyze.model.backend incomplete missing=" + missing
                    + " reason=core-would-silently-drop-incomplete-backend (fail-fast)");
        }
    }

    private static boolean isBlankValue(Object value) {
        return value == null || String.valueOf(value).isBlank();
    }

    /**
     * 三段式待办存储推导（FEAT-069 §3.6）——① todo-storage=da_own_pg 且
     * 数据源可用：SPI 类型直传（TTL 配置透传）；② 否则 redis checkpointer
     * 在场：既有推导逐字节不变（D1 未定案期间常态）；③ 否则 file。
     *
     * @param builder 配置构造器
     * @param properties DA 宿主配置
     */
    void applyTodoStorageDerivation(DeepAgentConfig.DeepAgentConfigBuilder builder,
            DaProperties properties) {
        String configured = properties.getTaskLoop().getTodoStorage();
        if (DaOwnPgTodoStorageProvider.TYPE_NAME.equals(configured)
                && DaOwnDataSourceBridge.isInjected()) {
            Map<String, Object> conf = new LinkedHashMap<>();
            int ttlSeconds = properties.getTaskLoop().getTodoTtlSeconds();
            if (ttlSeconds > 0) {
                conf.put("ttlSeconds", ttlSeconds);
            }
            builder.todoStorageType(DaOwnPgTodoStorageProvider.TYPE_NAME)
                    .todoStorageConfig(conf);
            return;
        }
        if (DaOwnPgTodoStorageProvider.TYPE_NAME.equals(configured) && !DaOwnDataSourceBridge.isInjected()) {
            LOGGER.warn("todo-storage=da_own_pg falls back (data source unavailable) -- "
                    + "existing derivation kept");
        }
        Map<String, Object> kvStoreConfig = buildKvStoreConfig();
        builder.kvStoreConfig(kvStoreConfig)
                .todoStorageType(kvStoreConfig.isEmpty() ? "file" : "kv");
    }

    private Map<String, Object> buildKvStoreConfig() {
        MiddlewareProperties middlewareProperties = middlewarePropertiesProvider.getIfAvailable();
        if (middlewareProperties == null
                || !KV_TYPE_REDIS.equals(middlewareProperties.getCheckpointer().getType())) {
            return Map.of();
        }
        String redisRef = middlewareProperties.getCheckpointer().getRedisRef();
        MiddlewareProperties.RedisEndpoint endpoint = middlewareProperties.getRedis().get(redisRef);
        if (endpoint == null) {
            throw new IllegalStateException(
                    "checkpointer.type=redis but redis endpoint missing redisRef=" + redisRef);
        }
        String password = decryptRequired(endpoint.getEncryptedPassword(), redisRef);
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("host", endpoint.getHost());
        conf.put("port", endpoint.getPort());
        if (password != null && !password.isBlank()) {
            conf.put("password", password);
        }
        createPooledRedisClient(endpoint, password).ifPresent(client -> conf.put("redis_client", client));
        Map<String, Object> kvStoreConfig = new LinkedHashMap<>();
        kvStoreConfig.put("type", KV_TYPE_REDIS);
        kvStoreConfig.put("conf", conf);
        return kvStoreConfig;
    }

    private String decryptRequired(String encrypted, String redisRef) {
        if (encrypted == null || encrypted.isBlank()) {
            return encrypted;
        }
        CredentialDecryptor decryptor = credentialDecryptorProvider.getIfAvailable();
        if (decryptor == null) {
            throw new IllegalStateException("redis encrypted-password configured but no CredentialDecryptor bean"
                    + " redisRef=" + redisRef + " (fail-fast: refusing to ship ciphertext as plaintext)");
        }
        return decryptor.decrypt(encrypted);
    }

    /**
     * 创建带连接池的 Redis 客户端（EDP 先例：testOnBorrow/testWhileIdle，
     * 避免裸 Jedis 断连问题）。
     *
     * <p>经 conf.redis_client 键传入 agent-core（RedisKVStoreProvider.resolveRedisClient 优先消费），
     * database 选择随客户端配置生效（多实例共库 keyspace 隔离义务）。非 standalone 形态回退
     * conf.host/port 直连（core 自行创建客户端）并告警。</p>
     *
     * @param endpoint runtime redis 端点配置
     * @param password 已解密密码（可为空）
     * @return UnifiedJedis 实例；创建失败或形态不支持时为 {@link Optional#empty()}
     */
    private static Optional<Object> createPooledRedisClient(MiddlewareProperties.RedisEndpoint endpoint,
            String password) {
        if (!REDIS_TYPE_STANDALONE.equalsIgnoreCase(endpoint.getType())) {
            LOGGER.warn("redis endpoint type={} not standalone, pooled client skipped (core default client used)",
                    endpoint.getType());
            return Optional.empty();
        }
        try {
            return Optional.of(buildPooledClient(endpoint, password));
        } catch (redis.clients.jedis.exceptions.JedisConnectionException ex) {
            LOGGER.warn("failed to create pooled Redis client, falling back to core default: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    private static Object buildPooledClient(MiddlewareProperties.RedisEndpoint endpoint, String password) {
        org.apache.commons.pool2.impl.GenericObjectPoolConfig<redis.clients.jedis.Connection> poolConfig =
                new org.apache.commons.pool2.impl.GenericObjectPoolConfig<>();
        poolConfig.setMaxTotal(16);
        poolConfig.setMaxIdle(8);
        poolConfig.setMinIdle(1);
        poolConfig.setTestOnBorrow(true);
        poolConfig.setTestWhileIdle(true);
        redis.clients.jedis.DefaultJedisClientConfig.Builder builder =
                redis.clients.jedis.DefaultJedisClientConfig.builder();
        int timeoutMs = endpoint.getTimeoutMs() > 0 ? endpoint.getTimeoutMs() : 3000;
        builder.connectionTimeoutMillis(timeoutMs);
        builder.socketTimeoutMillis(timeoutMs);
        if (password != null && !password.isBlank()) {
            builder.password(password);
        }
        if (endpoint.getDatabase() > 0) {
            builder.database(endpoint.getDatabase());
        }
        redis.clients.jedis.HostAndPort hostAndPort =
                new redis.clients.jedis.HostAndPort(endpoint.getHost(), endpoint.getPort());
        redis.clients.jedis.providers.PooledConnectionProvider provider =
                new redis.clients.jedis.providers.PooledConnectionProvider(hostAndPort, builder.build(), poolConfig);
        return new redis.clients.jedis.UnifiedJedis(provider);
    }

    private Optional<Map<String, Object>> buildPermissions(ResourceLoader resourceLoader) {
        DaGuardrailAssembler assembler = new DaGuardrailAssembler();
        if (!resourceLoader.getResource(FRAMEWORK_ACTRULE_LOCATION).exists()) {
            LOGGER.info("framework actrule absent, permissions rail not assembled");
            return Optional.empty();
        }
        Map<String, Object> snapshot = assembler.translate(
                ResourceText.read(resourceLoader, FRAMEWORK_ACTRULE_LOCATION), "framework");
        for (Map.Entry<String, String> scenario : loadScenarioActrules().entrySet()) {
            snapshot = assembler.mergeStricter(snapshot, assembler.translate(scenario.getValue(), scenario.getKey()));
        }
        return Optional.of(snapshot);
    }

    private static Map<String, String> loadScenarioActrules() {
        Path scenariosRoot = Path.of(SCENARIOS_ROOT);
        if (!Files.isDirectory(scenariosRoot)) {
            return Map.of();
        }
        Map<String, String> actrules = new LinkedHashMap<>();
        try (Stream<Path> stream = Files.list(scenariosRoot)) {
            for (Path scenarioDir : stream.filter(Files::isDirectory).toList()) {
                Path actrule = scenarioDir.resolve(ACTRULE_RELATIVE_PATH);
                if (Files.isRegularFile(actrule)) {
                    actrules.put("scenario:" + scenarioDir.getFileName(),
                            Files.readString(actrule, StandardCharsets.UTF_8));
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("scenario actrule scan failed reason=" + ex.getMessage(), ex);
        }
        return actrules;
    }

    /**
     * 构建 sysop 通道并定文件与命令类工具的执行去处（{@link com.openjiuwen.da.tools.DaWorkspaceRouting}）：
     * 沙箱开关关闭 → LOCAL 卡，工具在本地执行；开关打开且配了沙箱地址 → SANDBOX 卡，工具全部经沙箱执行；
     * 开关打开但没配地址 → 仍建 LOCAL 卡（只供技能目录读取等引擎自身用途），工具一律不执行并回提示。
     *
     * @param properties DA 宿主配置（workspace 基础根单源）
     * @return sysop 通道（恒在场）
     */
    private SysOperation buildSysOperation(DaProperties properties) {
        AgentCoreExternalProperties externalProperties = externalPropertiesProvider.getIfAvailable();
        com.openjiuwen.da.tools.DaWorkspaceRouting.Mode mode = sandboxMode(externalProperties);
        if (mode != com.openjiuwen.da.tools.DaWorkspaceRouting.Mode.SANDBOX) {
            // 卡形状机制化对齐 core 缺省富集（F-1 修法）：两值显式读取而非
            // 依赖默认巧合，防未来配置漂移造成卡分叉
            SysOperationCard localCard = SysOperationCard.builder().id(SYSOP_ID).name(SYSOP_ID)
                    .mode(OperationMode.LOCAL)
                    .workConfig(LocalWorkConfig.builder()
                            .workDir(resolveLocalWorkDir(properties))
                            .restrictToSandbox(resolveRestrictToWorkDir())
                            .shellAllowlist(List.copyOf(properties.getEmbeddedTools().getShellAllowlist()))
                            .build())
                    .build();
            SysOperation local = registerHostSysOperation(localCard);
            com.openjiuwen.da.tools.DaWorkspaceRouting.bind(local, mode);
            if (mode == com.openjiuwen.da.tools.DaWorkspaceRouting.Mode.NOT_CONFIGURED) {
                LOGGER.warn("da sysOperation: sandbox is enabled but no sandbox server URL is configured; file and "
                        + "command tools are disabled. Set JIUWENBOX_URL, or turn the sandbox off with "
                        + "OPENJIUWEN_SERVICE_EXTERNAL_SANDBOX_ENABLED=false");
            } else {
                LOGGER.info("da sysOperation configured mode=LOCAL (sandbox switch off)");
            }
            return local;
        }
        AgentCoreExternalProperties.SandboxServer server = externalProperties.getSandbox().getServers().get(0);
        SandboxGatewayConfig gatewayConfig = SandboxGatewayConfig.builder().gatewayUrl(server.getServiceUrl())
                .isolation(SandboxIsolationConfig.builder().containerScope(server.getContainerScope()).build())
                .launcherConfig(SandboxLauncherConfig.builder().launcherType(server.getLauncherType())
                        .sandboxType(server.getSandboxType()).baseUrl(server.getServiceUrl())
                        .onStop(server.getOnStop()).build())
                .build();
        SysOperationCard card = SysOperationCard.builder().id(SYSOP_ID).name(SYSOP_ID).mode(OperationMode.SANDBOX)
                .workConfig(LocalWorkConfig.builder().workDir(resolveLocalWorkDir(properties)).build())
                .gatewayConfig(gatewayConfig).build();
        LOGGER.info("da sysOperation configured mode=SANDBOX serviceUrl={} scope={}", server.getServiceUrl(),
                server.getContainerScope());
        SysOperation sandbox = registerHostSysOperation(card);
        com.openjiuwen.da.tools.DaWorkspaceRouting.bind(sandbox, mode);
        return sandbox;
    }

    /**
     * 沙箱客户端工厂（顶替运行时缺省装配的那个）：运行时的工厂一建就校验沙箱地址，开关打开而没配地址时引擎起不来；
     * 这里只在配了地址时交给运行时的实现，其余情况给一个调用即报“未配置”的工厂（DA 只用它判断治理通道是否可用）。
     *
     * @param externalProperties 外部服务配置
     * @param outboundSecurity 出站安全支持
     * @return 沙箱客户端工厂
     */
    @Bean
    AgentCoreSandboxClientFactory daSandboxClientFactory(
            ObjectProvider<AgentCoreExternalProperties> externalProperties,
            ObjectProvider<ExternalOutboundSecuritySupport> outboundSecurity) {
        return sandboxClientFactory(externalProperties.getIfAvailable(), outboundSecurity.getIfAvailable());
    }

    /**
     * 按执行去处给沙箱客户端工厂：配了地址用运行时的实现，没配给未配置工厂。
     *
     * @param externalProperties 外部服务配置（可空）
     * @param outboundSecurity 出站安全支持（可空）
     * @return 沙箱客户端工厂
     */
    static AgentCoreSandboxClientFactory sandboxClientFactory(AgentCoreExternalProperties externalProperties,
            ExternalOutboundSecuritySupport outboundSecurity) {
        if (sandboxMode(externalProperties) == com.openjiuwen.da.tools.DaWorkspaceRouting.Mode.SANDBOX) {
            return new DefaultAgentCoreSandboxClientFactory(externalProperties, outboundSecurity);
        }
        return new UnconfiguredSandboxClientFactory();
    }

    /**
     * 没配沙箱地址时的沙箱客户端工厂：每个方法都报未配置。
     */
    static final class UnconfiguredSandboxClientFactory implements AgentCoreSandboxClientFactory {
        private static final String MESSAGE = "sandbox server is not configured (JIUWENBOX_URL)";

        @Override
        public SandboxClient create() {
            throw new IllegalStateException(MESSAGE);
        }

        @Override
        public SandboxClient create(String serverId) {
            throw new IllegalStateException(MESSAGE);
        }

        @Override
        public SandboxGatewayConfig configFor(String serverId) {
            throw new IllegalStateException(MESSAGE);
        }
    }

    /**
     * 沙箱开关与地址定执行去处：开关关闭（或没有外部服务配置）为 LOCAL；开关打开时看第一个沙箱服务的地址。
     *
     * @param externalProperties 外部服务配置（可空）
     * @return 执行去处
     */
    public static com.openjiuwen.da.tools.DaWorkspaceRouting.Mode sandboxMode(
            AgentCoreExternalProperties externalProperties) {
        if (externalProperties == null || externalProperties.getSandbox() == null) {
            return com.openjiuwen.da.tools.DaWorkspaceRouting.Mode.LOCAL;
        }
        List<AgentCoreExternalProperties.SandboxServer> servers = externalProperties.getSandbox().getServers();
        String url = servers == null || servers.isEmpty() ? null : servers.get(0).getServiceUrl();
        return com.openjiuwen.da.tools.DaWorkspaceRouting.resolve(externalProperties.getSandbox().isEnabled(), url);
    }

    /**
     * 把宿主 sysop 通道登记进 core 资源管理器并返回登记后的实例：core 0.1.17 的 SkillManager 按
     * sysOperationId 从 Runner.resourceMgr() 取文件通道（取不到即 "sys_operation is not available"）；
     * 文件工具与技能子系统共用同一实例。owner 固定为宿主，per-Task agent 销毁不会释放它。
     *
     * @param card sysop 卡
     * @return 登记后的通道实例
     */
    private static SysOperation registerHostSysOperation(SysOperationCard card) {
        var added = com.openjiuwen.core.runner.Runner.resourceMgr()
                .addSysOperation(card, List.of(card.getId()), SYSOP_OWNER);
        if (added.isErr()) {
            throw new IllegalStateException("da sysOperation register failed id=" + card.getId()
                    + " reason=" + added.msg());
        }
        SysOperation registered = com.openjiuwen.core.runner.Runner.resourceMgr().getSysOperation(card.getId());
        return registered != null ? registered : new SysOperation(card);
    }

    private Optional<SandboxClient> resolveDecoratedSandboxClient() {
        AgentCoreSandboxClientFactory factory = sandboxClientFactoryProvider.getIfAvailable();
        if (factory == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(factory.create());
        } catch (IllegalStateException ex) {
            LOGGER.warn("failed to create DecoratingSandboxClient, fallback to direct mode: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Handler 数据面依赖组（daAgentHandler/attachEmbeddedTools 收拢——参数不超过 5）。
     *
     * @param recordingFactories 记录装饰工厂
     * @param reportSupport 报告通道支撑
     * @param recordWriters 记录写者
     * @param recordProps 记录配置
     * @param skillStores 技能仓储
     * @param materializers 技能物化器
     */
    record HandlerDataPlane(
            ObjectProvider<DaRecordingObserverFactory> recordingFactories,
            ObjectProvider<DaReportChannelSupport> reportSupport,
            ObjectProvider<DaExecutionRecordWriter> recordWriters,
            ObjectProvider<DaRecordProperties> recordProps,
            ObjectProvider<DaAgentSkillStore> skillStores,
            ObjectProvider<DaSkillMaterializer> materializers) {
    }

    /**
     * 装配输入组（daAgentHandler 参数收拢）。
     *
     * @param products 提示词装配产物
     * @param resourceLoader 资源加载器
     * @param agentName Agent 名称（spring.application.name，多实例可区分）
     */
    record AssemblyInputs(DaPromptAssemblyProducts products, ResourceLoader resourceLoader,
            String agentName) {
    }

    /**
     * 技能面依赖组（daHandlerDataPlane 参数收拢）。
     *
     * @param skillStores 技能仓储
     * @param materializers 技能物化器
     */
    record SkillPlaneProviders(ObjectProvider<DaAgentSkillStore> skillStores,
            ObjectProvider<DaSkillMaterializer> materializers) {
    }
}
