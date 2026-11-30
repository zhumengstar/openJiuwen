/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.config;

import java.util.Set;

/**
 * Carries server-constructed tool event ingress values in the request session.
 *
 * @since 2026-09-08
 */
public record EdpaToolEventIngress(String taskId, Set<String> remoteResultCallIds) {
    /** Session environment key carrying tool event ingress values. */
    public static final String ENV_KEY = "edpa.tool_events.ingress";

    /**
     * Compact constructor that freezes the remote result call id set.
     *
     * @param taskId task identifier from the request
     * @param remoteResultCallIds remote result call identifiers to project
     */
    public EdpaToolEventIngress {
        remoteResultCallIds = Set.copyOf(remoteResultCallIds);
    }
}
