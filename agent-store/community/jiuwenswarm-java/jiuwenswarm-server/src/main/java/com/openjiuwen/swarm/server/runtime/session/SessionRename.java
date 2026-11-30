/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code session.rename} shared implementation.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/session/session_rename.py}
 * (69 lines). The function is the single shared entry point for both
 * the AgentWebSocketServer and the local cli_channel fallback.
 *
 * <h2>Why an interface</h2>
 * The Python implementation calls three helpers on
 * {@code jiuwenswarm.server.runtime.session.session_metadata}
 * ({@code get_session_metadata}, {@code init_session_metadata},
 * {@code update_session_metadata}). Those helpers live in
 * {@code session_metadata.py} (1,563 lines) which is
 * {@code blocked-by-implementation} pending the session-metadata
 * subsystem. The Java port keeps the orchestrating logic migrated and
 * routes the three ops through a {@link SessionMetadataOps} interface
 * so the real implementation can plug in once the rest of the
 * session module lands.
 *
 * <p>The same shape is used by Python's TUI/CLI/AgentServer sides;
 * the {@code SessionMetadataOps} interface is what the Java
 * composition root will inject.
 *
 * @since 0.2.5
 */
public final class SessionRename {

    private static final Logger LOG = LoggerFactory.getLogger(SessionRename.class);

    /**
     * Single-rename title cap (matches Python's {@code _RENAME_TITLE_MAX_LEN}).
     * The cli side uses the same value; together they prevent
     * adversarial or accidental long titles from polluting
     * {@code metadata.json}.
     */
    public static final int RENAME_TITLE_MAX_LEN = 200;

    private SessionRename() {
    }

    /**
     * Minimal surface the {@link #applySessionRename} helper needs from
     * the session-metadata subsystem. Mirrors the three module-level
     * functions imported from
     * {@code jiuwenswarm.server.runtime.session.session_metadata}.
     */
    public interface SessionMetadataOps {
        /**
         * Read the metadata dict for a session (may be {@code null} when
         * the session has never been initialised).
         */
        Map<String, Object> getSessionMetadata(String sessionId);

        /**
         * Initialise an empty metadata record. Called when the operator
         * attempts a rename on a session that does not exist yet.
         */
        void initSessionMetadata(String sessionId, String channelId);

        /**
         * Apply a metadata change. {@code clearTitle=true} deletes the
         * title field; otherwise {@code newTitle} replaces it.
         */
        void updateSessionMetadata(String sessionId, String newTitle, boolean clearTitle);
    }

    /**
     * Stub {@link SessionMetadataOps} used until
     * {@code session_metadata.py} is translated. Logs every call and
     * returns a synthetic empty result so the rename can be exercised
     * end-to-end (as a no-op) without crashing the caller.
     */
    public static final SessionMetadataOps STUB = new SessionMetadataOps() {
        @Override
        public Map<String, Object> getSessionMetadata(String sessionId) {
            LOG.debug("[SessionRename.stub] getSessionMetadata({})", sessionId);
            return null;
        }

        @Override
        public void initSessionMetadata(String sessionId, String channelId) {
            LOG.debug("[SessionRename.stub] initSessionMetadata({}, {})", sessionId, channelId);
        }

        @Override
        public void updateSessionMetadata(String sessionId, String newTitle, boolean clearTitle) {
            LOG.debug("[SessionRename.stub] updateSessionMetadata({}, {}, {})",
                    sessionId, newTitle, clearTitle);
        }
    };

    /**
     * The default ops the static helper uses. The composition root can
     * replace this with a real implementation backed by the
     * session-metadata subsystem via {@link #setDefaultOps}.
     */
    private static volatile SessionMetadataOps defaultOps = STUB;

    /** Override the default {@link SessionMetadataOps} (intended for tests). */
    public static void setDefaultOps(SessionMetadataOps ops) {
        defaultOps = ops == null ? STUB : ops;
    }

    /**
     * Result record mirroring the Python 4-tuple
     * {@code (success, payload, error_message, error_code)}.
     */
    public record Result(boolean success, Map<String, Object> payload,
                          String errorMessage, String errorCode) {
    }

    /**
     * Implement the three {@code session.rename} semantics (query /
     * clear / set). Mirrors Python's {@code apply_session_rename}.
     *
     * @param params                the request parameters
     * @param connectionSessionId  the websocket session id of the caller
     * @param initialChannelId      channel id used when a fresh metadata
     *                               record has to be created
     * @param ops                    session-metadata backend (defaults to
     *                               {@link #STUB})
     * @return the rename result; never {@code null}
     */
    public static Result applySessionRename(Object params, String connectionSessionId,
                                            String initialChannelId,
                                            SessionMetadataOps ops) {
        SessionMetadataOps sessionOps = (ops == null) ? defaultOps : ops;
        String initChannelId = (initialChannelId == null || initialChannelId.isEmpty())
                ? "tui" : initialChannelId;

        @SuppressWarnings("unchecked")
        Map<String, Object> safeParams = (params instanceof Map<?, ?>)
                ? (Map<String, Object>) params : Map.of();

        String target = String.valueOf(safeParams.getOrDefault("session_id", ""))
                .strip();
        if (target.isEmpty()) {
            target = connectionSessionId == null ? "" : connectionSessionId.strip();
        }
        if (target.isEmpty()) {
            return new Result(false, null, "session_id is required", "BAD_REQUEST");
        }

        Map<String, Object> metadata = sessionOps.getSessionMetadata(target);
        Object rawTitle = safeParams.get("title");

        if (!safeParams.containsKey("title")) {
            String currentTitle = (metadata == null) ? "" : String.valueOf(metadata.getOrDefault("title", ""));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("session_id", target);
            payload.put("title", currentTitle);
            payload.put("previous_title", currentTitle);
            return new Result(true, payload, null, null);
        }

        if (metadata == null) {
            sessionOps.initSessionMetadata(target, initChannelId);
            metadata = sessionOps.getSessionMetadata(target);
        }
        String previousTitle = (metadata == null) ? "" : String.valueOf(metadata.getOrDefault("title", ""));

        String newTitle = String.valueOf(rawTitle).strip();
        if (newTitle.length() > RENAME_TITLE_MAX_LEN) {
            newTitle = newTitle.substring(0, RENAME_TITLE_MAX_LEN);
        }

        if (!newTitle.isEmpty()) {
            sessionOps.updateSessionMetadata(target, newTitle, false);
        } else {
            sessionOps.updateSessionMetadata(target, null, true);
        }

        Map<String, Object> updated = sessionOps.getSessionMetadata(target);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("session_id", target);
        payload.put("title", updated == null ? "" : String.valueOf(updated.getOrDefault("title", "")));
        payload.put("previous_title", previousTitle);
        return new Result(true, payload, null, null);
    }
}
