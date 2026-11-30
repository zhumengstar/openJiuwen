/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Streaming guard for tagged A2UI blocks.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/a2ui/stream_guard.py:A2UIStreamGuard}.
 * Buffers incoming chunks until a complete {@code <a2ui_message>...
 * </a2ui_message>} block is assembled, validates the block via
 * the underlying protocol spec, and either emits the validated
 * block or falls back to the text-channel formatter.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Buffer + drain state machine: real body (no stubs).</li>
 *   <li>Validation: delegates to the injected spec's
 *       {@code validateResponse} + {@code formatForTextChannel}.</li>
 *   <li>Default spec resolution: deferred to {@code getProtocolSpec()}
 *       in the no-arg constructor (the spec is cached so
 *       this is cheap).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class A2uiStreamGuard {

    private static final Logger LOG = LoggerFactory.getLogger(A2uiStreamGuard.class);

    private final A2uiProtocolSpec spec;
    private String buffer = "";
    private boolean insideBlock = false;

    public A2uiStreamGuard() {
        this(A2uiProtocolSpec.getProtocolSpec());
    }

    public A2uiStreamGuard(A2uiProtocolSpec spec) {
        this.spec = spec == null ? A2uiProtocolSpec.getProtocolSpec() : spec;
    }

    /**
     * Feed a new chunk of incoming content. Returns the list of
     * complete blocks (or text-fallback fragments) ready to be
     * emitted. Mirrors Python's {@code feed}.
     */
    public List<String> feed(String content) {
        if (content == null || content.isEmpty()) {
            return List.of();
        }
        buffer = buffer + content;
        return drain();
    }

    /**
     * Flush the buffer at end-of-stream. Returns any remaining
     * unclosed block as a text fallback, plus any trailing text.
     * Mirrors Python's {@code finish}.
     */
    public List<String> finish() {
        if (buffer.isEmpty()) {
            return List.of();
        }
        if (insideBlock) {
            String fallback = spec.formatForTextChannel(buffer);
            buffer = "";
            insideBlock = false;
            return fallback == null || fallback.isEmpty() ? List.of() : List.of(fallback);
        }
        String remaining = buffer;
        buffer = "";
        return remaining.isEmpty() ? List.of() : List.of(remaining);
    }

    private List<String> drain() {
        List<String> emitted = new ArrayList<>();
        while (!buffer.isEmpty()) {
            if (!insideBlock) {
                int start = buffer.indexOf(A2uiParser.A2UI_OPEN_TAG);
                if (start < 0) {
                    int keep = Math.max(A2uiParser.A2UI_OPEN_TAG.length() - 1, 0);
                    if (buffer.length() <= keep) {
                        break;
                    }
                    emitted.add(buffer.substring(0, buffer.length() - keep));
                    buffer = buffer.substring(buffer.length() - keep);
                    break;
                }
                if (start > 0) {
                    emitted.add(buffer.substring(0, start));
                    buffer = buffer.substring(start);
                }
                insideBlock = true;
            }
            int end = buffer.indexOf(A2uiParser.A2UI_CLOSE_TAG);
            if (end < 0) {
                break;
            }
            int blockEnd = end + A2uiParser.A2UI_CLOSE_TAG.length();
            String block = buffer.substring(0, blockEnd);
            buffer = buffer.substring(blockEnd);
            insideBlock = false;
            A2uiTypes.A2uiValidationResult validation = spec.validateResponse(block);
            if (validation.valid()) {
                emitted.add(block);
            } else {
                String fallback = spec.formatForTextChannel(block);
                if (fallback != null && !fallback.isEmpty()) {
                    emitted.add(fallback);
                } else {
                    LOG.debug("[A2UIStreamGuard] dropping invalid block ({}): {}",
                            block.length(), validation.error());
                }
            }
        }
        // Filter nulls / empties (mirrors the Python [item for item in emitted if item])
        List<String> out = new ArrayList<>();
        for (String s : emitted) {
            if (s != null && !s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }
}
