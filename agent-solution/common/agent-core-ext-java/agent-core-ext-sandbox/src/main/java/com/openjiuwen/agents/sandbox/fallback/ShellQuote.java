/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.fallback;

/**
 * POSIX shell quoting. Every business string placed into a fallback command goes through {@link #quote}.
 *
 * @since 0.1.3
 */
public final class ShellQuote {
    private ShellQuote() {
    }

    /**
     * Quotes a value as one shell word: wraps it in single quotes and turns each embedded {@code '} into
     * {@code '\''}.
     *
     * @param raw value to quote, {@code null} is treated as empty
     * @return quoted shell word
     */
    public static String quote(String raw) {
        String value = raw == null ? "" : raw;
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
