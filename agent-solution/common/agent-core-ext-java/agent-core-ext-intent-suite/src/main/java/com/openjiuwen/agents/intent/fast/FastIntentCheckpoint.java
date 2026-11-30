/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.fast;

import java.io.Serializable;
import java.util.Set;

/**
 * Minimal continuation evidence owned by the caller's existing session/checkpoint lifecycle.
 *
 * @since 0.1.1
 */
public record FastIntentCheckpoint(String toolCallId, int reclassifications, Set<String> handledControlKeys,
        Set<String> selectedIntents) implements Serializable {
    public FastIntentCheckpoint {
        java.util.Objects.requireNonNull(toolCallId, "toolCallId");
        if (reclassifications < 0) {
            throw new IllegalArgumentException("Negative reclassification count");
        }
        handledControlKeys = Set.copyOf(handledControlKeys);
        selectedIntents = Set.copyOf(selectedIntents);
    }

    /**
     * Creates a checkpoint with no active tool call or reclassification history.
     *
     * @return checkpoint without an active call or reclassification history
     */
    public static FastIntentCheckpoint empty() {
        return new FastIntentCheckpoint("", 0, Set.of(), Set.of());
    }
}
