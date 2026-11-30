/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import com.openjiuwen.swarm.common.schema.agent.AgentRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.LinkedHashMap;
import java.util.Collections;

/**
 * Code-mode adapter — the code / engineering profile of
 * {@link JiuWenSwarmDeepAdapter}.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/interface_code.py:JiuwenSwarmCodeAdapter}.
 * Extends the deep-mode adapter and configures the code-mode
 * specific rails (LSP, project memory, coding memory, worktree)
 * + tool cards + sub-agents (explore / plan / code / browser) that
 * the code profile uses.</p>
 *
 * @since 0.2.5
 */
public class JiuwenSwarmCodeAdapter extends JiuWenSwarmDeepAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(JiuwenSwarmCodeAdapter.class);

    /**
     * Fixed rail name set used for dynamic-rail deduplication. Mirrors
     * Python's {@code _FIXED_RAIL_NAMES}.
     */
    public static final Set<String> FIXED_RAIL_NAMES = Set.of(
            "RuntimePromptRail", "ResponsePromptRail",
            "JiuSwarmStreamEventRail", "SecurityRail",
            "LspRail", "ProjectMemoryRail", "PermissionInterruptRail",
            "ContextProcessorRail", "SysOperationRail",
            "CodingMemoryRail", "MemoryForbiddenRail",
            "AgentModeRail", "StructuredAskUserRail",
            "ConfirmInterruptRail", "FileSystemRail");

    /** Single source-of-truth: code-agent writes the project root
     * (not the workspace). Matches Python's
     * {@code self._is_code_agent = True}. */
    private final boolean isCodeAgent = true;

    /** Override for runtime prompt language; defaults to "en". */
    private volatile String runtimeLanguageOverride;

    /** Force the English runtime prompt for code mode. Matches
     * Python's {@code self._force_english_runtime_prompt = True}. */
    private final boolean forceEnglishRuntimePrompt = true;
    private volatile Map<String, Object> codeConfig = Map.of();

    public JiuwenSwarmCodeAdapter() {
        super();
    }

    /**
     * Code-mode rail list: the 5 base rails + the code-specific
     * {@code CodeAgentModeRail} + {@code LspRail} +
     * {@code ProjectMemoryRail} + {@code CodingMemoryRail}.
     * Mirrors Python's code-mode fixed-rail set.
     */
    @Override
    protected List<Object> buildRails(Map<String, Object> config, String mode) {
        List<Object> rails = new ArrayList<>(super.buildRails(config, mode));
        String workspacePath = com.openjiuwen.swarm.common.Paths
                .getAgentWorkspaceDir().toAbsolutePath().normalize().toString();
        rails.add(new com.openjiuwen.harness.rails.LspRail());
        rails.add(new com.openjiuwen.swarm.agents.harness.common.rails.ProjectMemoryRail(
                projectDir == null ? workspacePath : projectDir, "en", 60_000, List.of()));
        rails.add(CodingMemoryRailBuilder.buildCodingMemoryRail(projectDir, workspacePath, config));
        rails.add(new com.openjiuwen.swarm.agents.harness.common.rails.MemoryForbiddenRail());
        rails.add(new com.openjiuwen.swarm.agents.harness.common.rails.StructuredAskUserRail("en"));
        rails.add(new com.openjiuwen.swarm.agents.harness.code.rails.CodeAgentModeRail());
        rails.add(new com.openjiuwen.swarm.agents.harness.code.rails.CodeTaskPlanningRail());
        rails.add(new com.openjiuwen.swarm.agents.harness.code.rails.PlanApprovalInterruptRail());
        rails.add(new com.openjiuwen.swarm.agents.harness.code.rails.CodeConfirmInterruptRail(
                List.of("switch_mode")));
        return rails;
    }

    @Override
    protected List<Object> buildSubagents(Map<String, Object> config, String mode) {
        List<Object> subagents = new ArrayList<>();
        subagents.add(com.openjiuwen.harness.subagents.ExploreAgentFactory.buildExploreAgentConfig("en"));
        subagents.add(com.openjiuwen.harness.subagents.PlanAgentFactory.buildPlanAgentConfig("en"));
        if (subagentEnabled(config, "code_agent")) {
            subagents.add(com.openjiuwen.harness.subagents.CodeAgentFactory.buildCodeAgentConfig("en"));
        }
        return subagents;
    }

    /**
     * Resolve the prompt language for code-mode. Mirrors Python's
     * {@code _resolve_prompt_language}. Code mode always uses
     * English system prompts.
     */
    public static String resolvePromptLanguage() {
        return "en";
    }

    /**
     * Resolve the runtime language for code profile rails. Mirrors
     * Python's {@code _resolve_runtime_language}.
     */
    public String resolveRuntimeLanguage() {
        return runtimeLanguageOverride == null ? "en" : runtimeLanguageOverride;
    }

    /** Setter used by tests + reload flow. */
    public void setRuntimeLanguageOverride(String language) {
        this.runtimeLanguageOverride = language;
    }

    public boolean isCodeAgent() {
        return isCodeAgent;
    }

    public boolean isForceEnglishRuntimePrompt() {
        return forceEnglishRuntimePrompt;
    }

    /**
     * Build the code-mode agent instance. Mirrors Python's
     * overridden {@code create_instance}. The Java port calls
     * into {@link JiuWenSwarmDeepAdapter#createInstance} (which
     * uses the deep-mode config) and then re-configures the
     * per-mode pieces: rails, tools, subagents.
     */
    @Override
    public CompletableFuture<Void> createInstance(
            Map<String, Object> config, String mode, String subMode) {
        codeConfig = config == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(config));
        projectDir = text(codeConfig.get("project_dir"));
        return super.createInstance(config, "code", subMode)
                .thenRun(() -> {
                    LOG.info("[JiuwenSwarmCodeAdapter] code-mode ready: "
                            + "rails={} tools={} subagents={}",
                            buildAgentRails().size(),
                            buildToolCards().size(),
                            buildConfiguredSubagents().size());
                });
    }

    /**
     * Build the code-mode fixed rails. Mirrors Python's
     * {@code _build_agent_rails}. The list is an instantiation
     * order: RuntimePromptRail, ResponsePromptRail,
     * SecurityRail, LspRail, ProjectMemoryRail, CodingMemoryRail,
     * etc. This diagnostic view is derived from the concrete rail instances.
     */
    public List<String> buildAgentRails() {
        return buildRails(codeConfig, "code").stream()
                .map(rail -> rail.getClass().getSimpleName()).toList();
    }

    /**
     * Build the code-mode tool card set. Mirrors Python's
     * {@code _get_tool_cards}. Names are derived from the concrete tools supplied
     * to Agent Runtime Java.
     */
    public List<String> buildToolCards() {
        return buildTools(codeConfig, "code").stream()
                .filter(com.openjiuwen.core.foundation.tool.Tool.class::isInstance)
                .map(com.openjiuwen.core.foundation.tool.Tool.class::cast)
                .map(tool -> tool.getCard().getName()).toList();
    }

    /**
     * Build the code-mode configured sub-agents. Mirrors Python's
     * {@code _build_configured_subagents}. Always includes
     * {@code explore_agent} + {@code plan_agent}; conditionally
     * includes {@code code_agent} and {@code browser_agent}
     * based on the config.
     */
    public List<String> buildConfiguredSubagents() {
        List<String> subagents = new ArrayList<>(List.of("explore_agent", "plan_agent"));
        if (subagentEnabled(codeConfig, "code_agent")) {
            subagents.add("code_agent");
        }
        return subagents;
    }

    private static boolean subagentEnabled(Map<String, Object> config, String name) {
        Object reactValue = config == null ? null : config.get("react");
        if (!(reactValue instanceof Map<?, ?> react)) {
            return false;
        }
        Object subagentValue = react.get("subagents");
        if (!(subagentValue instanceof Map<?, ?> subagents)) {
            return false;
        }
        Object value = subagents.get(name);
        if (value instanceof Boolean enabled) {
            return enabled;
        }
        return value instanceof Map<?, ?> options && Boolean.TRUE.equals(options.get("enabled"));
    }

    private static String text(Object value) {
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value).strip();
    }

    /**
     * Process a non-streaming request. The base deep adapter's
     * implementation works for the code profile; no override
     * needed (inherited via {@link JiuWenSwarmDeepAdapter}).
     */
}
