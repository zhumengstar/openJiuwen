/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.extensions;

import java.util.List;
import java.util.Map;

/**
 * Read/write access to per-session metadata.
 *
 * <p>Mirrors the subset of Python's {@code jiuwenswarm.server.runtime.session.session_metadata} module that the gateway
 * calls: {@code get_all_sessions_metadata}, {@code get_session_metadata}, {@code init_session_metadata}. Concrete
 * implementation lives in the {@code jiuwenswarm-server} module. All three are synchronous module-level functions in
 * Python; Java surfaces them as instance methods on an interface.
 *
 * @since 0.2.0
 */
public interface SessionMetadataService {

    /**
     * Page over all sessions' metadata.
     *
     * <p>Mirrors Python {@code get_all_sessions_metadata(limit=20, offset=0)} returning a 2-tuple
     * {@code (sessions_list, total_count)}; Java returns a 2-element array.
     *
     * @param limit page size
     * @param offset page offset
     * @return a two-element array {@code [sessions_list, total_count]}
     * @since 0.2.0
     */
    Object[] getAllSessionsMetadata(int limit, int offset);

    /**
     * Get one session's metadata.
     *
     * @param sessionId session id
     * @return metadata map (empty if not found)
     * @since 0.2.0
     */
    Map<String, Object> getSessionMetadata(String sessionId);

    /**
     * Initialize metadata for a new session.
     *
     * <p>Mirrors Python {@code init_session_metadata(*, session_id, channel_id="", user_id="", title="",
     * mode="unknown", team_name="")} (keyword-only).
     *
     * @param sessionId session id
     * @param channelId channel id (empty string if none)
     * @param userId user id (empty string if none)
     * @param title title (empty string if none)
     * @param mode mode (defaults to {@code "unknown"})
     * @param teamName team name (empty string if none)
     * @since 0.2.0
     */
    void initSessionMetadata(String sessionId, String channelId, String userId, String title, String mode,
            String teamName);
}
