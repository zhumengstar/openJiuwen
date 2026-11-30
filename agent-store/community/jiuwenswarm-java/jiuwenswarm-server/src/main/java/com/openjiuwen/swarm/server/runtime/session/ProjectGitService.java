/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

/**
 * Legacy Git constants and result records retained for source compatibility.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/session/project_git.py}
 * (2,206 lines). Read-only status and probe execution now live in
 * {@link com.openjiuwen.swarm.common.project.ProjectGitInspector}. Mutating Git and turn-diff
 * operations remain separate later work; new read-only callers must use the common inspector.
 *
 * @since 0.2.5
 */
@Deprecated(forRemoval = false, since = "0.2.5")
public final class ProjectGitService {

    private static final Logger LOG = LoggerFactory.getLogger(ProjectGitService.class);

    /** Read timeout (s) for git write operations. */
    public static final double GIT_COMMAND_TIMEOUT_SEC = envFloat("JIUWEN_GIT_COMMAND_TIMEOUT_SEC", 10.0);

    /** Read timeout (s) for git diff operations. */
    public static final double GIT_DIFF_TIMEOUT_SEC = envFloat("JIUWEN_GIT_DIFF_TIMEOUT_SEC", 10.0);

    /** Default git stdout truncation cap (chars). */
    public static final int GIT_OUTPUT_TRUNCATE = 4000;

    /** Push operation timeout (s) — covers network round-trips. */
    public static final double GIT_PUSH_TIMEOUT_SEC = envFloat("JIUWEN_GIT_PUSH_TIMEOUT_SEC", 60.0);

    private ProjectGitService() {
    }

    /**
     * Read a float environment variable with a safe fallback.
     * Mirrors Python's {@code _env_float}.
     *
     * <p>Invalid values fall back to {@code default}; values below
     * {@code minValue} are clamped to the minimum so a zero/negative
     * timeout never silently disables the {@code subprocess.run}
     * timeout.
     */
    public static double envFloat(String name, double defaultValue) {
        return envFloat(name, defaultValue, 0.1);
    }

    public static double envFloat(String name, double defaultValue, double minValue) {
        String raw = System.getenv(name);
        if (raw == null || raw.strip().isEmpty()) {
            return defaultValue;
        }
        double value;
        try {
            value = Double.parseDouble(raw.trim());
        } catch (NumberFormatException ex) {
            LOG.warn("[ProjectGit] invalid {}='{}', falling back to {}",
                    name, raw, defaultValue);
            return defaultValue;
        }
        if (value < minValue) {
            LOG.warn("[ProjectGit] {}={} below min {}, clamped",
                    name, value, minValue);
            return minValue;
        }
        return value;
    }

    // ==================== Data records ====================

    /**
     * Error response payload. Mirrors Python's {@code GitError}.
     */
    public record GitError(String code, String message, String command, String detail) {
    }

    /**
     * Repository status snapshot. Mirrors Python's {@code GitRepoStatus}.
     */
    public record GitRepoStatus(String branch, boolean detached, boolean transientState,
                                  String upstream, int ahead, int behind, boolean dirty) {
    }

    /**
     * Lightweight probe result. Mirrors Python's {@code GitProbeResult}.
     */
    public record GitProbeResult(boolean isRepo, String branch, String upstream,
                                   int ahead, int behind, boolean dirty) {
    }

    /**
     * Outcome of a git write operation. Mirrors Python's
     * {@code GitOperationResult}.
     */
    public record GitOperationResult(boolean ok, String branch, String message,
                                       Map<String, Object> details, List<String> warnings) {
    }
}
