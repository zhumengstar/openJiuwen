/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.llmchain;

/**
 * Streaming state machine that strips leading {@code <think>} protocol wrappers across chunk
 * boundaries. Tag matching mirrors {@link LlmChainPrompt#stripThinkTags}: exact {@code <think>} /
 * {@code </think>} only (not {@code <thinking>}). Closed blocks are dropped; unclosed leading think
 * drops the open tag on {@link #finish()} and emits the held body. After the preamble ends, further
 * bytes pass through unchanged so legitimate tags inside JSON strings are preserved.
 *
 * @since 0.1.0
 */
final class ThinkTagStreamFilter {
    /** Exact open tag; lowercase for comparisons. */
    private static final String OPEN = "<think>";

    /** Exact close tag; lowercase for comparisons. */
    private static final String CLOSE = "</think>";

    private static final int STATE_PREAMBLE = 0;

    private static final int STATE_IN_THINK = 1;

    private static final int STATE_BODY = 2;

    private int state = STATE_PREAMBLE;

    /** Held bytes until a closed leading think block can be dropped, or body begins. */
    private final StringBuilder hold = new StringBuilder();

    /**
     * Ingest one content chunk and return bytes safe to emit now.
     *
     * @param chunk raw model content chunk (may be null)
     * @return emit string (may be empty when still inside a leading think block)
     */
    String push(String chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return "";
        }
        if (state == STATE_BODY) {
            return chunk;
        }
        hold.append(chunk);
        StringBuilder emit = new StringBuilder();
        drain(emit);
        return emit.toString();
    }

    /**
     * Flush held bytes at end-of-stream. Unclosed leading think drops the open {@code <think>} tag
     * and emits the remainder (parity with {@link LlmChainPrompt#stripThinkTags}).
     *
     * @return leftover emit
     */
    String finish() {
        if (state == STATE_BODY || hold.length() == 0) {
            return "";
        }
        String leftover;
        if (state == STATE_IN_THINK
                && hold.length() >= OPEN.length()
                && regionEqualsIgnoreCase(0, OPEN)) {
            leftover = hold.substring(OPEN.length());
        } else {
            leftover = hold.toString();
        }
        hold.setLength(0);
        state = STATE_BODY;
        return leftover;
    }

    private void drain(StringBuilder emit) {
        while (hold.length() > 0 && state != STATE_BODY) {
            if (state == STATE_PREAMBLE) {
                if (!drainPreamble(emit)) {
                    return;
                }
            } else if (state == STATE_IN_THINK) {
                if (!drainInThink()) {
                    return;
                }
            } else {
                return;
            }
        }
    }

    /**
     * Detect an exact leading {@code <think>} or end the preamble and emit body.
     *
     * @param emit sink for body bytes
     * @return false when more input is needed
     */
    private boolean drainPreamble(StringBuilder emit) {
        skipLeadingWhitespace();
        if (hold.length() == 0) {
            return false;
        }
        if (regionEqualsIgnoreCase(0, OPEN)) {
            // Keep open tag in hold until a matching close is confirmed (or finish()).
            state = STATE_IN_THINK;
            return true;
        }
        if (isStrictPrefixOf(OPEN)) {
            return false;
        }
        state = STATE_BODY;
        emit.append(hold);
        hold.setLength(0);
        return false;
    }

    /**
     * Drop a complete {@code <think>...</think>} from the front of {@code hold} when the exact
     * close tag is present. Content is never discarded without a confirmed close.
     *
     * @return false when more input is needed
     */
    private boolean drainInThink() {
        int closeAt = indexOfExactClose();
        if (closeAt < 0) {
            return false;
        }
        hold.delete(0, closeAt + CLOSE.length());
        state = STATE_PREAMBLE;
        return true;
    }

    private void skipLeadingWhitespace() {
        int index = 0;
        while (index < hold.length() && Character.isWhitespace(hold.charAt(index))) {
            index++;
        }
        if (index > 0) {
            hold.delete(0, index);
        }
    }

    /**
     * Whether {@code hold} is a non-empty proper prefix of {@code literal} (case-insensitive).
     *
     * @param literal lowercase target
     * @return true when more characters are required to decide
     */
    private boolean isStrictPrefixOf(String literal) {
        int len = hold.length();
        if (len == 0 || len >= literal.length()) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            if (Character.toLowerCase(hold.charAt(i)) != literal.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Find {@code </think>} that is not a prefix of a longer tag name (e.g. {@code </thinking>}).
     *
     * @return start index of close tag, or {@code -1}
     */
    private int indexOfExactClose() {
        int limit = hold.length() - CLOSE.length();
        for (int i = 0; i <= limit; i++) {
            if (!regionEqualsIgnoreCase(i, CLOSE)) {
                continue;
            }
            int after = i + CLOSE.length();
            if (after >= hold.length() || !isTagNameChar(hold.charAt(after))) {
                return i;
            }
        }
        return -1;
    }

    private boolean regionEqualsIgnoreCase(int offset, String literal) {
        if (offset < 0 || offset + literal.length() > hold.length()) {
            return false;
        }
        for (int i = 0; i < literal.length(); i++) {
            if (Character.toLowerCase(hold.charAt(offset + i)) != literal.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isTagNameChar(char ch) {
        return Character.isLetterOrDigit(ch) || ch == '-' || ch == '_' || ch == ':';
    }
}
