/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.a2ui.A2uiParser;
import com.openjiuwen.swarm.server.runtime.a2ui.runtime.A2uiResponseFinalization.FastPathResult;
import com.openjiuwen.swarm.server.runtime.a2ui.runtime.A2uiResponseFinalization.RetryWithoutA2UICall;
import com.openjiuwen.swarm.server.runtime.a2ui.runtime.A2uiRuntimeFinalizer.RepairCall;

/**
 * Behavioural parity tests for {@link A2uiResponseFinalization}.
 */
class A2uiResponseFinalizationTest {

    private static final String VALID_BLOCK =
            "<a2ui_message>[{\"beginRendering\":{\"root\":\"root\",\"surface\":{}}}]</a2ui_message>";

    @Test
    @DisplayName("hasParseableTaggedA2uiBlocks: true for parseable blocks, false otherwise")
    void hasParseableTaggedA2uiBlocksDetection() {
        assertThat(A2uiResponseFinalization.hasParseableTaggedA2uiBlocks(VALID_BLOCK)).isTrue();
        assertThat(A2uiResponseFinalization.hasParseableTaggedA2uiBlocks(null)).isFalse();
        assertThat(A2uiResponseFinalization.hasParseableTaggedA2uiBlocks("")).isFalse();
        assertThat(A2uiResponseFinalization.hasParseableTaggedA2uiBlocks("no tag")).isFalse();
        String malformed = "<a2ui_message>not json</a2ui_message>";
        assertThat(A2uiResponseFinalization.hasParseableTaggedA2uiBlocks(malformed)).isFalse();
    }

    @Test
    @DisplayName("finalizeA2uiAssistantContent: a2ui_enabled=false → content unchanged")
    void disabledReturnsContent() {
        String result = A2uiResponseFinalization.finalizeA2uiAssistantContent(
                "anything with <a2ui_message>", "q", "rid", null, false, null).join();
        assertThat(result).isEqualTo("anything with <a2ui_message>");
    }

    @Test
    @DisplayName("finalizeA2uiAssistantContent: non-A2UI content → unchanged")
    void nonA2uiContentReturnsUnchanged() {
        String result = A2uiResponseFinalization.finalizeA2uiAssistantContent(
                "plain text", "q", "rid", null, true, null).join();
        assertThat(result).isEqualTo("plain text");
    }

    @Test
    @DisplayName("finalizeA2uiAssistantContent: fast-path returns content unchanged for valid block")
    void fastPathReturnsContent() {
        String result = A2uiResponseFinalization.finalizeA2uiAssistantContent(
                VALID_BLOCK, "q", "rid", null, true, null).join();
        assertThat(result).isEqualTo(VALID_BLOCK);
    }

    @Test
    @DisplayName("finalizeA2uiAssistantContent: repair succeeded → content changes")
    void repairSucceeds() {
        RepairCall repair = prompt -> CompletableFuture.completedFuture(VALID_BLOCK);
        String result = A2uiResponseFinalization.finalizeA2uiAssistantContent(
                "{\"beginRendering\":oops",
                "q", "rid", repair, true, null).join();
        assertThat(result).isNotEqualTo("{\"beginRendering\":oops");
    }

    @Test
    @DisplayName("finalizeA2uiAssistantContent: repair exhausted → retry-without-A2UI path")
    void retryWithoutA2ui() {
        // Repair returns a tagged A2UI block with unparseable body so the validator rejects it.
        RepairCall repair = prompt -> "<a2ui_message>not json</a2ui_message>";
        AtomicInteger retryCalls = new AtomicInteger();
        RetryWithoutA2UICall retry = q -> {
            retryCalls.incrementAndGet();
            return "plain text answer for: " + q;
        };
        String result = A2uiResponseFinalization.finalizeA2uiAssistantContent(
                "<a2ui_message>not json</a2ui_message>",
                "query", "rid", repair, true, retry).join();
        assertThat(result).isEqualTo("plain text answer for: query");
        assertThat(retryCalls).hasValue(1);
    }

    @Test
    @DisplayName("FastPathResult: data record stores the validation status and error")
    void fastPathResultRecord() {
        FastPathResult ok = new FastPathResult(true, null);
        FastPathResult err = new FastPathResult(false, "bad");
        assertThat(ok.valid()).isTrue();
        assertThat(ok.error()).isNull();
        assertThat(err.valid()).isFalse();
        assertThat(err.error()).isEqualTo("bad");
    }

    @Test
    @DisplayName("A2uiParser open/close tags are wired into ResponseFinalization")
    void parserTagsAreAvailable() {
        assertThat(A2uiParser.A2UI_OPEN_TAG).isEqualTo("<a2ui_message>");
        assertThat(A2uiParser.A2UI_CLOSE_TAG).isEqualTo("</a2ui_message>");
    }
}
