/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests for server-sent event frame parsing in both the bare JSON and the standard dialect.
 *
 * @since 0.1.3
 */
class SseFrameReaderTest {
    @Test
    void acceptLegacyBareJsonFramesYieldsEachPayload() {
        List<String> payloads = feed("﻿{\"type\":\"init\"}", "", "{\"type\":\"stdout\",\"text\":\"a\\n\"}", "");

        assertThat(payloads).containsExactly("{\"type\":\"init\"}", "{\"type\":\"stdout\",\"text\":\"a\\n\"}");
    }

    @Test
    void acceptStandardFramesWithMetadataAndCommentsYieldsDataOnly() {
        List<String> payloads = feed(": keepalive", "event: message", "id: 7", "data: {\"a\":", "data: 1}", "");

        assertThat(payloads).containsExactly("{\"a\":\n1}");
    }

    @Test
    void flushTrailingFrameWithoutBlankLineIsReturned() {
        SseFrameReader reader = new SseFrameReader();
        reader.accept("data: {\"last\":true}");

        assertThat(reader.flush()).contains("{\"last\":true}");
        assertThat(reader.flush()).isEmpty();
    }

    private static List<String> feed(String... lines) {
        SseFrameReader reader = new SseFrameReader();
        List<String> payloads = new ArrayList<>();
        for (String line : lines) {
            reader.accept(line).ifPresent(payloads::add);
        }
        return payloads;
    }
}
