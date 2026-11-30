/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.regex.Pattern;

/**
 * Session history manager — owns the per-session JSONL write queue and
 * the read / write paths the rest of the runtime depends on.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/session/session_history.py}
 * (781 lines). This commit lands only the dependency-free
 * constants + helpers (regex, env-flag check, file-existence check);
 * the async write worker (which depends on the
 * {@code concurrent.futures} queue + a Python daemon thread) is
 * left for a follow-up commit because the threading model is
 * materially different between the two runtimes.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Constants: migrated.</li>
 *   <li>{@link #isValidSessionId(String)} (mirrors
 *       {@code is_valid_session_id}): migrated.</li>
 *   <li>{@link #useLegacyHistoryJson()} (mirrors
 *       {@code use_legacy_history_json}): migrated.</li>
 *   <li>{@link #collapseFileContentBlocks(String)} (mirrors
 *       {@code collapse_file_content_blocks}): migrated.</li>
 *   <li>{@link #historyExists(String)} (mirrors
 *       {@code history_exists}): migrated.</li>
 *   <li>Async write worker + queue manager: {@code blocked}.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SessionHistory {

    private static final Logger LOG = LoggerFactory.getLogger(SessionHistory.class);

    /** Legacy single-file history filename (the pre-JSONL era). */
    public static final String LEGACY_HISTORY_FILENAME = "history.json";

    /** Newline-delimited JSON history filename (one record per line). */
    public static final String JSONL_HISTORY_FILENAME = "history.jsonl";

    /** Env-var that opts the writer back into the legacy single-file mode. */
    public static final String LEGACY_HISTORY_ENV = "JIUWENSWARM_USE_LEGACY_HISTORY_JSON";

    /** Sentinel marker the heartbeat producer embeds in the last user row. */
    public static final String HEARTBEAT_OK = "HEARTBEAT_OK";

    /** Wire-level event name emitted when a session request finishes. */
    public static final String SESSION_REQUEST_COMPLETED_EVENT = "chat.request_completed";

    /**
     * Mirrors Python's
     * {@code r"^[A-Za-z0-9_](?:[A-Za-z0-9_.-]{0,78}[A-Za-z0-9_])?$"}.
     * The session id is constrained to 1..80 characters of letters,
     * digits, underscore, dot or dash, never starting or ending with
     * a non-alphanumeric.
     */
    private static final Pattern VALID_SESSION_ID = Pattern.compile(
            "^[A-Za-z0-9_](?:[A-Za-z0-9_.-]{0,78}[A-Za-z0-9_])?$");

    /**
     * Matches an inlined {@code <file-content path="...">...</file-content>}
     * body. The Gateway inlines these before chat.send; persisting them
     * as-is would balloon the JSONL rows so we collapse them to
     * {@code @path} references instead.
     */
    private static final Pattern FILE_CONTENT_BLOCK = Pattern.compile(
            "\n?<file-content\\s+path=\"([^\"]*)\">.*?</file-content>\n?",
            Pattern.DOTALL);

    private SessionHistory() {
    }

    /**
     * Validate a session id against the same regex Python uses in
     * {@code session_history.is_valid_session_id}.
     */
    public static boolean isValidSessionId(String sessionId) {
        if (sessionId == null) {
            return false;
        }
        return VALID_SESSION_ID.matcher(sessionId).matches();
    }

    /**
     * True when the env-var opts the writer into the legacy
     * single-file history format. Mirrors Python's
     * {@code use_legacy_history_json}.
     */
    public static boolean useLegacyHistoryJson() {
        String v = System.getenv(LEGACY_HISTORY_ENV);
        if (v == null) {
            return false;
        }
        String t = v.trim().toLowerCase();
        // Be strict: only truthy values opt in. A typo like "ye" or a
        // numeric string should not silently flip the writer.
        return t.equals("1") || t.equals("true") || t.equals("yes")
                || t.equals("on") || t.equals("enabled");
    }

    /**
     * Replace inlined {@code <file-content path="...">...</file-content>}
     * bodies with their {@code @path} form. Mirrors Python's
     * {@code collapse_file_content_blocks}.
     */
    public static String collapseFileContentBlocks(String content) {
        if (content == null || !content.contains("<file-content")) {
            return content;
        }
        return FILE_CONTENT_BLOCK.matcher(content).replaceAll("@$1");
    }

    /**
     * True when a history file already exists for the given session.
     * Mirrors Python's {@code history_exists}. The caller is
     * responsible for resolving the actual history directory; the
     * default is {@code <agent-sessions-dir>/<sessionId>/history.jsonl}.
     */
    public static boolean historyExists(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return false;
        }
        return resolveHistoryPath(sessionId, false).toFile().exists();
    }

    /**
     * Best-effort resolution of the history path for a session.
     * Pending a full port of the path-resolution helpers, the default
     * lives under the agent-sessions directory exported by
     * {@code jiuwenswarm.common.utils.get_agent_sessions_dir}.
     */
    private static java.nio.file.Path resolveHistoryPath(String sessionId, boolean create) {
        java.nio.file.Path base = com.openjiuwen.swarm.common.Paths.getAgentSessionsDir();
        java.nio.file.Path dir = base.resolve(sessionId);
        if (create) {
            try {
                java.nio.file.Files.createDirectories(dir);
            } catch (java.io.IOException ex) {
                LOG.debug("could not create {}: {}", dir, ex.getMessage());
            }
        }
        return dir.resolve(useLegacyHistoryJson() ? LEGACY_HISTORY_FILENAME : JSONL_HISTORY_FILENAME);
    }
}
