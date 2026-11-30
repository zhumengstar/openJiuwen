/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.e2a;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.SwarmException;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;

/**
 * Regression tests for the snake_case wire keys produced when Jackson serializes
 * {@link AgentResponse} / {@link AgentResponseChunk} (the path used by
 * {@code WireCodec.asDict} on the encode-fallback path).
 *
 * <p>Before the {@code @JsonProperty} fix these emitted camelCase keys
 * ({@code requestId}/{@code channelId}/{@code complete}) instead of the
 * Python-expected {@code request_id}/{@code channel_id}/{@code is_complete},
 * breaking cross-language legacy-blob recovery.
 *
 * @since 0.2.0
 */
class WireCodecSerializationTest {

    @Test
    void agentResponse_serialize_emitsSnakeCaseKeys() {
        AgentResponse resp = new AgentResponse("req-1", "chan-1");
        resp.setOk(true);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answer", 42);
        resp.setPayload(payload);

        Map<String, Object> dict = Json.MAPPER.convertValue(resp, Json.MAP_TYPE);

        assertEquals("req-1", dict.get("request_id"));
        assertEquals("chan-1", dict.get("channel_id"));
        assertEquals(Boolean.TRUE, dict.get("ok"));
        assertEquals(42, ((Map<?, ?>) dict.get("payload")).get("answer"));
    }

    @Test
    void agentResponseChunk_serialize_emitsSnakeCaseKeys() {
        AgentResponseChunk chunk = new AgentResponseChunk("req-2", "chan-2");
        chunk.setComplete(true);

        Map<String, Object> dict = Json.MAPPER.convertValue(chunk, Json.MAP_TYPE);

        assertEquals("req-2", dict.get("request_id"));
        assertEquals("chan-2", dict.get("channel_id"));
        assertEquals(Boolean.TRUE, dict.get("is_complete"),
                "is_complete must serialize as 'is_complete' (Python field name), not 'complete'");
    }

    @Test
    void agentResponseRoundTrip_throughJsonPreservesFields() {
        AgentResponse original = new AgentResponse("r", "c");
        original.setOk(false);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("k", "v");
        original.setMetadata(meta);

        String json = Json.stringify(original);
        AgentResponse rebuilt;
        try {
            rebuilt = Json.MAPPER.readValue(json, AgentResponse.class);
        } catch (Exception e) {
            throw new SwarmException("parse failed", e);
        }
        assertEquals("r", rebuilt.getRequestId());
        assertEquals("c", rebuilt.getChannelId());
        assertEquals(false, rebuilt.isOk());
        assertEquals("v", rebuilt.getMetadata().get("k"));
    }

    @Test
    void agentResponseChunkRoundTrip_throughJsonPreservesFields() {
        AgentResponseChunk original = new AgentResponseChunk("r3", "c3");
        original.setComplete(true);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("delta", "hi");
        original.setPayload(payload);

        String json = Json.stringify(original);
        AgentResponseChunk rebuilt;
        try {
            rebuilt = Json.MAPPER.readValue(json, AgentResponseChunk.class);
        } catch (Exception e) {
            throw new SwarmException("parse failed", e);
        }
        assertEquals("r3", rebuilt.getRequestId());
        assertEquals("c3", rebuilt.getChannelId());
        assertTrue(rebuilt.isComplete());
        assertEquals("hi", rebuilt.getPayload().get("delta"));
    }

    @Test
    void legacyBlobKeys_readableByRawDictToAgentResponseShape() {
        // Simulate the stashed-legacy shape that WireCodec reads back:
        // keys must be request_id / channel_id / is_complete (snake_case).
        AgentResponseChunk chunk = new AgentResponseChunk("rr", "cc");
        chunk.setComplete(true);
        Map<String, Object> dict = Json.MAPPER.convertValue(chunk, Json.MAP_TYPE);

        assertTrue(dict.containsKey("request_id"));
        assertTrue(dict.containsKey("channel_id"));
        assertTrue(dict.containsKey("is_complete"));
    }
}
