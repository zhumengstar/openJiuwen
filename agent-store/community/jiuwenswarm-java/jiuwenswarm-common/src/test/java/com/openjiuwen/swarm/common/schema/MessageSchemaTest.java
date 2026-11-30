/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.common.Json;

/**
 * Unit tests for {@link Message} wire serialization — verifies that Jackson
 * emits snake_case keys matching Python's {@code dataclasses.asdict(Message)}.
 *
 * <p>Regression coverage for the {@code @JsonProperty} annotations added to
 * match Python's snake_case field names.
 *
 * @since 0.2.0
 */
class MessageSchemaTest {

    @Test
    void messageSerialize_emitsSnakeCaseKeys() {
        Message msg = new Message("m1", "req", "chan", "sess", new LinkedHashMap<>(), 1234.5, true);
        msg.setChatId("chat-1");
        msg.setUserId("u-1");
        msg.setBotId("b-1");
        msg.setStream(true);
        msg.setStreamId("s-1");
        msg.setStreamSeq(7);
        msg.setGroupDigitalAvatar(true);
        msg.setEnableMemory(Boolean.FALSE);

        Map<String, Object> dict = Json.MAPPER.convertValue(msg, Json.MAP_TYPE);

        assertEquals("m1", dict.get("id"));
        assertEquals("req", dict.get("type"));
        assertEquals("chan", dict.get("channel_id"));
        assertEquals("sess", dict.get("session_id"));
        assertEquals("chat-1", dict.get("chat_id"));
        assertEquals("u-1", dict.get("user_id"));
        assertEquals("b-1", dict.get("bot_id"));
        assertEquals(Boolean.TRUE, dict.get("is_stream"));
        assertEquals("s-1", dict.get("stream_id"));
        assertEquals(7, dict.get("stream_seq"));
        assertEquals(Boolean.TRUE, dict.get("group_digital_avatar"));
        assertEquals(Boolean.FALSE, dict.get("enable_memory"));
    }

    @Test
    void messageDefaults_preservedOnNoArgCtor() {
        Message msg = new Message("m", "req", "c", "s", new LinkedHashMap<>(), 0.0, true);
        assertEquals(Mode.AGENT, msg.getMode());
        assertTrue(msg.isEnableStreaming());
        assertEquals(false, msg.isStream());
        assertEquals(false, msg.isGroupDigitalAvatar());
        assertNull(msg.getEnableMemory());
        assertNull(msg.getStreamSeq());
    }

    @Test
    void messageSetMode_nullCoercesToAgent() {
        Message msg = new Message("m", "req", "c", "s", new LinkedHashMap<>(), 0.0, true);
        msg.setMode(null);
        assertEquals(Mode.AGENT, msg.getMode());
    }

    @Test
    void messageRoundTrip_preservesCoreFields() {
        Message original = new Message("m2", "res", "chan", "sess", new LinkedHashMap<>(), 99.0, true);
        original.setProvider("openai");
        original.setReqMethod(ReqMethod.CHAT_SEND);

        String json = Json.stringify(original);
        Message rebuilt;
        try {
            rebuilt = Json.MAPPER.readValue(json, Message.class);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        assertEquals("m2", rebuilt.getId());
        assertEquals("res", rebuilt.getType());
        assertEquals("chan", rebuilt.getChannelId());
        assertEquals("sess", rebuilt.getSessionId());
        assertEquals("openai", rebuilt.getProvider());
        assertEquals(ReqMethod.CHAT_SEND, rebuilt.getReqMethod());
    }

    @Test
    void mode_fromRaw_handlesValueString() {
        // agent.plan normalizes to AGENT (legacy alias merge).
        assertEquals(Mode.AGENT, Mode.fromRaw("agent.plan"));
        assertEquals(Mode.AGENT, Mode.fromRaw("agent.fast"));
        assertEquals(Mode.AGENT, Mode.fromRaw("agent"));
        assertEquals(Mode.CODE_TEAM, Mode.fromRaw("code.team"));
        assertEquals(Mode.TEAM_PLAN_NORMAL, Mode.fromRaw("team.plan.normal"));
        assertEquals(Mode.TEAM_PLAN_NORMAL, Mode.fromRaw("team.plan"));
    }

    @Test
    void mode_fromRaw_unknownFallsBackToAgent() {
        assertEquals(Mode.AGENT, Mode.fromRaw("nope"));
        assertEquals(Mode.AGENT, Mode.fromRaw(null));
    }

    @Test
    void mode_toRuntimeMode_normalizesLegacyAliases() {
        assertEquals("agent", Mode.AGENT_PLAN.toRuntimeMode());
        assertEquals("agent", Mode.AGENT_FAST.toRuntimeMode());
        assertEquals("agent", Mode.AGENT.toRuntimeMode());
        assertEquals("code.team", Mode.CODE_TEAM.toRuntimeMode());
    }

    @Test
    void reqMethod_fromRaw_knownValueResolves() {
        assertEquals(ReqMethod.CHAT_SEND, ReqMethod.fromRaw("chat.send"));
    }

    @Test
    void reqMethod_fromRaw_unknownReturnsNull() {
        assertNull(ReqMethod.fromRaw("does.not.exist"));
    }

    @Test
    void eventType_fromRaw_knownValueResolves() {
        assertEquals(EventType.HELLO, EventType.fromRaw("hello"));
    }

    @Test
    void eventType_fromRaw_unknownReturnsNull() {
        assertNull(EventType.fromRaw("not-an-event"));
    }
}
