/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolscripts;

import java.util.Map;

/**
 * Stores immutable presentation values that survive between tool callbacks.
 *
 * @since 2026-09-08
 */
record ToolScriptAttemptState(int attempt, String tool, String callId, String start, String end,
        Map<String, String> notices) {
    ToolScriptAttemptState {
        notices = Map.copyOf(notices);
    }
}