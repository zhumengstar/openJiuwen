/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.common.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class HistoryRecordTest {
    @Test
    void userWithAdditionalPayload_mergesOverDefaultsAndRoundTrips() {
        List<Map<String, Object>> mediaItems = List.of(Map.of(
                "type", "image",
                "filename", "photo.png",
                "path", "/sessions/s1/uploads/photo.png",
                "mime_type", "image/png",
                "size_bytes", 12345));

        HistoryRecord record = HistoryRecord.user("req-1", "web", "看看这张图", 100.0D,
                Map.of("media_items", mediaItems));

        assertThat(record.eventPayload())
                .containsEntry("stream_id", "req-1")
                .containsEntry("sequence", 0)
                .containsEntry("media_items", mediaItems);
        assertThat(record.toMap())
                .containsEntry("stream_id", "req-1")
                .containsEntry("sequence", 0)
                .containsKey("event_payload");
        assertThat(HistoryRecord.fromMap(record.toMap()).eventPayload())
                .containsEntry("media_items", mediaItems);
    }

    @Test
    void userWithoutAdditionalPayload_keepsPythonCompatibleDefaults() {
        HistoryRecord fourArg = HistoryRecord.user("req-2", "web", "hello", 200.0D);
        HistoryRecord fiveArg = HistoryRecord.user("req-2", "web", "hello", 200.0D, null);

        assertThat(fourArg.eventPayload()).containsOnlyKeys("stream_id", "sequence");
        assertThat(fiveArg.eventPayload()).isEqualTo(fourArg.eventPayload());
        assertThat(fourArg.toMap()).containsKey("event_payload").doesNotContainKey("media_items");
    }
}
