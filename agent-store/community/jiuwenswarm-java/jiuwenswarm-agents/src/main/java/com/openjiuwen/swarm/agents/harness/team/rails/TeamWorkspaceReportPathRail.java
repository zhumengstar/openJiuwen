/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team.rails;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.swarm.agents.harness.team.TeamPromptMessageSupport;

import java.nio.file.Path;
import java.util.logging.Logger;

/**
 * Prompt rail separating project deliverables from team collaboration files.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/team/rails/team_workspace_report_path_rail.py}.
 *
 * <p>The policy is written to the current model request. Provider mount state
 * is registered through {@code TeamRailRegistry}, not a monolithic manager.
 */
public class TeamWorkspaceReportPathRail extends DeepAgentRail {

    private static final Logger LOGGER = Logger.getLogger(TeamWorkspaceReportPathRail.class.getName());

    private final String rootDir;
    private final String projectDir;
    private final String teamId;
    private final String language;
    private Object swarmContext;

    /**
     * Create a workspace report path rail.
     *
     * @param rootDir     team collaboration workspace root
     * @param projectDir  user project root (may be null)
     * @param teamId      team identifier
     * @param language    prompt language ("cn" or "en")
     */
    public TeamWorkspaceReportPathRail(String rootDir, String projectDir, String teamId, String language) {
        this.rootDir = Path.of(rootDir).toString();
        this.projectDir = projectDir != null && !projectDir.isBlank() ? Path.of(projectDir).toString() : null;
        this.teamId = teamId != null ? teamId : "";
        this.language = language != null ? language : "cn";
        setPriority(5);
    }

    /**
     * Capture team build context for evolution hot-reload registration.
     *
     * <p>This rail is present even when skill evolution is disabled, so its
     * lifecycle provides the manager with a mount context that can later rebuild
     * the role-specific evolution rails. It does not add any evolution capability
     * or prompt content by itself.
     */
    public void bindSwarmContext(Object context) {
        this.swarmContext = context;
    }

    @Override
    public void init(Object agent) {
        registerSwarmContext();
    }

    @Override
    public void uninit(Object agent) {
        // Prompt section removal handled by DeepAgent lifecycle.
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        TeamPromptMessageSupport.replaceSystemSection(ctx, "team_workspace_report_paths", buildContent());
    }

    /**
     * Build the file-policy prompt content.
     */
    public String buildContent() {
        StringBuilder content = new StringBuilder();
        content.append("# Project and Team Workspace File Policy\n\n");
        if (projectDir != null) {
            content.append("- User project root: `").append(projectDir).append("`\n");
        } else {
            content.append("- User project root: unavailable for this session.\n");
        }
        content.append("- Team collaboration workspace: `").append(rootDir).append("`\n");
        content.append("- This policy overrides generic team-artifact guidance when deciding where a file belongs.\n");
        content.append("- Source code, tests, configuration, project documentation, and files the user asks to create or modify ");
        content.append("belong in the active project working root. When worktree isolation is active, the worktree is the active ");
        content.append("project working root: use its cwd and never bypass it with an absolute path to the main checkout.\n");
        content.append("- Without worktree isolation, use project-relative paths or absolute paths under the user project root.\n");
        content.append("- Do not place final project files in the team collaboration workspace, even when another member needs ");
        content.append("to read them or they will be delivered to the user. Other members can use the project path directly.\n");
        content.append("- Use the team collaboration workspace only for internal coordination artifacts such as plans, drafts, ");
        content.append("review notes, intermediate data, and handoff material that is not part of the user's project, or when the ");
        content.append("user explicitly requests that exact team-workspace destination.\n");
        content.append("- `send_file_to_user` controls message delivery only; it never changes the required on-disk destination.\n");
        content.append("- A path mentioned in `send_message` or a completion summary does not deliver the file. Call ");
        content.append("`send_file_to_user` only when the user requested a downloadable file.\n");
        if (projectDir == null) {
            content.append("- No user project root is available. Do not silently use the team collaboration workspace for ");
            content.append("project deliverables; resolve the project directory before creating them.\n");
        }
        return content.toString();
    }

    /**
     * Register a team mount context when this rail came from swarm assembly.
     *
     * <p>The assembly provider owns the actual registry entry. This callback
     * deliberately performs no second registration.
     */
    private void registerSwarmContext() {
        if (swarmContext == null) {
            return;
        }
        LOGGER.fine("[TeamWorkspaceReportPathRail] provider owns TeamRailRegistry registration");
    }
}
