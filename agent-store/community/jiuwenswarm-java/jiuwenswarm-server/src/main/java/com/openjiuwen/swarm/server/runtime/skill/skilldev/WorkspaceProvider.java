/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * WorkspaceProvider — SkillDev task workspace manager.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/workspace.py}
 * (65 lines). The local-filesystem implementation is self-contained
 * and ports 1-to-1. The async signature on {@code ensureLocal} and
 * {@code syncToRemote} is preserved via the
 * {@code java.util.concurrent.CompletableFuture} return so callers can
 * keep the same {@code .thenApply(...)} shape they use in the
 * Python side.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>All methods: migrated.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class WorkspaceProvider {

    private static final Logger LOG = LoggerFactory.getLogger(WorkspaceProvider.class);

    private final Path baseDir;

    public WorkspaceProvider(String baseDir) {
        this.baseDir = Paths.get(baseDir);
    }

    public WorkspaceProvider(Path baseDir) {
        this.baseDir = baseDir;
    }

    /** Return the local workspace path for a task. Not guaranteed to exist. */
    public Path getLocalPath(String taskId) {
        return baseDir.resolve(taskId);
    }

    /**
     * Ensure the workspace + the four standard sub-dirs
     * (resources / skill / evals / output) exist. Returns the
     * workspace root path.
     */
    public java.util.concurrent.CompletableFuture<Path> ensureLocal(String taskId) {
        Path workspace = baseDir.resolve(taskId);
        try {
            for (String sub : new String[]{"resources", "skill", "evals", "output"}) {
                Files.createDirectories(workspace.resolve(sub));
            }
            LOG.debug("[WorkspaceProvider] workspace ready: {}", workspace);
            return java.util.concurrent.CompletableFuture.completedFuture(workspace);
        } catch (IOException ex) {
            return java.util.concurrent.CompletableFuture.failedFuture(ex);
        }
    }

    /**
     * Sync the local workspace to remote storage. The local-filesystem
     * implementation is a no-op; the runtime-side extension point for
     * S3 / OBS / NFS lands in a follow-up commit.
     */
    public java.util.concurrent.CompletableFuture<Void> syncToRemote(String taskId) {
        // TODO: production-grade remote sync (S3 / OBS / NFS).
        return java.util.concurrent.CompletableFuture.completedFuture(null);
    }
}
