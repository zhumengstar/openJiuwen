/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import com.openjiuwen.swarm.common.WorkMode;

import java.util.List;
import java.util.Map;

/**
 * Legacy compatibility constants and records for project storage.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/session/project_store.py}
 * (1,121 lines). The authoritative cross-process implementation is now
 * {@link com.openjiuwen.swarm.common.project.FileProjectStore}; this type remains only so existing
 * server integrations using the earlier records continue to compile. New code must use the common
 * project contract and must not introduce another persisted registry.
 *
 * @since 0.2.5
 */
@Deprecated(forRemoval = false, since = "0.2.5")
public final class ProjectStore {

    /** File-format version stamped on the first line of projects.json. */
    public static final int VERSION = 1;

    /** Prefix for every project_id. */
    public static final String PROJECT_ID_PREFIX = "proj_";

    /** Hex-digit length after the prefix (so the id is {@code proj_XXXXXXXX}). */
    public static final int PROJECT_ID_HEX_LEN = 8;

    /** Suffix of the cross-process lock file (sibling of projects.json). */
    public static final String LOCK_SUFFIX = ".lock";

    /** Timeout when acquiring the cross-process file lock. */
    public static final double LOCK_TIMEOUT_SEC = 10.0;

    private ProjectStore() {
    }

    /**
     * One row in {@code projects.json}. Mirrors Python's
     * {@code @dataclass Project}.
     */
    public record Project(String projectId, String projectDir, String workMode,
                            boolean hidden, String displayName, String description,
                            String whenToUse, List<String> skills,
                            Map<String, Object> metadata) {
    }

    /**
     * One cron-anchored project binding. Mirrors Python's
     * {@code @dataclass CronProjectBinding}.
     */
    public record CronProjectBinding(String projectId, String projectDir,
                                       String workMode) {
    }

    /**
     * True when the given workMode string is one of the supported
     * defaults (work / code) — a thin wrapper around
     * {@link WorkMode#DEFAULT_WEB_WORK_MODE} /
     * {@link WorkMode#DEFAULT_TUI_WORK_MODE} checks.
     */
    public static boolean isDefaultWorkMode(String workMode) {
        return WorkMode.DEFAULT_WEB_WORK_MODE.equals(workMode)
                || WorkMode.DEFAULT_TUI_WORK_MODE.equals(workMode);
    }
}
