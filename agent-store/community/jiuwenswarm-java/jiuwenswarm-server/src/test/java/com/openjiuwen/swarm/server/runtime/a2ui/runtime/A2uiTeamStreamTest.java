/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.a2ui.A2uiParser;
import com.openjiuwen.swarm.server.runtime.a2ui.runtime.A2uiTeamStream.BlockBuffer;
import com.openjiuwen.swarm.server.runtime.a2ui.runtime.A2uiTeamStream.BlockKey;
import com.openjiuwen.swarm.server.runtime.a2ui.runtime.A2uiTeamStream.Decision;

/**
 * Behavioural parity tests for {@link A2uiTeamStream}.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/a2ui/runtime/team_stream.py}.
 * The state machine is exercised through the public
 * {@link BlockBuffer#consume(Map, String, String)} entry point;
 * decision fields are read directly.
 */
class A2uiTeamStreamTest {

    private static final String FULL_BLOCK =
            "<a2ui_message>[{\"beginRendering\":{\"root\":\"r\",\"surface\":{}}}]</a2ui_message>";

    @Test
    @DisplayName("keyFor: round + member name from payload")
    void keyFor() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("rid", "round-1");
        payload.put("member_name", "alpha");
        BlockKey key = BlockBuffer.keyFor(payload);
        assertThat(key.roundId()).isEqualTo("round-1");
        assertThat(key.memberId()).isEqualTo("alpha");
    }

    @Test
    @DisplayName("keyFor: falls back to role when member_name absent, 'unknown' otherwise")
    void keyForFallback() {
        Map<String, Object> onlyRole = new LinkedHashMap<>();
        onlyRole.put("rid", "r1");
        onlyRole.put("role", "beta");
        BlockKey key1 = BlockBuffer.keyFor(onlyRole);
        assertThat(key1.memberId()).isEqualTo("beta");

        Map<String, Object> none = new LinkedHashMap<>();
        none.put("rid", "r1");
        BlockKey key2 = BlockBuffer.keyFor(none);
        assertThat(key2.memberId()).isEqualTo("unknown");

        assertThat(BlockBuffer.keyFor(null).memberId()).isEqualTo("unknown");
    }

    @Test
    @DisplayName("consume: chat.delta with the open tag emits passthrough + raw block + suppress")
    void consumeDeltaEmitsBlock() {
        BlockBuffer buf = new BlockBuffer();
        Map<String, Object> payload = Map.of("rid", "r1", "member_name", "m1");
        Decision d = buf.consume(payload, "chat.delta", FULL_BLOCK);
        assertThat(d).isNotNull();
        assertThat(d.suppress).isTrue();
        assertThat(d.rawBlock).isEqualTo(FULL_BLOCK);
        assertThat(d.passthrough).isEmpty();
    }

    @Test
    @DisplayName("consume: chat.delta without a tag → null decision")
    void consumeDeltaPlainText() {
        BlockBuffer buf = new BlockBuffer();
        Map<String, Object> payload = Map.of("rid", "r1", "member_name", "m1");
        Decision d = buf.consume(payload, "chat.delta", "Hello world");
        assertThat(d).isNull();
    }

    @Test
    @DisplayName("consume: partial open tag is held back; remaining passes through")
    void consumeDeltaTokenizerSplit() {
        BlockBuffer buf = new BlockBuffer();
        Map<String, Object> payload = Map.of("rid", "r1", "member_name", "m1");
        // Send "<a2ui_mes" which is the first 8 chars of "<a2ui_message>"
        Decision d = buf.consume(payload, "chat.delta", "<a2ui_mes");
        assertThat(d).isNotNull();
        assertThat(d.suppress).isTrue();
        assertThat(d.passthrough).isEmpty();
    }

    @Test
    @DisplayName("consume: state is per-member; two members do not share state")
    void consumeDeltaPerMember() {
        BlockBuffer buf = new BlockBuffer();
        Map<String, Object> p1 = Map.of("rid", "r1", "member_name", "alpha");
        Map<String, Object> p2 = Map.of("rid", "r1", "member_name", "beta");
        // Alpha starts a block; the block is open, so it is held and
        // the decision has suppress=true with an empty rawBlock.
        Decision a = buf.consume(p1, "chat.delta", "<a2ui_message>[");
        Decision b = buf.consume(p2, "chat.delta", "Hi");
        assertThat(a).isNotNull();
        assertThat(a.suppress).isTrue();
        assertThat(a.rawBlock).isEmpty();
        assertThat(b).isNull();
    }

    @Test
    @DisplayName("consume: chat.final with a remembered replacement rewrites the content")
    void consumeFinalWithReplacement() {
        BlockBuffer buf = new BlockBuffer();
        Map<String, Object> payload = Map.of("rid", "r1", "member_name", "m1");
        String rawBlock = "<a2ui_message>[{\"beginRendering\":bad}]</a2ui_message>";
        String finalized = "<a2ui_message>[{\"beginRendering\":{\"root\":\"r\",\"surface\":{}}}]</a2ui_message>";
        buf.rememberFinalized(BlockBuffer.keyFor(payload), rawBlock, finalized);
        Decision d = buf.consume(payload, "chat.final", "before " + rawBlock + " after");
        assertThat(d).isNotNull();
        assertThat(d.replacement).contains(finalized);
        assertThat(d.replacement).doesNotContain(rawBlock);
    }

    @Test
    @DisplayName("consume: unknown event types return null")
    void consumeIgnoresUnknownEvent() {
        BlockBuffer buf = new BlockBuffer();
        Map<String, Object> payload = Map.of("rid", "r1", "member_name", "m1");
        assertThat(buf.consume(payload, "chat.unknown", FULL_BLOCK)).isNull();
    }

    @Test
    @DisplayName("consume: chat.final with an unclosed block is suppressed as finalize_whole_event")
    void consumeFinalWithUnclosedBlock() {
        BlockBuffer buf = new BlockBuffer();
        Map<String, Object> payload = Map.of("rid", "r1", "member_name", "m1");
        // Start a block without closing it
        buf.consume(payload, "chat.delta", "<a2ui_message>[{\"beginRendering\":");
        Decision d = buf.consume(payload, "chat.final", "<a2ui_message>[{\"beginRendering\":");
        assertThat(d).isNotNull();
        assertThat(d.finalizeWholeEvent).isTrue();
        assertThat(d.suppress).isTrue();
    }

    @Test
    @DisplayName("BlockKey.toString() exposes round/member path")
    void blockKeyToString() {
        BlockKey key = new BlockKey("round-1", "m1");
        assertThat(key.toString()).isEqualTo("round-1/m1");
    }

    @Test
    @DisplayName("A2UI open/close tag constants are wired")
    void tagConstants() {
        assertThat(A2uiParser.A2UI_OPEN_TAG).isEqualTo("<a2ui_message>");
        assertThat(A2uiParser.A2UI_CLOSE_TAG).isEqualTo("</a2ui_message>");
    }
}
