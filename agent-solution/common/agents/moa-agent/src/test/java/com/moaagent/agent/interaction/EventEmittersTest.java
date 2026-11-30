/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.support.RailTestSupport;
import com.openjiuwen.core.session.stream.OutputSchema;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * 验证 EventEmitters 的行为及回归场景。
 *
 * @since 0.1.0
 */
class EventEmittersTest {
    @Test
    void emitWritesTextOutputWithOnlyPublicFields() {
        RailTestSupport.RecordingSession session = new RailTestSupport.RecordingSession();

        EventEmitters.emit(RailTestSupport.plainCtx(session), FrontendEventType.THINK_CHUNK,
                Map.of("content", "思考中"));

        assertThat(session.streams).hasSize(1);
        OutputSchema schema = session.streams.get(0);
        assertThat(schema.getType()).isEqualTo("custom");
        assertThat(schema.getIndex()).isZero();
        Map<String, Object> payload = RailTestSupport.payloadAt(session, 0);
        assertThat(payload).containsExactlyInAnyOrderEntriesOf(Map.of("event", "think_chunk", "content", "思考中"));
    }

    @Test
    void emitSwallowsSessionFailureWithoutPropagating() {
        RailTestSupport.RecordingSession failing = new RailTestSupport.RecordingSession() {
            @Override
            public void writeStream(Object chunk) {
                throw new IllegalStateException("session closed");
            }
        };

        EventEmitters.emit(RailTestSupport.plainCtx(failing), FrontendEventType.THINK_END, Map.of());
        // 到这里即未抛出（发射失败记 ERROR 不中断 agent 流程）
    }
}
