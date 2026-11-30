/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.support;

/**
 * Extracts business content from responses with a protocol-defined thinking prefix.
 * This is not a business format parser; callers must still validate the entire result.
 *
 * @since 0.1.0
 */
public final class BusinessResultExtractor {
    private static final String THINK_OPEN = "<think>";
    private static final String THINK_CLOSE = "</think>";

    private BusinessResultExtractor() {
    }

    /**
     * Removes one complete, non-nested, leading {@code <think>...</think>} block.
     * Only pass assistant content, never reasoningContent. No answer is recovered
     * from the block, and ordinary text, Markdown and embedded tags are not cleaned.
     * Unwrapped content is returned unchanged, including null.
     *
     * @param content assistant business content, possibly with a thinking prefix
     * @return content without the protocol prefix, or the unchanged unwrapped content
     * @throws IllegalArgumentException if the leading block is incomplete, nested or repeated
     */
    public static String extract(String content) {
        if (content == null || !content.stripLeading().startsWith(THINK_OPEN)) {
            return content;
        }
        String stripped = content.stripLeading();
        int close = stripped.indexOf(THINK_CLOSE, THINK_OPEN.length());
        int nested = stripped.indexOf(THINK_OPEN, THINK_OPEN.length());
        if (close < 0 || nested >= 0 && nested < close) {
            throw new IllegalArgumentException("Invalid leading thinking block");
        }
        // Never search within business content: JSON string values may contain literal tags.
        String result = stripped.substring(close + THINK_CLOSE.length()).stripLeading();
        if (result.startsWith(THINK_OPEN) || result.startsWith(THINK_CLOSE)) {
            throw new IllegalArgumentException("Unexpected thinking block after leading block");
        }
        return result;
    }
}
