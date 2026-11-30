/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import com.openjiuwen.swarm.common.WorkMode;

import java.util.Map;
import java.util.Objects;

/**
 * Server-side high-level helpers for the {@code work_mode} parameter,
 * built on top of {@link WorkMode} in the common layer.
 *
 * <p>Mirrors Python's {@code jiuwenswarm/server/runtime/session/work_mode.py}.
 * Provides per-channel default inference, strict request parsing, legacy
 * project fallback, and {@code session.create} parameter normalization.
 *
 * <h2>Scope</h2>
 * This class only does <b>parameter parsing and normalization</b>. It does
 * <i>not</i> consult the {@code ProjectStore}; project existence and
 * {@code work_mode} consistency checks are delegated to the caller via
 * {@code ProjectStore.resolve_session_project_binding}.
 *
 * @since 0.2.5
 */
public final class SessionWorkModeParams {

    /** Wire-level error code for malformed {@code work_mode} requests. */
    public static final String ERR_BAD_REQUEST = "BAD_REQUEST";

    private SessionWorkModeParams() {
    }

    /**
     * Return the default {@code work_mode} for a given channel.
     *
     * <p>{@code tui} → {@code code} (code engineering), every other channel
     * (including {@code null} and unknown identifiers) → {@code work}
     * (ordinary office collaboration).
     *
     * @param channelId the channel identifier; may be {@code null}
     * @return the default work mode for that channel
     */
    public static String defaultWorkModeForChannel(String channelId) {
        if (channelId != null && "tui".equals(channelId.trim().toLowerCase())) {
            return WorkMode.DEFAULT_TUI_WORK_MODE;
        }
        return WorkMode.DEFAULT_WEB_WORK_MODE;
    }

    /**
     * Best-effort inference for legacy project records. Uses the record's
     * {@code work_mode} when present, falling back to the web default.
     *
     * @param rawProject the deserialized project dict; may be {@code null}
     * @return the inferred work mode
     */
    public static String inferLegacyProjectWorkMode(Map<String, Object> rawProject) {
        if (rawProject == null) {
            return WorkMode.DEFAULT_WEB_WORK_MODE;
        }
        return WorkMode.normalizeWorkMode(rawProject.get("work_mode"),
                WorkMode.DEFAULT_WEB_WORK_MODE);
    }

    /**
     * Strictly parse the {@code work_mode} field of a request payload.
     *
     * <p>Behavior matches the Python implementation:
     * <ul>
     *   <li>Missing / {@code null} / empty string → channel default, no
     *       error.</li>
     *   <li>Any of the supported {@code work_mode} literals
     *       ({@code code} / {@code work}) → normalized lowercase value,
     *       no error.</li>
     *   <li>Anything else → {@code (null, "BAD_REQUEST")} so the public
     *       interface never silently falls back to a default.</li>
     * </ul>
     *
     * @param params    the request parameter dict; may be {@code null}
     * @param channelId the channel identifier for default inference
     * @return {@code (workMode, null)} on success, or
     *         {@code (null, "BAD_REQUEST")} on parse failure
     */
    public static WorkModeResult resolveRequestWorkMode(Map<String, Object> params, String channelId) {
        if (!(params instanceof Map)) {
            return WorkModeResult.ok(defaultWorkModeForChannel(channelId));
        }
        if (!params.containsKey("work_mode")) {
            return WorkModeResult.ok(defaultWorkModeForChannel(channelId));
        }
        Object raw = params.get("work_mode");
        if (raw == null || (raw instanceof String s && s.trim().isEmpty())) {
            return WorkModeResult.ok(defaultWorkModeForChannel(channelId));
        }
        if (raw instanceof String candidate) {
            String normalized = candidate.trim().toLowerCase();
            if (WorkMode.SUPPORTED_WORK_MODES.contains(normalized)) {
                return WorkModeResult.ok(normalized);
            }
        }
        return WorkModeResult.error();
    }

