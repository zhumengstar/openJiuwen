/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.config;

import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.tools.CronToolBackend;
import com.openjiuwen.harness.tools.browser.BrowserAgentRuntime;
import com.openjiuwen.swarm.server.runtime.agent.HistoryAwareCoreAgentHandler;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreExternalProperties;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.app.config.llm.LlmConfigResolver;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.swarm.common.ModelConfiguration;
import com.openjiuwen.swarm.common.ModelConfiguration.ModelProfile;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.McpConfig;
import com.openjiuwen.swarm.server.agent.SwarmAgentFactory;
import com.openjiuwen.swarm.server.agent.CodeAgentComponents;
import com.openjiuwen.swarm.server.runtime.agent.AgentPoolKey;
import com.openjiuwen.swarm.server.runtime.agent.HandlerAgentRuntime;
import com.openjiuwen.swarm.server.runtime.agent.PooledAgentHandler;
import com.openjiuwen.swarm.server.runtime.agent.PooledCoreRunnerLifecycle;
import com.openjiuwen.swarm.server.runtime.agent.ReloadableAgentHandler;
import com.openjiuwen.swarm.server.runtime.skill.SkillManager;
import com.openjiuwen.swarm.agents.tools.SwarmMultimodalBackend;
import com.openjiuwen.swarm.agents.tools.ManagedCommandRuntime;
import com.openjiuwen.swarm.agents.tools.SwarmToolRuntimeBindings;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;

/**
 * Registers the swarm {@link AgentHandler} bean.
 *
 * <p>With this single bean registered, the runtime's auto-configuration
 * exposes the full service surface:
 * <ul>
 *   <li>{@code GET /health} provides the process / agent readiness probe</li>
 *   <li>{@code POST /v1/query} provides non-streaming and SSE chat</li>
 *   <li>{@code POST /v1/reset_conversation} cancels active streams and clears a session</li>
 * </ul>
 *
 * <p>JiuwenSwarm-owned tools and rails are assembled by {@link SwarmAgentFactory}.
 * Process-owned Cron, browser, multimodal and team runtimes are injected through
 * {@link SwarmToolRuntimeBindings} when corresponding beans are available.
 *
 * <p>The handler is registered even before a model exists. Model resolution is
 * delayed until a request acquires its runtime, allowing the WebUI to persist the
 * first model configuration without restarting AgentServer.
 *
 * @since 0.2.0
 */
@Configuration
public class SwarmAgentConfiguration {
    private static final Logger log = LoggerFactory.getLogger(SwarmAgentConfiguration.class);

    private static final String SWARM_AGENT_ID = "swarm-deep-agent";

    /** Process-owned skill catalog used by RPCs and agent-pool revision tracking. */
    @Bean
    SkillManager skillManager() {
        return new SkillManager();
    }

    /** Shared Runner survives entry eviction and is stopped after the Agent handler. */
    @Bean(destroyMethod = "close")
    PooledCoreRunnerLifecycle pooledCoreRunnerLifecycle(ObjectProvider<ExternalSvcAdapterRegistrar> registrars) {
        return new PooledCoreRunnerLifecycle(registrars.getIfAvailable(ExternalSvcAdapterRegistrar::noop));
    }

