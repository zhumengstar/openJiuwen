/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.support;

import java.util.Optional;

/**
 * Incremental reader of server-sent event frames carrying JSON payloads.
 *
 * <p>Accepts both standard frames ({@code data: {...}} lines terminated by a blank line) and the legacy
 * format still written by some servers (a bare JSON object followed by a blank line). Comment, {@code event:}
 * and {@code id:} lines are ignored. Not thread-safe; use one instance per stream.</p>
 *
 * @since 0.1.3
 */
public final class SseFrameReader {
    private static final String DATA_FIELD = "data:";

    private static final char BOM = '﻿';

    private final StringBuilder buffer = new StringBuilder();

    private boolean isFirstLine = true;

    /**
     * Feeds one line without its terminator.
     *
     * @param rawLine line read from the stream
     * @return the payload of the frame completed by this line, if any
     */
    public Optional<String> accept(String rawLine) {
        String line = rawLine == null ? "" : rawLine;
        if (isFirstLine) {
            isFirstLine = false;
            if (!line.isEmpty() && line.charAt(0) == BOM) {
                line = line.substring(1);
            }
        }
        if (line.isEmpty()) {
            return flush();
        }
        if (line.startsWith(DATA_FIELD)) {
            String value = line.substring(DATA_FIELD.length());
            appendPayload(value.startsWith(" ") ? value.substring(1) : value);
        } else if (!line.startsWith(":") && !line.startsWith("event:") && !line.startsWith("id:")
                && !line.startsWith("retry:")) {
            appendPayload(line);
        } else {
            // Comment or metadata line without payload.
            return Optional.empty();
        }
        return Optional.empty();
    }

    /**
     * Returns the payload buffered so far, used when the stream ends without a trailing blank line.
     *
     * @return pending payload, if any
     */
    public Optional<String> flush() {
        if (buffer.length() == 0) {
            return Optional.empty();
        }
        String payload = buffer.toString();
        buffer.setLength(0);
        return payload.isBlank() ? Optional.empty() : Optional.of(payload);
    }

    private void appendPayload(String value) {
        if (buffer.length() > 0) {
            buffer.append('\n');
        }
        buffer.append(value);
    }
}
