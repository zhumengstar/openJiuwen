/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.harness.rails.LspRail;
import com.openjiuwen.harness.rails.context_engineer.ContextProcessorRail;
import com.openjiuwen.harness.rails.subagent.SubagentRail;
import com.openjiuwen.harness.subagents.CodeAgentFactory;
import com.openjiuwen.harness.subagents.ExploreAgentFactory;
import com.openjiuwen.harness.subagents.PlanAgentFactory;
import com.openjiuwen.swarm.agents.harness.code.rails.CodeAgentModeRail;
import com.openjiuwen.swarm.agents.harness.code.rails.CodeConfirmInterruptRail;
import com.openjiuwen.swarm.agents.harness.code.rails.CodeTaskPlanningRail;
import com.openjiuwen.swarm.agents.harness.code.rails.PlanApprovalInterruptRail;
import com.openjiuwen.swarm.agents.harness.common.rails.MemoryForbiddenRail;
import com.openjiuwen.swarm.agents.harness.common.rails.ProjectMemoryRail;
import com.openjiuwen.swarm.agents.harness.common.rails.StructuredAskUserRail;
import com.openjiuwen.swarm.agents.tools.CommandToolProvider;
import com.openjiuwen.swarm.agents.tools.SendFileToolProvider;
import com.openjiuwen.swarm.agents.tools.SwarmToolContext;
import com.openjiuwen.swarm.agents.tools.SwarmToolRegistry;
import com.openjiuwen.swarm.agents.tools.SwarmToolRuntimeBindings;
import com.openjiuwen.swarm.agents.tools.TeamToolProvider;
import com.openjiuwen.swarm.agents.tools.TodoToolProvider;
import com.openjiuwen.swarm.agents.tools.WebToolProvider;
import com.openjiuwen.swarm.agents.tools.WorkspaceToolProvider;
import com.openjiuwen.swarm.agents.tools.WorktreeToolProvider;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.server.runtime.agent_adapter.CodingMemoryRailBuilder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Project-scoped Code rails, tools, subagents, and worktree lifecycle. */
public final class CodeAgentComponents implements AutoCloseable {
    private static final Set<String> DEFAULT_CODE_RAILS = Set.of("SkillUseRail", "WorktreeRail");
    private static final Set<String> DEFAULT_CODE_TOOLS = Set.of(
            "web_free_search", "web_fetch_webpage", "web_paid_search",
            "user_todos", "skill_toolkit", "skill_retrieval");

    private final WorktreeToolProvider worktrees;
    private final List<Object> rails;
    private final List<Object> tools;
    private final List<Object> subagents;

    /** Assemble the Python-compatible Code profile for one canonical project. */
    public CodeAgentComponents(Path projectRoot, SwarmToolRuntimeBindings runtimeBindings) {
        this(projectRoot, runtimeBindings, Config.getConfig());
    }

    CodeAgentComponents(Path projectRoot, SwarmToolRuntimeBindings runtimeBindings,
            Map<String, Object> config) {
        Path root = projectRoot.toAbsolutePath().normalize();
        String project = root.toString();
        String agentWorkspace = Paths.getAgentWorkspaceDir().toAbsolutePath().normalize().toString();
        CodeProfile profile = codeProfile(config);
        List<Object> codeRails = new ArrayList<>();
        codeRails.add(new LspRail());
        if (profile.memoryEnabled()) {
            codeRails.add(new ProjectMemoryRail(project, "en", 60_000, List.of()));
            codeRails.add(CodingMemoryRailBuilder.buildCodingMemoryRail(project, agentWorkspace, config));
        }
        codeRails.add(new MemoryForbiddenRail());
        codeRails.add(new StructuredAskUserRail("en"));
        codeRails.add(new CodeAgentModeRail());
        codeRails.add(new CodeTaskPlanningRail());
        codeRails.add(new PlanApprovalInterruptRail());
        codeRails.add(new CodeConfirmInterruptRail(List.of("switch_mode")));
        codeRails.add(new ContextProcessorRail());
        codeRails.add(new SubagentRail());
        this.rails = List.copyOf(codeRails);

        this.worktrees = new WorktreeToolProvider(root);
        SwarmToolRegistry registry = new SwarmToolRegistry()
                .register(new WorkspaceToolProvider())
                .register(new SendFileToolProvider())
                .register(new CommandToolProvider())
                .register(new TeamToolProvider());
        if (profile.rails().contains("WorktreeRail")) {
            registry.register(worktrees);
        }
        if (profile.tools().stream().anyMatch(CodeAgentComponents::isWebTool)) {
            registry.register(new WebToolProvider());
        }
        if (profile.tools().contains("user_todos")) {
            registry.register(new TodoToolProvider());
        }
        List<Tool> codeTools = registry.build(new SwarmToolContext(root, runtimeBindings));
        this.tools = List.copyOf(codeTools);

        List<Object> agents = new ArrayList<>();
        agents.add(ExploreAgentFactory.buildExploreAgentConfig("en"));
        agents.add(PlanAgentFactory.buildPlanAgentConfig("en"));
        if (codeAgentEnabled(config)) {
            agents.add(CodeAgentFactory.buildCodeAgentConfig("en"));
        }
        this.subagents = List.copyOf(agents);
    }

    /** Return fixed Code rails. */
    public List<Object> rails() {
        return rails;
    }

    /** Return project-confined tools, including worktree controls. */
    public List<Object> tools() {
        return tools;
    }

    /** Return the configured Explore, Plan, and optional Code subagents. */
    public List<Object> subagents() {
        return subagents;
    }

    @Override
    public void close() {
        worktrees.close();
    }

    private static boolean isWebTool(String name) {
        return "web_free_search".equals(name)
                || "web_fetch_webpage".equals(name)
                || "web_paid_search".equals(name);
    }

    private static CodeProfile codeProfile(Map<String, Object> config) {
        Map<?, ?> modes = map(config == null ? null : config.get("modes"));
        Map<?, ?> code = map(modes.get("code"));
        Map<?, ?> memory = map(code.get("memory"));
        boolean memoryEnabled = !memory.containsKey("enabled") || Boolean.TRUE.equals(memory.get("enabled"));
        return new CodeProfile(memoryEnabled,
                configuredNames(code, "rails", DEFAULT_CODE_RAILS),
                configuredNames(code, "tools", DEFAULT_CODE_TOOLS));
    }

    private static Set<String> configuredNames(Map<?, ?> section, String key, Set<String> defaults) {
        if (!section.containsKey(key)) {
            return defaults;
        }
        Object raw = section.get(key);
        if (!(raw instanceof Iterable<?> values)) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (Object value : values) {
            if (value != null && !String.valueOf(value).isBlank()) {
                result.add(String.valueOf(value).strip());
            }
        }
        return Set.copyOf(result);
    }

    private static Map<?, ?> map(Object value) {
        return value instanceof Map<?, ?> values ? values : Map.of();
    }

    private static boolean codeAgentEnabled(Map<String, Object> config) {
        Object reactValue = config.get("react");
        if (!(reactValue instanceof Map<?, ?> react)) {
            return false;
        }
        Object subagentsValue = react.get("subagents");
        if (!(subagentsValue instanceof Map<?, ?> subagents)) {
            return false;
        }
        Object candidate = subagents.get("code_agent");
        if (candidate instanceof Boolean enabled) {
            return enabled;
        }
        return candidate instanceof Map<?, ?> options && Boolean.TRUE.equals(options.get("enabled"));
    }

    private record CodeProfile(boolean memoryEnabled, Set<String> rails, Set<String> tools) {
    }
}