    /**
     * Normalize the {@code project_id} / {@code project_dir} / {@code work_mode}
     * triplet for a {@code session.create} call.
     *
     * <p>This is pure parameter normalization; it does <i>not</i> look up the
     * {@code ProjectStore}. The caller is responsible for:
     * <ul>
     *   <li>Existence and consistency validation against the actual project
     *       record.</li>
     *   <li>Reusing the {@code channelId} argument rather than
     *       {@code params.channel_id} — the latter is intentionally ignored
     *       here to prevent a web client from impersonating a TUI session
     *       and inheriting code-mode behavior (functional surface privilege
     *       escalation).</li>
     * </ul>
     *
     * @param params    the request parameter dict
     * @param channelId the trusted server-side channel identifier
     * @return the normalized {@link Result} (use {@link Result#isError()}
     *         to check the failure branch)
     */
    public static Result resolveSessionWorkModeParams(Map<String, Object> params, String channelId) {
        if (!(params instanceof Map)) {
            params = Map.of();
        }
        Object rawWm = params.get("work_mode");
        boolean hasExplicitWorkMode = rawWm instanceof String s && !s.trim().isEmpty();

        WorkModeResult modeRes = resolveRequestWorkMode(params, channelId);
        if (modeRes.isError()) {
            return Result.error("invalid work_mode: " + rawWm, ERR_BAD_REQUEST);
        }
        String workMode = modeRes.workMode();

        String projectId = stringOrEmpty(params.get("project_id"));
        String projectDir = stringOrEmpty(params.get("project_dir"));

        if (projectId.isEmpty() || WorkMode.isDefaultProjectId(projectId)) {
            String normalizedDefaultId = WorkMode.resolveDefaultProjectId(workMode);
            if (WorkMode.DEFAULT_PROJECT_ID_WORK.equals(projectId)) {
                if (hasExplicitWorkMode && !WorkMode.DEFAULT_WEB_WORK_MODE.equals(workMode)) {
                    return Result.error("work_mode=" + quote(workMode)
                            + " conflicts with project_id=" + quote(projectId) + " (expected 'work')",
                            ERR_BAD_REQUEST);
                }
                workMode = WorkMode.DEFAULT_WEB_WORK_MODE;
                normalizedDefaultId = WorkMode.DEFAULT_PROJECT_ID_WORK;
            } else if (WorkMode.DEFAULT_PROJECT_ID_CODE.equals(projectId)) {
                if (hasExplicitWorkMode && !WorkMode.DEFAULT_TUI_WORK_MODE.equals(workMode)) {
                    return Result.error("work_mode=" + quote(workMode)
                            + " conflicts with project_id=" + quote(projectId) + " (expected 'code')",
                            ERR_BAD_REQUEST);
                }
                workMode = WorkMode.DEFAULT_TUI_WORK_MODE;
                normalizedDefaultId = WorkMode.DEFAULT_PROJECT_ID_CODE;
            }
            // Keep the caller's project_dir untouched — the downstream
            // ProjectStore binding layer will reject "project_dir without
            // a real project_id" with a dedicated error.
            return Result.ok(normalizedDefaultId, projectDir, workMode, hasExplicitWorkMode);
        }
        return Result.ok(projectId, projectDir, workMode, hasExplicitWorkMode);
    }

    private static String stringOrEmpty(Object v) {
        return v instanceof String s ? s.trim() : "";
    }

    private static String quote(Object v) {
        return v == null ? "null" : "'" + v + "'";
    }

    // ==================== Result records ====================

    /**
     * Result of {@link #resolveRequestWorkMode}. Carries the parsed
     * {@code work_mode} and an error flag.
     */
    public record WorkModeResult(String workMode, boolean isError) {
        public static WorkModeResult ok(String workMode) {
            return new WorkModeResult(workMode, false);
        }
        public static WorkModeResult error() {
            return new WorkModeResult(null, true);
        }
    }

    /**
     * Result of {@link #resolveSessionWorkModeParams}. On error,
     * {@link #projectId()} and {@link #workMode()} are empty.
     *
     * <p>Fields mirror the Python {@code SessionWorkModeParams} dataclass
     * 1-to-1.
     */
    public record Result(String projectId, String projectDir, String workMode,
                         String error, String code, boolean hasExplicitWorkMode) {

        public static Result ok(String projectId, String projectDir, String workMode,
                                 boolean hasExplicitWorkMode) {
            return new Result(projectId, projectDir, workMode, null, null, hasExplicitWorkMode);
        }

        public static Result error(String message, String code) {
            return new Result("", "", "", message, code, false);
        }

        /** True when this result carries an error message and code. */
        public boolean isError() {
            return code != null;
        }

        /** True when the caller must enforce work_mode consistency on hit. */
        public boolean mustVerifyAgainstProject() {
            return hasExplicitWorkMode;
        }

        /** {@code projectId} when this is an error result, or empty. */
        public String projectIdOrEmpty() {
            return isError() ? "" : Objects.toString(projectId, "");
        }
    }
}