    /**
     * Creates the swarm agent handler backed by a {@link DeepAgent}.
     *
     * <p>This matches the python jiuwenswarm default: the swarm product runtime
     * uses DeepAgent (not ReActAgent) as the base agent, carrying rails,
     * subagents, progressive tools, task loop, workspace and sys_operation.
     *
     * <p>The agent is built from JiuwenSwarm's shared model configuration. MCP external services,
     * when configured under {@code openjiuwen.service.external.mcp}, are passed
     * into the {@link com.openjiuwen.harness.schema.config.DeepAgentConfig} at
     * build time so they are registered with the Runner during agent init.
     *
     * @param llmConfigResolver the LLM configuration resolver
     * @param externalSvcAdapterRegistrarProvider external service registrar provider
     * @return the swarm agent handler
     */
    @Bean
    AgentHandler swarmAgentHandler(LlmConfigResolver llmConfigResolver,
        ObjectProvider<ExternalSvcAdapterRegistrar> externalSvcAdapterRegistrarProvider,
        ObjectProvider<AgentCoreExternalProperties> externalPropertiesProvider,
        ObjectProvider<CronToolBackend> cronBackendProvider,
        ObjectProvider<BrowserAgentRuntime> browserRuntimeProvider,
        ObjectProvider<TeamToolRuntime> teamToolRuntimeProvider,
        ObjectProvider<SwarmMultimodalBackend> multimodalBackendProvider,
        ObjectProvider<PluginHostConfiguration.PluginHostLifecycle> pluginHostLifecycleProvider,
        SkillManager skillManager, PooledCoreRunnerLifecycle coreRunnerLifecycle) {
        // The model client built below must resolve Cordis plugin slots, which only
        // exist after PluginHostLifecycle has started the plugin host. Resolving the
        // provider here forces that bean ahead of this handler; without it Spring may
        // initialize the handler first and the model silently falls back to the legacy
        // host client (plugin JAR never serves the request path).
        PluginHostConfiguration.PluginHostLifecycle pluginHostLifecycle =
                pluginHostLifecycleProvider.getIfAvailable();
        if (pluginHostLifecycle != null) {
            log.info("Cordis plugin host initialized before agent handler; "
                + "model capability will resolve through plugin slots");
        } else {
            log.warn("Cordis plugin host unavailable; agent handler model falls back "
                + "to legacy static registration");
        }
        // The delegate factory re-reads model configuration, MCP servers, and runtime
        // bindings on every invocation so a rebuild (runtime plugin JAR replacement,
        // see ReloadableAgentHandler) assembles a fresh agent pool from current
        // state — Model resolves its client eagerly, so only a rebuilt agent picks
        // up a swapped model plugin factory.
        java.util.function.Supplier<AgentHandler> delegateFactory = () -> {
            // The WebUI text MVP excludes planning and subagents, but configured MCP
            // servers participate in the same tool loop as first-party tools. DeepAgent's
            // task-loop execution path must remain enabled: in agent-core it owns model
            // invocation, tool dispatch and streaming; without it DeepAgent only emits
            // local metadata.
            List<McpServerConfig> mcps = collectMcpServers(externalPropertiesProvider.getIfAvailable());
            SwarmToolRuntimeBindings runtimeBindings = new SwarmToolRuntimeBindings(
                    cronBackendProvider.getIfUnique(), browserRuntimeProvider.getIfUnique(),
                    null, "leader", multimodalBackendProvider.getIfUnique(),
                    teamToolRuntimeProvider.getIfUnique());
            PooledAgentHandler pooled = PooledAgentHandler.route(key -> CompletableFuture.completedFuture(
                    createRuntime(key, llmConfigResolver, mcps, runtimeBindings, coreRunnerLifecycle)));
            log.info("Swarm mode-aware Agent handler built, mcpCount={}", mcps.size());
            return pooled;
        };
        ReloadableAgentHandler reloadable = ReloadableAgentHandler.wrap(delegateFactory,
                swapped -> {
                    if (swapped instanceof PooledAgentHandler pooled) {
                        skillManager.bindAgentManager(pooled.agentManager());
                    }
                });
        reloadable.start();
        // Bind the skill manager to the active generation's agent manager so skill
        // RPCs and revision tracking keep working; the swap callback above re-binds
        // it after every rebuild.
        AgentHandler initialDelegate = reloadable.activeDelegate();
        if (initialDelegate instanceof PooledAgentHandler pooled) {
            skillManager.bindAgentManager(pooled.agentManager());
        }
        return reloadable;
    }

