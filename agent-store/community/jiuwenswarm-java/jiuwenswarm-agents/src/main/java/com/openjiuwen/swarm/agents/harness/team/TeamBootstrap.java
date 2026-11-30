/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team;

import com.openjiuwen.agentteams.TeamPaths;
import com.openjiuwen.swarm.common.Paths;

import java.nio.file.Path;

/**
 * Bootstrap helpers for JiuwenSwarm team integrations.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/team/bootstrap.py}.
 */
public final class TeamBootstrap {

    private TeamBootstrap() {
    }

    /**
     * Point {@code openjiuwen.agentteams} at JiuwenSwarm's user workspace root.
     */
    public static void configureAgentTeamsHome() {
        Path userWorkspaceDir = Paths.getUserWorkspaceDir();
        TeamPaths.configureOpenjiuwenHome(userWorkspaceDir);
    }
}
