/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.extensions;

import java.util.Map;

/**
 * Apply a session rename request (tui-channel local fallback path).
 *
 * <p>Mirrors Python's {@code jiuwenswarm.server.runtime.session.session_rename.apply_session_rename} module-level
 * function. Concrete implementation lives in the {@code jiuwenswarm-server} module.
 *
 * <p>Python signature:
 * {@code apply_session_rename(params, connection_session_id, *, init_channel_id="tui")}
 * returns a 4-tuple {@code (ok, payload, error_message, error_code)}; Java returns a 4-element array.
 *
 * @since 0.2.0
 */
public interface SessionRenameService {

    /**
     * Apply a session rename.
     *
     * @param params params map (the gateway passes {@code {}} when empty)
     * @param connectionSessionId connection session id
     * @param initChannelId channel id (defaults to {@code "tui"})
     * @return a four-element array {@code [ok: Boolean, payload: Map, error_message: String, error_code: String]}
     * @since 0.2.0
     */
    Object[] applySessionRename(Map<String, Object> params, String connectionSessionId, String initChannelId);
}
