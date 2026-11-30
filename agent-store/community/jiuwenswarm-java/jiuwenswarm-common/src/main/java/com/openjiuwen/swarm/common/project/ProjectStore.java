/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.project;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Cross-process project registry shared by Gateway and Agent Server.
 *
 * @since 0.2.5
 */
public interface ProjectStore {
    /** List projects, optionally including soft-deleted entries. */
    List<ProjectMetadata> list(boolean includeHidden);

    /** Read a project by identifier. */
    Optional<ProjectMetadata> get(String projectId);

    /** Atomically create a project or restore a hidden project at the same path. */
    ProjectCreateResult createOrRestore(String name, String projectDir, String workMode);

    /** Rename a visible project. */
    Optional<ProjectMetadata> rename(String projectId, String name);

    /** Pin or unpin a visible project and compact all orders. */
    Optional<ProjectMetadata> pin(String projectId, boolean pinned);

    /** Soft-delete a project. */
    Optional<ProjectMetadata> hide(String projectId);

    /** Restore a soft-deleted project. */
    Optional<ProjectMetadata> restore(String projectId);

    /** Persist the latest non-secret Git capability snapshot. */
    Optional<ProjectMetadata> updateGit(String projectId, Map<String, Object> git);
}
