/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.support.Json;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 验证 OutputEvent 的行为与回归场景。
 *
 * @since 0.1.0
 */
class OutputEventTest {
    @Test
    void eventOverridePreservesSemanticTypeInNativeDataPart() {
        var event = OutputEvent.of(FrontendEventType.SERVICE_LEAD_OUT,
                Map.of("content", "需要查容量吗", "data", Map.of("items", List.of())));
        var schema = event.toOutputSchema(2, "message");
        var payload = Json.object(schema.getPayload());
        assertThat(payload).containsEntry("event", "message")
                .containsEntry(OutputEvent.SEMANTIC_TYPE_KEY, "service_lead_out");
        assertThat(OutputEvent.fromPayload(payload).semantic()).isEqualTo(event);
        var mapper = new com.openjiuwen.service.app.controller.a2a.ChunkMapper();
        var chunk = new com.openjiuwen.service.spec.dto.QueryChunk();
        chunk.setType("chunk");
        chunk.setData(Json.object(Json.write(schema)));
        var part = org.junit.jupiter.api.Assertions.assertInstanceOf(org.a2aproject.sdk.spec.DataPart.class,
                mapper.toParts(chunk).get(0));
        assertThat(Json.object(Json.object(part.data()).get("payload"))).isEqualTo(payload);
    }

    @Test
    void semanticTypeCannotBeOverriddenAndNestedPayloadIsSnapshot() {
        var data = new LinkedHashMap<String, Object>(Map.of("value", 100));
        var event = OutputEvent.of(FrontendEventType.SERVICE_LEAD_OUT, Map.of("event", "message", "data", data));
        data.put("value", 0);
        assertThat(event.is(FrontendEventType.SERVICE_LEAD_OUT)).isTrue();
        assertThat(event.data()).containsEntry("value", 100);
        assertThat(event.toOutputSchema(3).getIndex()).isEqualTo(3);
        assertThat(Json.object(event.toOutputSchema(3).getPayload())).isEqualTo(event.payload());
    }
}
