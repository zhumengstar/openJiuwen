/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.acme.notes.agent;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * TextStatsToolTest.
 *
 * @since 2026-09-24
 */
class TextStatsToolTest {
    @Test
    void countsTextWithoutExternalServices() {
        Map<String, Object> result = TextStatsTool.execute(Map.of("text", "hello world\nsecond line"));

        assertThat(result)
                .containsEntry("characters", 23L)
                .containsEntry("words", 4L)
                .containsEntry("lines", 2L);
    }
}
