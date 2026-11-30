/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team.rails;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.DeepAgentRail;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Register member-scoped skill-management tools for team mode.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/team/rails/team_member_skill_toolkit_rail.py}.
 *
 * <p>Risk 9: The jiuwenswarm {@code SkillManager} and {@code SkillToolkit} are
 * not yet translated, so tool registration is stubbed. The rail structure and
 * lifecycle hooks are fully translated; actual tool binding will be connected
 * when the skill subsystem is available.
 */
public class MemberSkillToolkitRail extends DeepAgentRail {

    private static final Logger LOGGER = Logger.getLogger(MemberSkillToolkitRail.class.getName());

    /** Skill tools that mutate the single physical Skill library. */
    public static final Set<String> SKILL_LIBRARY_MUTATING_TOOLS = Set.of("install_skill", "uninstall_skill");

    private final String workspaceDir;
    private final Object manager;
    private final Function<Map<String, Object>, Void> onSkillLibraryChanged;
    private List<Tool> tools;
    private DeepAgent agent;

    /**
     * Bind the rail to one member workspace.
     *
     * @param workspaceDir           member workspace root owning the skill manager
     * @param manager                pre-built skill manager; null to create one on init
     * @param onSkillLibraryChanged  optional hook invoked with the tool result
     *                               after a successful install/uninstall
     */
    public MemberSkillToolkitRail(
            String workspaceDir,
            Object manager,
            Function<Map<String, Object>, Void> onSkillLibraryChanged) {
        this.workspaceDir = workspaceDir;
        this.manager = manager;
        this.onSkillLibraryChanged = onSkillLibraryChanged;
        setPriority(95);
    }

    @Override
    public void init(Object agentObj) {
        if (tools != null) {
            return;
        }
        if (!(agentObj instanceof DeepAgent deepAgent)) {
            return;
        }
        this.agent = deepAgent;

        // Risk 9: SkillManager and SkillToolkit not yet translated.
        // The Python version creates a SkillToolkit from the SkillManager and
        // wraps its tools. Here we stub tool registration with a warning.
        LOGGER.warning("[MemberSkillToolkitRail] SkillToolkit not available in Java; "
                + "skill tool registration skipped for workspace=" + workspaceDir);
        tools = new ArrayList<>();
    }

    @Override
    public void uninit(Object agentObj) {
        if (tools == null || tools.isEmpty()) {
            return;
        }
        if (agentObj instanceof DeepAgent deepAgent) {
            for (Tool tool : tools) {
                deepAgent.unregisterHarnessTool(tool);
            }
        }
        LOGGER.info("[MemberSkillToolkitRail] Unregistered " + tools.size()
                + " skill tools for workspace=" + workspaceDir);
        tools = null;
        agent = null;
    }

    /**
     * Wrap skill tools to reload the member's Skill view after mutating operations.
     *
     * <p>Installing or uninstalling writes to the one physical Skill library,
     * never to a per-member copy. After a successful mutation, the member must
     * re-read the library and its visibility metadata.
     */
    private List<Tool> wrapSkillTools(List<Tool> originalTools) {
        List<Tool> wrapped = new ArrayList<>();
        for (Tool tool : originalTools) {
            if (tool.getCard() == null || !SKILL_LIBRARY_MUTATING_TOOLS.contains(tool.getCard().getName())) {
                wrapped.add(tool);
                continue;
            }
            // Risk 9: LocalFunction wrapping with reload-after-call is stubbed.
            // The Python version wraps the tool in an async reload wrapper.
            wrapped.add(tool);
        }
        return wrapped;
    }
}
