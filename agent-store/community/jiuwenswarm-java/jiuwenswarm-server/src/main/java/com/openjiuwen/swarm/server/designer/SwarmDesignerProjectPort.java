/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.designer;

import com.openjiuwen.swarm.server.designer.spi.DesignerProjectInfo;
import com.openjiuwen.swarm.server.designer.spi.DesignerProjectPort;
import com.openjiuwen.swarm.common.Paths;

import java.util.List;
import java.util.Optional;

/**
 * Static designer project adapter for the virtual default design project.
 *
 * @since 2026-11-06
 */
public final class SwarmDesignerProjectPort implements DesignerProjectPort {

    private static final String DEFAULT_PROJECT_ID = "default";
    private static final String DEFAULT_PROJECT_NAME = "默认项目";

    private final DesignerProjectInfo defaultProject;

    /**
     * Create the adapter using the Swarm user workspace as the design project root.
     */
    public SwarmDesignerProjectPort() {
        this.defaultProject = new DesignerProjectInfo(DEFAULT_PROJECT_ID, DEFAULT_PROJECT_NAME,
                Paths.getUserWorkspaceDir().toString(), "design");
    }

    @Override
    public DesignerProjectInfo ensureDefaultDesignProject() {
        return defaultProject;
    }

    @Override
    public Optional<DesignerProjectInfo> findProject(String projectId) {
        return DEFAULT_PROJECT_ID.equals(projectId) ? Optional.of(defaultProject) : Optional.empty();
    }

    @Override
    public List<DesignerProjectInfo> listProjects() {
        return List.of(defaultProject);
    }
}