    /**
     * Admin driver for the E2A {@code plugins.reload} method: replaces a
     * plugin JAR via the Cordis plugin host and rebuilds the agent handler
     * so the swap takes effect for new requests. Only available when the
     * plugin host started and a model-configured agent handler exists.
     *
     * <p>The returned instance also starts a {@link
     * com.openjiuwen.swarm.server.runtime.plugin.PluginDropWatcher} that
     * auto-replaces on file drop, so the operator contract is simply
     * "copy the new JAR into {@code <dataDir>/plugins/bundled/}" — no
     * E2A call required. The bean's destroy method stops the watcher.
     */
    @Bean(destroyMethod = "stopDropWatcher")
    com.openjiuwen.swarm.server.runtime.plugin.PluginReloadService pluginReloadService(
            ObjectProvider<PluginHostConfiguration.PluginHostLifecycle> pluginHostLifecycleProvider,
            AgentHandler swarmAgentHandler) {
        PluginHostConfiguration.PluginHostLifecycle lifecycle = pluginHostLifecycleProvider.getIfAvailable();
        if (lifecycle == null || lifecycle.host() == null
                || !(swarmAgentHandler instanceof ReloadableAgentHandler reloadable)) {
            return null;
        }
        com.openjiuwen.swarm.server.runtime.plugin.PluginReloadService service =
                new com.openjiuwen.swarm.server.runtime.plugin.PluginReloadService(
                        lifecycle.host(), reloadable);
        service.startDropWatcher();
        return service;
    }

    private static HandlerAgentRuntime createRuntime(AgentPoolKey key, LlmConfigResolver llmConfigResolver,
            List<McpServerConfig> mcps, SwarmToolRuntimeBindings runtimeBindings,
            PooledCoreRunnerLifecycle lifecycle) {
        ModelProfile profile = ModelConfiguration.resolve(key.modelName()).orElseThrow(
                () -> new IllegalStateException("Requested model is not configured"));
        ResolvedLlmConfig llmConfig = mergeModelProfile(llmConfigResolver.resolve(), profile);
        Path workspace = workspace(key.workspace());
        // Core rails also register resources by AgentCard ID, not just by tool ID.
        // An overlapping replacement generation must not share that ownership key.
        String agentId = SWARM_AGENT_ID + "-" + key.diagnosticId() + "-" + java.util.UUID.randomUUID();
        ManagedCommandRuntime commands = new ManagedCommandRuntime(workspace, System.getenv());
        SwarmToolRuntimeBindings scopedBindings = runtimeBindings.withCommandRuntime(commands);
        if ("code".equals(key.workMode())) {
            CodeAgentComponents components = new CodeAgentComponents(workspace, scopedBindings);
            com.openjiuwen.extensions.trajectory.TrajectoryRail trajectoryRail =
                    com.openjiuwen.swarm.agents.harness.AgentObservability.createTrajectoryRail();
            try {
                DeepAgent agent = SwarmAgentFactory.buildCode(agentId, llmConfig,
                        withTrajectoryRail(components.rails(), trajectoryRail), mcps,
                        components.tools(), components.subagents(), workspace);
                return new HandlerAgentRuntime(
                        new HistoryAwareCoreAgentHandler(agent, lifecycle, trajectoryRail),
                        () -> closeRuntimeResources(components, commands), commands::cancelActive);
            } catch (RuntimeException | Error error) {
                closeRuntimeResources(components, commands);
                throw error;
            }
        }
        com.openjiuwen.extensions.trajectory.TrajectoryRail trajectoryRail =
                com.openjiuwen.swarm.agents.harness.AgentObservability.createTrajectoryRail();
        try {
            DeepAgent agent = SwarmAgentFactory.build(agentId, agentId, "JiuwenSwarm Deep agent",
                    llmConfig,
                    trajectoryRail != null ? List.of(trajectoryRail) : List.of(),
                    mcps, true, scopedBindings, workspace);
            return new HandlerAgentRuntime(
                    new HistoryAwareCoreAgentHandler(agent, lifecycle, trajectoryRail), commands,
                    commands::cancelActive);
        } catch (RuntimeException | Error error) {
            commands.close();
            throw error;
        }
    }

    private static List<Object> withTrajectoryRail(List<Object> rails,
            com.openjiuwen.extensions.trajectory.TrajectoryRail trajectoryRail) {
        if (trajectoryRail == null) {
            return rails;
        }
        List<Object> combined = new java.util.ArrayList<>(rails);
        combined.add(trajectoryRail);
        return combined;
    }

    private static void closeRuntimeResources(CodeAgentComponents components, ManagedCommandRuntime commands) {
        try {
            components.close();
        } finally {
            commands.close();
        }
    }

