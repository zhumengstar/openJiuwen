/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * 会话 SSE 旁路：写进会话当前执行的任务；只注销同一任务的登记；任务已落终态或会话没有任务时丢弃。
 */
class DaSessionEventTapTest {
    private final DaTaskEventBuffer buffer = new DaTaskEventBuffer(100, 60_000L);

    @AfterEach
    void cleanUp() {
        DaSessionEventTap.close("tap-s", "t1");
        DaSessionEventTap.close("tap-s", "t2");
        buffer.destroy();
    }

    @Test
    void pushesIntoTheSessionsLiveTaskOnly() {
        DaSessionEventTap.open("tap-s", "t1", buffer);
        DaSessionEventTap.open("tap-s", "t2", buffer);
        DaSessionEventTap.close("tap-s", "t1");

        assertThat(DaSessionEventTap.push("tap-s", "workflow_event", task -> List.of(Map.of("to", task))))
                .contains("t2");
        assertThat(DaSessionEventTap.push("other", "workflow_event", task -> List.of(Map.of("to", task))))
                .isEmpty();
        assertThat(buffer.getEventsSince("t2", null)).extracting(DaEventEnvelope::event)
                .containsExactly("workflow_event");
        assertThat(buffer.getEventsSince("t1", null)).isEmpty();
    }

    @Test
    void finishedTaskOrClosedSessionDropsEvents() {
        DaSessionEventTap.open("tap-s", "t1", buffer);
        buffer.push("t1", "start", Map.of());
        buffer.markCompleted("t1");

        assertThat(DaSessionEventTap.push("tap-s", "workflow_event", task -> List.of(Map.of()))).isEmpty();
        DaSessionEventTap.close("tap-s", "t1");
        assertThat(DaSessionEventTap.push("tap-s", "workflow_event", task -> List.of(Map.of()))).isEmpty();
        assertThat(buffer.getEventsSince("t1", null)).extracting(DaEventEnvelope::event).containsExactly("start");
    }
}
