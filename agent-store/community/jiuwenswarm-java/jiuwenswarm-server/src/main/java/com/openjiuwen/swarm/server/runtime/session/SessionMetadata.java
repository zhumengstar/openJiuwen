/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import com.openjiuwen.swarm.common.WorkMode;

import java.util.regex.Pattern;

/**
 * Session metadata persistence.
 *
 * <p>Mirrors the constants + a few small pure helpers at the top of
 * Python's
 * {@code jiuwenswarm/server/runtime/session/session_metadata.py}
 * (1,563 lines total). The async write worker, the read / write
 * cache, the rebind-generation tracking, and the lazy-migration
 * helpers are all left for follow-up commits because they depend on
 * the {@code project_store} and {@code session_history} subsystems
 * that have only been partially ported.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Constants: migrated.</li>
 *   <li>{@link #sanitizeTitle(String)} (mirrors
 *       {@code _sanitize_title}): migrated.</li>
 *   <li>{@link #hasValidWorkMode(Object)} (mirrors
 *       {@code _has_valid_work_mode}): migrated.</li>
 *   <li>{@link #normalizePathForMatchSafe(String)} (mirrors
 *       {@code _normalize_path_for_match_safe}): migrated.</li>
 *   <li>{@link #currentTimestamp()} (mirrors {@code _current_timestamp}):
 *       migrated.</li>
 *   <li>Async write worker, file locks, cache: {@code blocked}.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SessionMetadata {

    /** Maximum length of an auto-generated session title (Python: 50). */
    public static final int TITLE_MAX_LEN = 50;

    /** Prefix that marks a session as a one-shot heartbeat task. */
    public static final String HEARTBEAT_SESSION_PREFIX = "heartbeat_";

    /** Delivery-kind tag for direct server-push history rows. */
    public static final String DELIVERY_KIND_SERVER_PUSH = "server_push";

    /**
     * Allow-list regex for user ids: only letters, digits, underscore and
     * dash. Mirrors Python's
     * {@code re.compile(r"^[a-zA-Z0-9_-]+$")}.
     */
    public static final Pattern SAFE_USER_ID_RE = Pattern.compile("^[a-zA-Z0-9_-]+$");

    /**
     * Matches complete lower-case XML blocks (e.g. {@code <system-reminder>},
     * {@code <file-content>}, {@code <command-name>}). The trailing
     * newline is optional. Mirrors Python's
     * {@code r"<([a-z][\w-]*)(?:\s[^>]*)?>.*?</\1>\n?"}.
     */
    public static final Pattern INJECTED_TAG_RE = Pattern.compile(
            "<([a-z][\\w-]*)(?:\\s[^>]*)?>.*?</\\1>\\n?",
            Pattern.DOTALL);

    /**
     * Matches a (possibly truncated) opening XML tag. Used when the
     * title was truncated by {@link #TITLE_MAX_LEN} and the closing
     * tag was clipped.
     */
    public static final Pattern INJECTED_TAG_START_RE = Pattern.compile(
            "<[a-z][\\w-]*(?:\\s[^>]*)?>?");

    private SessionMetadata() {
    }

    /**
     * Strip a session title of injected XML blocks and truncate to
     * {@link #TITLE_MAX_LEN} characters. Mirrors Python's
     * {@code _sanitize_title}.
     */
    public static String sanitizeTitle(String title) {
        if (title == null) {
            return "";
        }
        String cleaned = INJECTED_TAG_RE.matcher(title).replaceAll("");
        cleaned = INJECTED_TAG_START_RE.matcher(cleaned).replaceAll("");
        cleaned = cleaned.strip();
        if (cleaned.length() > TITLE_MAX_LEN) {
            return cleaned.substring(0, TITLE_MAX_LEN);
        }
        return cleaned;
    }

    /**
     * True when {@code value} is a string and its lowercased,
     * whitespace-stripped form is one of the supported work modes.
     * Mirrors Python's {@code _has_valid_work_mode}.
     */
    public static boolean hasValidWorkMode(Object value) {
        if (!(value instanceof String s)) {
            return false;
        }
        String normalized = s.strip().toLowerCase();
        return WorkMode.SUPPORTED_WORK_MODES.contains(normalized);
    }

    /**
     * Normalize a project_dir string for safe comparison (e.g. resolve
     * the path, lowercase on Windows). Mirrors Python's
     * {@code _normalize_path_for_match_safe}.
     *
     * <p>The Java port returns the absolute, normalised form via
     * {@link java.nio.file.Path#toAbsolutePath()} + {@link
     * java.nio.file.Path#normalize()}. The lowercasing is
     * platform-conditional: applied when the running OS is
     * case-insensitive (Windows / macOS HFS+).
     */
    public static String normalizePathForMatchSafe(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        try {
            java.nio.file.Path p = java.nio.file.Paths.get(path).toAbsolutePath().normalize();
            String s = p.toString();
            String os = System.getProperty("os.name", "").toLowerCase();
            if (os.contains("win") || os.contains("mac")) {
                s = s.toLowerCase();
            }
            return s;
        } catch (Exception ex) {
            return path;
        }
    }

    /**
     * Current Unix epoch seconds. Mirrors Python's
     * {@code _current_timestamp} (a wrapper around {@code time.time()}).
     */
    public static double currentTimestamp() {
        return System.currentTimeMillis() / 1000.0;
    }
}
