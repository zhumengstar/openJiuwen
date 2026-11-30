/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.extensions;

import java.util.Map;

/**
 * Session rewind / turn-listing / file-restore operations the gateway calls.
 *
 * <p>Mirrors the three module-level functions in Python's
 * {@code jiuwenswarm.agents.harness.common.session_ops_service}:
 * {@code rewind_session}, {@code list_session_turns}, {@code restore_session_files}. All three are keyword-only
 * functions in Python and return {@code dict[str, Any]}; Java surfaces them as instance methods on an interface whose
 * concrete implementation lives in the {@code jiuwenswarm-agents} module. These are synchronous in Python — the
 * gateway {@code await}s them but they do not themselves schedule — so the Java side is blocking.
 *
 * <p>Return shapes (the gateway reads back specific keys):
 * <ul>
 *   <li>{@code rewind_session} → {@code {content_preview, remaining_records, removed_records, content, session_id,
 *       turn_index}}</li>
 *   <li>{@code list_session_turns} → {@code {turns: [...], total: int}}</li>
 *   <li>{@code restore_session_files} → {@code {session_id, turn_index, restored_files: [str],
 *       deleted_files: [str], errors: [{file, error}]}}</li>
 * </ul>
 *
 * @since 0.2.0
 */
public interface SessionOpsService {

    /**
     * Rewind a session to the given turn index.
     *
     * @param sessionId session id
     * @param turnIndex turn index
     * @return result map (see class Javadoc)
     * @since 0.2.0
     */
    Map<String, Object> rewindSession(String sessionId, int turnIndex);

    /**
     * List all turns recorded for a session.
     *
     * @param sessionId session id
     * @return result map with {@code turns} and {@code total}
     * @since 0.2.0
     */
    Map<String, Object> listSessionTurns(String sessionId);

    /**
     * Restore session files to the state at the given turn index.
     *
     * @param sessionId session id
     * @param turnIndex turn index
     * @return result map with {@code restored_files}, {@code deleted_files}, {@code errors}
     * @since 0.2.0
     */
    Map<String, Object> restoreSessionFiles(String sessionId, int turnIndex);
}
