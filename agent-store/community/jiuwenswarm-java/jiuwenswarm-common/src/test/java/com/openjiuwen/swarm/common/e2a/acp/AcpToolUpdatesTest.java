/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.e2a.acp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.common.schema.EventType;

/**
 * Unit tests for {@link AcpToolUpdates}, mirroring the Python
 * {@code acp_tool_updates.py} behavior for tool-name normalization and
 * reasoning-event inference.
 *
 * @since 0.2.0
 */
class AcpToolUpdatesTest {

    @Test
    void normalizeToolName_appliesAliasMap() {
        assertEquals("mcp_free_search", AcpToolUpdates.normalizeToolName("free_search"));
        assertEquals("mcp_exec_command", AcpToolUpdates.normalizeToolName("exec_command"));
    }

    @Test
    void normalizeToolName_passesThroughUnknownNames() {
        assertEquals("read_file", AcpToolUpdates.normalizeToolName("read_file"));
        assertEquals("list", AcpToolUpdates.normalizeToolName("list"));
    }

    @Test
    void normalizeToolName_handlesWhitespaceAndNull() {
        assertEquals("read_file", AcpToolUpdates.normalizeToolName("  read_file  "));
        assertEquals("mcp_free_search", AcpToolUpdates.normalizeToolName(" free_search "));
        assertEquals("", AcpToolUpdates.normalizeToolName(null));
    }

    @Test
    void isReasoningEvent_detectsChatReasoningEventType() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "thinking...");
        assertTrue(AcpToolUpdates.isReasoningEvent(EventType.CHAT_REASONING, payload));
    }

    @Test
    void isReasoningEvent_detectsSourceChunkType() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source_chunk_type", "llm_reasoning");
        assertTrue(AcpToolUpdates.isReasoningEvent("chat.delta", payload));
    }

    @Test
    void isReasoningEvent_detectsPayloadEventType() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "chat.reasoning");
        assertTrue(AcpToolUpdates.isReasoningEvent("chat.delta", payload));
    }

    @Test
    void isReasoningEvent_returnsFalseForPlainDelta() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "assistant text");
        assertFalse(AcpToolUpdates.isReasoningEvent(EventType.CHAT_DELTA, payload));
    }

    @Test
    void isReasoningEvent_handlesNullPayload() {
        assertFalse(AcpToolUpdates.isReasoningEvent("chat.delta", null));
    }

    @Test
    void buildAcpTodoUpdate_returnsNullWhenNoTodos() {
        Map<String, Object> payload = new LinkedHashMap<>();
        assertNull(AcpToolUpdates.buildAcpTodoUpdate(payload));
    }
}