    private static Path workspace(String configured) {
        Path fallback = com.openjiuwen.swarm.common.Paths.getAgentWorkspaceDir().toAbsolutePath().normalize();
        if (configured == null || configured.isBlank()) {
            return fallback;
        }
        try {
            Path candidate = Path.of(configured).toAbsolutePath().normalize();
            if (Files.isSymbolicLink(candidate) || !Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("project workspace must be an existing normal directory");
            }
            return candidate.toRealPath();
        } catch (IOException | SecurityException error) {
            throw new IllegalArgumentException("project workspace cannot be resolved", error);
        }
    }

    static ResolvedLlmConfig mergeModelProfile(ResolvedLlmConfig base, ModelProfile profile) {
        return ResolvedLlmConfig.builder()
                .provider(profile.provider())
                .apiKey(profile.apiKey())
                .apiBase(profile.apiBase())
                .modelName(profile.modelName())
                .sslVerify(profile.verifySsl())
                .systemPrompt(base.getSystemPrompt())
                .temperature(profile.temperature())
                .topP(profile.topP())
                .timeout(profile.timeout())
                .contextWindowLimit(base.getContextWindowLimit())
                .maxIterations(base.getMaxIterations())
                .build();
    }

    /**
     * Collects MCP server configurations from external service properties.
     *
     * <p>In the DeepAgent pathway, MCP servers are declared in
     * {@link com.openjiuwen.harness.schema.config.DeepAgentConfig#getMcps()}
     * at build time, not registered post-construction via an ability manager.
     *
     * @param externalProperties external service properties, may be {@code null}
     * @return the list of MCP server configurations to register
     */
    private static List<McpServerConfig> collectMcpServers(AgentCoreExternalProperties externalProperties) {
        java.util.LinkedHashMap<String, McpServerConfig> result = new java.util.LinkedHashMap<>();
        if (externalProperties != null && externalProperties.getMcp() != null
                && externalProperties.getMcp().getServers() != null) {
            for (AgentCoreExternalProperties.McpServer server : externalProperties.getMcp().getServers()) {
                if (server.getServerName() == null || server.getServerName().isBlank()) {
                    continue;
                }
                McpServerConfig config = McpServerConfig.builder()
                        .serverId(server.getServerId()).serverName(server.getServerName())
                        .serverPath(server.getServerPath()).clientType(server.getClientType())
                        .params(server.getParams() == null ? Map.of() : server.getParams())
                        .callTimeoutSeconds(server.getTimeoutMs() == null ? null : server.getTimeoutMs() / 1000.0D)
                        .build();
                config.normalizeServerId();
                result.put(mcpKey(config), config);
            }
        }
        for (McpConfig.McpServerConfig configured : McpConfig.buildEnabledMcpServerConfigs(Config.getConfig(),
                SWARM_AGENT_ID)) {
            McpServerConfig config = toAgentCoreMcp(configured);
            String key = mcpKey(config);
            if (result.putIfAbsent(key, config) != null) {
                log.warn("Ignoring duplicate MCP server configuration, serverName={}", config.getServerName());
            }
        }
        result.values().forEach(config -> log.info("Collected MCP server for swarm DeepAgent, "
                + "serverId={}, serverName={}, clientType={}", config.getServerId(), config.getServerName(),
                config.getClientType()));
        return List.copyOf(result.values());
    }

    static McpServerConfig toAgentCoreMcp(McpConfig.McpServerConfig source) {
        Object timeout = source.params() == null ? null : source.params().get("timeout_s");
        Double timeoutSeconds = timeout instanceof Number number ? number.doubleValue() : null;
        McpServerConfig config = McpServerConfig.builder()
                .serverId(source.serverId()).serverName(source.serverName()).serverPath(source.serverPath())
                .clientType(source.clientType()).params(source.params() == null ? Map.of() : source.params())
                .authHeaders(source.authHeaders() == null ? Map.of() : source.authHeaders())
                .connectTimeoutSeconds(timeoutSeconds).callTimeoutSeconds(timeoutSeconds).build();
        config.normalizeServerId();
        return config;
    }

    private static String mcpKey(McpServerConfig config) {
        return config.getServerId() == null || config.getServerId().isBlank()
                ? config.getServerName() : config.getServerId();
    }
}
