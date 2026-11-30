/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.rails.context_engineer.ContextProcessorRail;
import com.openjiuwen.harness.rails.security.SecurityRail;
import com.openjiuwen.harness.rails.skills.SkillUseRail;
import com.openjiuwen.harness.rails.SysOperationRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import com.openjiuwen.swarm.agents.harness.common.rails.JiuSwarmStreamEventRail;
import com.openjiuwen.swarm.agents.harness.common.rails.MultimodalImageRail;
import com.openjiuwen.swarm.agents.harness.common.rails.hooks.UserHookRail;
import com.openjiuwen.swarm.agents.harness.code.prompt.CodePromptBuilder;
import com.openjiuwen.swarm.agents.harness.team.rails.TeamModelPromptRail;
import com.openjiuwen.swarm.agents.tools.SwarmToolContext;
import com.openjiuwen.swarm.agents.tools.SwarmToolRegistry;
import com.openjiuwen.swarm.agents.tools.SwarmToolRuntimeBindings;
import com.openjiuwen.swarm.common.HooksConfig;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.plugin.host.ModelServiceRegistry;
import com.openjiuwen.swarm.plugin.spi.ModelService;
import com.openjiuwen.swarm.server.agent.prompt.ResponsePromptRail;
import com.openjiuwen.swarm.server.agent.prompt.RuntimePromptRail;
import com.openjiuwen.swarm.server.agent.prompt.SwarmPromptTemplates;
import com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheModelProvider;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds a {@link DeepAgent} for the swarm agent service.
 *
 * <p>This matches the python jiuwenswarm default: {@code create_adapter(mode="agent")}
 * resolves to {@code JiuWenSwarmDeepAdapter}, which in turn calls
 * {@code create_deep_agent(...)} to produce a {@code DeepAgent} instance.
 * ReActAgent is only used in the runtime demo for simple single-agent scenarios;
 * the swarm product runtime uses DeepAgent as the base agent type, carrying
 * rails, subagents, progressive tools, task loop, workspace and sys_operation.
 *
 * <p>JiuwenSwarm prompt rails, permission checks, first-party tools, MCP servers
 * and optional process-owned runtime backends are wired into the
 * {@link DeepAgentConfig} before {@link HarnessFactory#createDeepAgent} is called.
 *
 * @since 0.2.0
 */
public final class SwarmAgentFactory {

    private static final Logger LOG = LoggerFactory.getLogger(SwarmAgentFactory.class);

    private static final String SWARM_AGENT_ID = "swarm-deep-agent";
    private static final String LANGUAGE = "zh-CN";

    private SwarmAgentFactory() {
    }

    /**
     * Builds a DeepAgent from resolved LLM configuration.
     *
     * @param config the resolved LLM configuration
     * @return the configured DeepAgent
     */
    public static DeepAgent build(ResolvedLlmConfig config) {
        return build(SWARM_AGENT_ID, SWARM_AGENT_ID, "JiuwenSwarm Deep agent", config);
    }

    /**
     * Builds a DeepAgent with explicit identity.
     *
     * @param agentId the agent identifier
     * @param name the agent display name
     * @param description the agent description
     * @param config the resolved LLM configuration
     * @return the configured DeepAgent
     */
    public static DeepAgent build(String agentId, String name, String description, ResolvedLlmConfig config) {
        return build(agentId, name, description, config, List.of(), true);
    }

    /**
     * Builds a DeepAgent with optional rails, MCP servers and task-loop control.
     *
     * @param agentId the agent identifier
     * @param name the agent display name
     * @param description the agent description
     * @param config the resolved LLM configuration
     * @param rails the rails to register on the agent
     * @param isTaskLoopEnabled when true, invoke/stream use DeepAgent task-loop orchestration
     * @return the configured DeepAgent
     */
    public static DeepAgent build(String agentId, String name, String description, ResolvedLlmConfig config,
        List<Object> rails, boolean isTaskLoopEnabled) {
        return build(agentId, name, description, config, rails, List.of(), isTaskLoopEnabled);
    }

    /**
     * Builds a DeepAgent with optional rails, MCP servers and task-loop control.
     *
     * @param agentId the agent identifier
     * @param name the agent display name
     * @param description the agent description
     * @param config the resolved LLM configuration
     * @param rails the rails to register on the agent
     * @param mcps the MCP server configurations to register
     * @param isTaskLoopEnabled when true, invoke/stream use DeepAgent task-loop orchestration
     * @return the configured DeepAgent
     */
    public static DeepAgent build(String agentId, String name, String description, ResolvedLlmConfig config,
        List<Object> rails, List<McpServerConfig> mcps, boolean isTaskLoopEnabled) {
        return build(agentId, name, description, config, rails, mcps, isTaskLoopEnabled,
                SwarmToolRuntimeBindings.none());
    }

    /** Build with optional process-owned Cron, browser, multimodal and team runtimes. */
    public static DeepAgent build(String agentId, String name, String description, ResolvedLlmConfig config,
        List<Object> rails, List<McpServerConfig> mcps, boolean isTaskLoopEnabled,
        SwarmToolRuntimeBindings runtimeBindings) {
        return build(agentId, name, description, config, rails, mcps, isTaskLoopEnabled, runtimeBindings,
                Paths.getAgentWorkspaceDir());
    }

    /** Build with process-owned runtimes and an explicit project workspace. */
    public static DeepAgent build(String agentId, String name, String description, ResolvedLlmConfig config,
        List<Object> rails, List<McpServerConfig> mcps, boolean isTaskLoopEnabled,
        SwarmToolRuntimeBindings runtimeBindings, Path workspaceRoot) {
        Path resolvedWorkspace = workspace(workspaceRoot);
        List<Object> tools = new ArrayList<>(SwarmToolRegistry.defaults()
                .build(new SwarmToolContext(resolvedWorkspace, runtimeBindings)));
        return build(agentId, name, description, config, rails, mcps, tools, List.of(), isTaskLoopEnabled,
                resolvedWorkspace);
    }

    /**
     * Builds a DeepAgent with an explicit tool list. This overload is used by
     * compatibility tests and embedders that need to add a scoped provider set.
     */
    public static DeepAgent build(String agentId, String name, String description, ResolvedLlmConfig config,
        List<Object> rails, List<McpServerConfig> mcps, List<Object> tools, boolean isTaskLoopEnabled) {
        return build(agentId, name, description, config, rails, mcps, tools, List.of(), isTaskLoopEnabled);
    }

    /** Build with explicit tools and public Agent Runtime subagent specifications. */
    public static DeepAgent build(String agentId, String name, String description, ResolvedLlmConfig config,
        List<Object> rails, List<McpServerConfig> mcps, List<Object> tools, List<Object> subagents,
        boolean isTaskLoopEnabled) {
        return build(agentId, name, description, config, rails, mcps, tools, subagents, isTaskLoopEnabled,
                Paths.getAgentWorkspaceDir());
    }

    /** Build with explicit tools, subagents, and a project-scoped workspace root. */
    public static DeepAgent build(String agentId, String name, String description, ResolvedLlmConfig config,
        List<Object> rails, List<McpServerConfig> mcps, List<Object> tools, List<Object> subagents,
        boolean isTaskLoopEnabled, Path workspaceRoot) {
        return buildWithPrompt(agentId, name, description, config, rails, mcps, tools, subagents,
                isTaskLoopEnabled, workspaceRoot, SwarmPromptTemplates.identityAndTaskExecution());
    }

    /** Build the code profile with its stable coding prompt and project-scoped components. */
    public static DeepAgent buildCode(String agentId, ResolvedLlmConfig config, List<Object> rails,
            List<McpServerConfig> mcps, List<Object> tools, List<Object> subagents, Path workspaceRoot) {
        return buildWithPrompt(agentId, "JiuwenSwarm Code agent", "Project-scoped coding agent", config,
                rails, mcps, tools, subagents, true, workspaceRoot, CodePromptBuilder.buildCodeSystemPrompt());
    }

    private static DeepAgent buildWithPrompt(String agentId, String name, String description,
            ResolvedLlmConfig config, List<Object> rails, List<McpServerConfig> mcps, List<Object> tools,
            List<Object> subagents, boolean isTaskLoopEnabled, Path workspaceRoot, String systemPrompt) {
        Path resolvedWorkspace = workspace(workspaceRoot);
        String workspacePath = resolvedWorkspace.toString();
        List<String> skillDirectories = List.of(Paths.getAgentSkillsDir().toAbsolutePath().normalize().toString());
        // Core's resource manager is process-global. Tool names stay public and stable,
        // but each runtime generation must own distinct resources and workspace closures.
        String toolScope = "swarm.instance." + UUID.randomUUID();
        List<Object> resolvedTools = new ArrayList<>();
        if (tools != null) {
            for (Object candidate : tools) {
                resolvedTools.add(candidate instanceof Tool tool ? new ScopedAgentTool(toolScope, tool) : candidate);
            }
        }
        List<Object> agentRails = defaultRails(rails, skillDirectories, resolvedWorkspace);
        // WebUI context-compression switch: append the dialogue compressor rail
        // so overlong single-agent contexts compact automatically. Re-read per
        // build, so toggling takes effect from the next turn on. Null keeps the
        // build byte-for-byte identical to the always-off behavior.
        ContextProcessorRail compressionRail = ContextCompressionRails.buildSingleAgentRail(config);
        if (compressionRail != null) {
            agentRails.add(compressionRail);
        }
        DeepAgentConfig agentConfig = DeepAgentConfig.builder()
            .systemPrompt(systemPrompt)
            .maxIterations(config.getMaxIterations())
            .language(LANGUAGE)
            .workspacePath(workspacePath)
            .tools(resolvedTools)
            .rails(agentRails)
            .mcps(mcps != null ? mcps : new ArrayList<>())
            .subagents(subagents == null ? new ArrayList<>() : new ArrayList<>(subagents))
            .skillDirectories(skillDirectories)
            .skillMode("all")
            .enableSkillDiscovery(true)
            .model(buildModel(config))
            .restrictToWorkDir(true)
            .enableTaskLoop(isTaskLoopEnabled)
            .enableTaskPlanning(false)
            .addGeneralPurposeAgent(false)
            // Ascend KV cache affinity: enabled only when the resolved model
            // rides the AscendAffinity provider AND the WebUI master switch is
            // on. The switch is re-read on every agent build, so turning it
            // off stops hints from the next turn on.
            .isEnableKvCacheAffinity(isAscendAffinityModel(config)
                    && KvCacheModelProvider.isKvCacheAffinityEnabled())
            .build();
        AgentCard card = AgentCard.builder().id(agentId).name(name).description(description).build();
        Workspace workspace = Workspace.builder().rootPath(workspacePath).language(LANGUAGE).build();
        DeepAgent agent = HarnessFactory.createDeepAgent(card, agentConfig, workspace);
        // Bug fix: HarnessFactory.registerToolInstances only registers tools with
        // ResourceMgr, not AbilityManager. DeepAgent.registerHarnessTool is the
        // public forwarder that adds the ToolCard to AbilityManager.tools; without
        // it, the LLM emits tool_call.name="todo_modify" but dispatch fails with
        // "Tool instance not found" because AbilityManager.tools is empty.
        registerToolsWithAbilityManager(agent, resolvedTools);
        return agent;
    }

    /**
     * Backfill {@code AbilityManager.tools} via DeepAgent's public
     * {@code registerHarnessTool} forwarder. Mirrors Python's single-dict
     * semantics where the same tool instance is visible to both ResourceMgr
     * and AbilityManager.
     */
    private static void registerToolsWithAbilityManager(DeepAgent agent, List<Object> tools) {
        if (agent == null || tools == null || tools.isEmpty()) {
            return;
        }
        for (Object tool : tools) {
            if (tool instanceof Tool toolInstance && toolInstance.getCard() != null) {
                agent.registerHarnessTool(toolInstance);
            }
        }
    }

    /**
     * Builds the LLM model from resolved configuration.
     *
     * <p>When a Cordis plugin host is active (i.e. {@link ModelServiceRegistry}
     * returns a service), defers to it and returns the model the plugin built.
     * Otherwise falls back to the historical static-registration path,
     * matching the Python 0.2.5 contract exactly (plan §4.6).
     *
     * @param config the resolved LLM configuration
     * @return the configured model
     */
    /**
     * Register the JiuwenSwarm model client provider with agent-core-java.
     *
     * <p>agent-core-java 0.1.15+ validates {@code clientProvider} against the
     * client registry when a {@link ModelClientConfig} is built, so the swarm
     * provider must be registered before any model configuration is created.
     */
    public static void ensureSwarmModelProviderRegistered() {
        DefaultModelClientFactories.ensureRegistered();
        Model.registerFactory(new Model.ModelClientFactory() {
            @Override
            public String providerName() {
                return SwarmOpenAiCompatibleModelClient.PROVIDER_NAME;
            }

            @Override
            public SwarmOpenAiCompatibleModelClient create(ModelRequestConfig modelConfig,
                    ModelClientConfig clientConfig) {
                return new SwarmOpenAiCompatibleModelClient(modelConfig, clientConfig);
            }
        });
    }

    /**
     * Whether the resolved model declares Ascend KV cache affinity capability.
     *
     * <p>Mirrors the Python fail-closed synthesis: affinity is enabled only
     * for the {@code AscendAffinity} provider; anything else keeps the
     * protocol off so hints never reach an incompatible endpoint.</p>
     *
     * @param config resolved model config
     * @return true when the provider is AscendAffinity
     */
    private static boolean isAscendAffinityModel(ResolvedLlmConfig config) {
        String provider = config == null || config.getProvider() == null
                ? ""
                : config.getProvider().trim();
        return com.openjiuwen.swarm.common.KvCacheAffinityConfig.isAscendAffinityProvider(provider);
    }

    private static Model buildModel(ResolvedLlmConfig config) {
        ModelService pluginService = ModelServiceRegistry.currentOrNull();
        if (pluginService != null) {
            try {
                LOG.info("pluginService build");
                return pluginService.build(config);
            } catch (RuntimeException ex) {
                LOG.warn("Cordis ModelService build failed; falling back to legacy static "
                        + "registration: {}", ex.getMessage());
            }
        }
        ensureSwarmModelProviderRegistered();
        Map<String, Object> extraFields = isAscendAffinityModel(config)
            ? Map.of("extensions", Map.of("kv_cache", Map.of("mode", "affinity")))
            : Map.of();
        ModelClientConfig clientConfig = ModelClientConfig.builder()
            .clientProvider(SwarmOpenAiCompatibleModelClient.PROVIDER_NAME)
            .apiKey(config.getApiKey())
            .apiBase(config.getApiBase())
            .timeout(config.getTimeout().toMillis() / 1000.0D)
            .verifySsl(config.isSslVerify())
            .extraFields(extraFields)
            .build();
        ModelRequestConfig requestConfig = ModelRequestConfig.builder()
            .modelName(config.getModelName())
            .build();
        return new Model(clientConfig, requestConfig);
    }

    private static List<Object> defaultRails(List<Object> requestedRails, List<String> skillDirectories,
            Path workspaceRoot) {
        List<Object> result = new ArrayList<>();
        result.add(new RuntimePromptRail());
        result.add(new ResponsePromptRail());
        result.add(new JiuSwarmStreamEventRail());
        result.add(new TeamModelPromptRail());
        result.add(new MultimodalImageRail());
        result.add(new SysOperationRail());
        result.add(new SkillUseRail(skillDirectories, "all"));
        result.add(new SecurityRail());
        result.add(new SwarmPermissionRail(workspaceRoot));
        HooksConfig.Config hooksConfig = HooksConfig.loadHooksConfig();
        if (!hooksConfig.events().isEmpty() && !hooksConfig.disableAllHooks()) {
            result.add(new UserHookRail(hooksConfig));
        }
        if (requestedRails != null) {
            for (Object rail : requestedRails) {
                if (rail != null && result.stream().filter(Objects::nonNull)
                        .noneMatch(existing -> existing.getClass().equals(rail.getClass()))) {
                    result.add(rail);
                }
            }
        }
        return result;
    }

    private static Path workspace(Path workspaceRoot) {
        Path value = workspaceRoot == null ? Paths.getAgentWorkspaceDir() : workspaceRoot;
        return value.toAbsolutePath().normalize();
    }
}
