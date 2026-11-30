/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.util.Set;

/**
 * Work mode ({@code work_mode}) shared infrastructure, mirroring
 * {@code jiuwenswarm/common/work_mode.py}.
 *
 * <p>Lives in the {@code common} layer so both {@code server.runtime.session.work_mode}
 * and {@code gateway.cron.models} can import it without a reverse dependency on
 * server runtime.
 *
 * <p>Work mode is orthogonal to the agent execution mode ({@code mode} field):
 * <ul>
 *   <li>{@code code}: code engineering, bound to a project directory, shows Git
 *       status/branch/diff.</li>
 *   <li>{@code work}: ordinary office collaboration, does not expose Git by
 *       default.</li>
 * </ul>
 *
 * @since 0.3.0
 */
public final class WorkMode {
    private WorkMode() {
    }

    /** Default work mode for web clients. */
    public static final String DEFAULT_WEB_WORK_MODE = "work";

    /** Default work mode for TUI clients; also the code-mode literal. */
    public static final String DEFAULT_TUI_WORK_MODE = "code";

    /** All supported work modes. */
    public static final Set<String> SUPPORTED_WORK_MODES = Set.of("code", "work", "design");

    /** Virtual default project ID for work mode. */
    public static final String DEFAULT_PROJECT_ID_WORK = "default";

    /** Virtual default project ID for code mode. */
    public static final String DEFAULT_PROJECT_ID_CODE = "default_code";

    /** All virtual default project IDs. */
    public static final Set<String> DEFAULT_PROJECT_IDS = Set.of(
            DEFAULT_PROJECT_ID_WORK, DEFAULT_PROJECT_ID_CODE);

    /**
     * Loosely normalize a {@code work_mode} value; invalid values fall back to
     * {@code default}.
     *
     * <p>Only used for legacy data migration / {@code from_dict} fallback /
     * internal defensive reads; public request entries must use strict
     * {@code resolve_request_work_mode} validation.
     *
     * @param raw     the raw value
     * @param defaultMode fallback when invalid
     * @return a normalized work mode string
     */
    public static String normalizeWorkMode(Object raw, String defaultMode) {
        if (raw instanceof String s) {
            String value = s.strip().toLowerCase();
            if (SUPPORTED_WORK_MODES.contains(value)) {
                return value;
            }
        }
        if (defaultMode instanceof String d) {
            String dv = d.strip().toLowerCase();
            if (SUPPORTED_WORK_MODES.contains(dv)) {
                return dv;
            }
        }
        return DEFAULT_WEB_WORK_MODE;
    }

    /** Convenience overload with the default web work mode. */
    public static String normalizeWorkMode(Object raw) {
        return normalizeWorkMode(raw, DEFAULT_WEB_WORK_MODE);
    }

    /**
     * Whether a project ID is a virtual default (includes empty/none).
     *
     * @param projectId the project ID to check
     * @return {@code true} if the project ID is a virtual default
     */
    public static boolean isDefaultProjectId(String projectId) {
        if (projectId == null || projectId.isEmpty()) {
            return true;
        }
        return DEFAULT_PROJECT_IDS.contains(projectId);
    }

    /**
     * Return the default project ID for a given work mode.
     *
     * @param workMode the work mode string
     * @return {@code default_code} for code mode, {@code default} otherwise
     */
    public static String resolveDefaultProjectId(String workMode) {
        if (workMode instanceof String w && w.strip().toLowerCase().equals(DEFAULT_TUI_WORK_MODE)) {
            return DEFAULT_PROJECT_ID_CODE;
        }
        return DEFAULT_PROJECT_ID_WORK;
    }
}
