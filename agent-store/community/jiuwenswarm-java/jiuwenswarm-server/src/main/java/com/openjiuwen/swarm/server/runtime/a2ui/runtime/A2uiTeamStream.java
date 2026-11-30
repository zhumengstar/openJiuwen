/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui.runtime;

import com.openjiuwen.swarm.server.runtime.a2ui.A2uiParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Member-scoped A2UI buffering for persistent Team streams.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/a2ui/runtime/team_stream.py}.
 * Each Team member is buffered independently so that partial
 * tagged blocks emitted by one teammate never leak into another
 * teammate's passthrough. The buffer state machine handles
 * tokenizer splits of the open tag, oversize blocks, and final
 * events that may repeat (raw / finalized) a previously-repaired
 * block.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>State is per-key {@link BlockState} (round + member).</li>
 *   <li>{@link Decision} mirrors the Python dataclass; the
 *       suppression / replacement / passthrough fields are
 *       preserved.</li>
 *   <li>Open-tag tokenizer split: the
 *       {@code _partialOpenTagSuffix} helper returns at most
 *       {@code A2UI_OPEN_TAG.length() - 1} characters.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class A2uiTeamStream {

    private static final String A2UI_OPEN_TAG = A2uiParser.A2UI_OPEN_TAG;
    private static final String A2UI_CLOSE_TAG = A2uiParser.A2UI_CLOSE_TAG;
    private static final int MAX_BLOCK_CHARS = 1_000_000;

    private A2uiTeamStream() {
    }

    /**
     * One member-scoped action produced while reading a Team
     * event. Mirrors Python's {@code TeamA2UIBlockDecision}.
     */
    public static final class Decision {
        public final String roundId;
        public final String memberId;
        public String passthrough = "";
        public String rawBlock = "";
        public String trailing = "";
        public boolean finalizeWholeEvent = false;
        public String replacement = null;
        public boolean suppress = false;

        public Decision(String roundId, String memberId) {
            this.roundId = roundId == null ? "" : roundId;
            this.memberId = memberId == null ? "unknown" : memberId;
        }
    }

    /**
     * Buffer only the A2UI block emitted by one Team member.
     * Mirrors Python's {@code TeamA2UIBlockBuffer}.
     */
    public static final class BlockBuffer {
        private final Map<BlockKey, BlockState> states = new HashMap<>();

        /**
         * Expose the member scope used to coordinate asynchronous
         * repair. Mirrors Python's {@code key_for}.
         */
        public static BlockKey keyFor(Map<String, Object> payload) {
            return streamKey(payload);
        }

        /**
         * Reuse a repaired block when the member repeats it in
         * {@code chat.final}. Mirrors Python's
         * {@code remember_finalized}.
         */
        public void rememberFinalized(BlockKey key, String rawContent, String finalizedContent) {
            state(key).replacements.add(new String[] {rawContent, finalizedContent});
        }

        /**
         * Inspect one member event and return only member-local
         * stream actions. Mirrors Python's {@code consume}.
         */
        public Decision consume(Map<String, Object> payload, String eventType, String content) {
            BlockKey key = streamKey(payload);
            BlockState state = state(key);
            if ("chat.final".equals(eventType)) {
                return consumeFinal(key, state, content);
            }
            if (!"chat.delta".equals(eventType)) {
                return null;
            }
            return consumeDelta(key, state, content == null ? "" : content);
        }

        private Decision consumeFinal(BlockKey key, BlockState state, String content) {
            String replaced = content == null ? "" : content;
            String unprocessed = content == null ? "" : content;
            for (String[] pair : state.replacements) {
                String rawBlock = pair[0];
                String finalizedBlock = pair[1];
                int rawIndex = unprocessed.indexOf(rawBlock);
                if (rawIndex >= 0) {
                    unprocessed = unprocessed.substring(0, rawIndex)
                            + unprocessed.substring(rawIndex + rawBlock.length());
                    replaced = replaced.replace(rawBlock, finalizedBlock);
                    continue;
                }
                int finalizedIndex = unprocessed.indexOf(finalizedBlock);
                if (finalizedIndex >= 0) {
                    unprocessed = unprocessed.substring(0, finalizedIndex)
                            + unprocessed.substring(finalizedIndex + finalizedBlock.length());
                }
            }
            boolean hasUnclosedBlock = !state.activeBlock.isEmpty();
            boolean hasNewBlock = unprocessed.contains(A2UI_OPEN_TAG);
            states.remove(key);
            if (hasUnclosedBlock || hasNewBlock) {
                Decision d = new Decision(key.roundId, key.memberId);
                d.rawBlock = replaced;
                d.finalizeWholeEvent = true;
                d.suppress = true;
                return d;
            }
            if (!replaced.equals(content == null ? "" : content)) {
                Decision d = new Decision(key.roundId, key.memberId);
                d.replacement = replaced;
                return d;
            }
            return null;
        }

        private Decision consumeDelta(BlockKey key, BlockState state, String content) {
            if (!state.activeBlock.isEmpty()) {
                state.activeBlock = state.activeBlock + content;
                return finishOrHold(key, state);
            }
            String previousPending = state.pendingOpenTag;
            String candidate = previousPending + content;
            state.pendingOpenTag = "";
            int openIndex = candidate.indexOf(A2UI_OPEN_TAG);
            if (openIndex >= 0) {
                state.activeBlock = candidate.substring(openIndex);
                Decision d = finishOrHold(key, state);
                d.passthrough = candidate.substring(0, openIndex);
                return d;
            }
            String pendingSuffix = partialOpenTagSuffix(candidate);
            if (pendingSuffix.isEmpty()) {
                if (!previousPending.isEmpty()) {
                    Decision d = new Decision(key.roundId, key.memberId);
                    d.passthrough = candidate;
                    d.suppress = true;
                    return d;
                }
                return null;
            }
            state.pendingOpenTag = pendingSuffix;
            Decision d = new Decision(key.roundId, key.memberId);
            d.passthrough = candidate.substring(0, candidate.length() - pendingSuffix.length());
            d.suppress = true;
            return d;
        }

        private static Decision finishOrHold(BlockKey key, BlockState state) {
            int closeIndex = state.activeBlock.indexOf(A2UI_CLOSE_TAG);
            if (closeIndex < 0 && state.activeBlock.length() <= MAX_BLOCK_CHARS) {
                Decision d = new Decision(key.roundId, key.memberId);
                d.suppress = true;
                return d;
            }
            String rawBlock;
            String trailing;
            if (closeIndex < 0) {
                rawBlock = state.activeBlock;
                trailing = "";
            } else {
                int blockEnd = closeIndex + A2UI_CLOSE_TAG.length();
                rawBlock = state.activeBlock.substring(0, blockEnd);
                trailing = state.activeBlock.substring(blockEnd);
            }
            state.activeBlock = "";
            Decision d = new Decision(key.roundId, key.memberId);
            d.rawBlock = rawBlock;
            d.trailing = trailing;
            d.suppress = true;
            return d;
        }

        private BlockState state(BlockKey key) {
            return states.computeIfAbsent(key, k -> new BlockState());
        }
    }

    /**
     * Composite round/member key (no shared state across
     * teammates). Mirrors Python's {@code _stream_key}.
     */
    public record BlockKey(String roundId, String memberId) {
        @Override
        public String toString() {
            return roundId + "/" + memberId;
        }
    }

    private static BlockKey streamKey(Map<String, Object> payload) {
        if (payload == null) {
            return new BlockKey("", "unknown");
        }
        Object ridValue = payload.get("rid");
        Object memberValue = payload.get("member_name");
        if (memberValue == null) {
            memberValue = payload.get("role");
        }
        String roundId = ridValue == null ? "" : String.valueOf(ridValue);
        String memberId = memberValue == null ? "unknown" : String.valueOf(memberValue);
        return new BlockKey(roundId, memberId);
    }

    /**
     * Keep a tokenizer-split opening tag from leaking to the
     * client. Mirrors Python's {@code _partial_open_tag_suffix}.
     */
    private static String partialOpenTagSuffix(String value) {
        int maxLength = Math.min(value.length(), A2UI_OPEN_TAG.length() - 1);
        for (int length = maxLength; length > 1; length--) {
            String suffix = value.substring(value.length() - length);
            if (A2UI_OPEN_TAG.startsWith(suffix)) {
                return suffix;
            }
        }
        return "";
    }

    private static final class BlockState {
        String pendingOpenTag = "";
        String activeBlock = "";
        List<String[]> replacements = new ArrayList<>();
    }

    /**
     * Read-only view of the buffer state (for diagnostics).
     */
    public List<String> snapshotKeys() {
        return Collections.emptyList();
    }
}
