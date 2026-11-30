/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.utils;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.MiniJsonReader;

/**
 * Lenient JSON loader used by the diff service for change-set
 * persistence. Centralised so the public surface of
 * {@link DiffService} does not need to leak the underlying JSON
 * library.
 */
final class JsonLoaders {

    private JsonLoaders() {
    }

    /**
     * Parse {@code text} as JSON; return {@code null} on any failure.
     * Used by read paths where a missing or malformed file should be
     * treated as "no data" rather than an exception.
     */
    static Object parseJsonLenient(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        try {
            return MiniJsonReader.read(text);
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
