/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team.rails;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.rails.skills.SkillUseRail;
import com.openjiuwen.swarm.common.Json;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Reload the member's Skill view after a write into the global Skill library.
 *
 * <p>Team members share one physical Skill library and differ only by the
 * visibility metadata that selects what each of them may see. Nothing has to be
 * copied or linked when a Skill source changes; the member only has to re-read
 * the library, which is what this rail triggers as soon as a write-like tool
 * touches the library root.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/team/rails/team_skill_library_reload_rail.py}.
 */
public class TeamSkillLibraryReloadRail extends DeepAgentRail {

    private static final Logger LOGGER = Logger.getLogger(TeamSkillLibraryReloadRail.class.getName());

    /** Tools that write to the filesystem. */
    public static final Set<String> WRITE_TOOLS = Set.of("write_file", "edit_file");

    private final Path globalSkillsDir;
    private final Function<DeepAgent, Integer> reloadSkillViewsHook;

    /**
     * Bind the rail to the single physical Skill library.
     *
     * @param globalSkillsDir     root of the one Skill library shared by every agent
     * @param reloadSkillViewsHook optional hook run instead of the built-in reload;
     *                             when null, the built-in reload is used
     */
    public TeamSkillLibraryReloadRail(Path globalSkillsDir, Function<DeepAgent, Integer> reloadSkillViewsHook) {
        this.globalSkillsDir = globalSkillsDir;
        this.reloadSkillViewsHook = reloadSkillViewsHook;
    }

    /**
     * Create a rail with the built-in reload behavior.
     *
     * @param globalSkillsDir root of the one Skill library shared by every agent
     */
    public TeamSkillLibraryReloadRail(Path globalSkillsDir) {
        this(globalSkillsDir, null);
    }

    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        String toolName = inputs.getToolName() != null ? inputs.getToolName().strip() : "";
        if (!WRITE_TOOLS.contains(toolName)) {
            return;
        }
        String filePath = extractFilePath(inputs);
        if (filePath.isEmpty() || !isUnderGlobalSkillsDir(filePath)) {
            return;
        }
        reload(ctx.getAgent());
    }

    /**
     * Reload every {@link SkillUseRail} mounted on an agent.
     *
     * <p>Skills live in exactly one physical library, and an agent's view of it
     * is decided by its {@code skills-visibility.json} document rather than by a
     * materialized per-agent directory. Making a library change visible is
     * therefore only a matter of asking each Skill rail to re-read the library
     * and the metadata.
     *
     * @param agent agent whose Skill rails should be reloaded
     * @return number of Skill rails that reloaded successfully
     */
    public static int reloadAgentSkillViews(DeepAgent agent) {
        if (agent == null || agent.getConfig() == null || agent.getConfig().getRails() == null) {
            return 0;
        }
        int reloaded = 0;
        for (Object rail : agent.getConfig().getRails()) {
            if (rail instanceof SkillUseRail skillRail) {
                try {
                    skillRail.reloadSkills();
                    reloaded++;
                } catch (Exception exc) {
                    LOGGER.warning("[TeamSkillLibraryReload] skill view reload failed: " + exc.getMessage());
                }
            }
        }
        return reloaded;
    }

    /**
     * Run the injected hook, or reload the agent's own Skill rails.
     */
    private void reload(Object agentObj) {
        if (!(agentObj instanceof DeepAgent deepAgent)) {
            return;
        }
        if (reloadSkillViewsHook != null) {
            try {
                reloadSkillViewsHook.apply(deepAgent);
            } catch (Exception exc) {
                LOGGER.warning("[TeamSkillLibraryReload] reload hook failed: " + exc.getMessage());
            }
        } else {
            reloadAgentSkillViews(deepAgent);
        }
    }

    /**
     * Extract the file_path from tool-call arguments.
     */
    private static String extractFilePath(ToolCallInputs inputs) {
        Object args = inputs.getToolArgs();
        if (args == null) {
            return "";
        }
        Map<String, Object> argsMap;
        if (args instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) map;
            argsMap = typed;
        } else if (args instanceof String s) {
            try {
                argsMap = Json.parseMap(s);
                if (argsMap == null) {
                    return "";
                }
            } catch (Exception e) {
                return "";
            }
        } else {
            return "";
        }
        Object filePath = argsMap.get("file_path");
        if (filePath == null) {
            filePath = argsMap.get("path");
        }
        return filePath != null ? String.valueOf(filePath).strip() : "";
    }

    /**
     * Check whether a file path is under the global skills directory.
     */
    private boolean isUnderGlobalSkillsDir(String filePath) {
        try {
            Path candidate = Path.of(filePath).toAbsolutePath().normalize();
            Path root = globalSkillsDir.toAbsolutePath().normalize();
            return candidate.equals(root) || candidate.startsWith(root);
        } catch (Exception e) {
            return false;
        }
    }
}
