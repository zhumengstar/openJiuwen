/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.session;

import java.util.List;

/** One page of sessions ordered by most recent activity. */
public record SessionPage(List<SessionMetadata> sessions, int total, int limit, int offset) {
    public SessionPage {
        sessions = List.copyOf(sessions);
    }
}
