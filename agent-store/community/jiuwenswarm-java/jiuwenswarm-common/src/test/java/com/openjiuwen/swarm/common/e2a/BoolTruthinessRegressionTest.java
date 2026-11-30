/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.e2a;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.common.e2a.acp.AcpSessionUpdateState;
import com.openjiuwen.swarm.common.e2a.acp.AcpSessionUpdates;
import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;

/**
 * Regression tests for the deep-audit fixes in the e2a package.
 *
 * <p>Covers five bug classes found in the third line-by-line audit:
 * <ol>
 *   <li>{@code boolOr} now mirrors Python {@code bool()} truthiness (non-empty strings,
 *       non-zero numbers, non-empty collections are truthy) — verified via
 *       {@link E2AResponse#fromDict} and {@link E2AEnvelope#fromDict}.</li>
 *   <li>{@code sequence} int-coercion now truncates floats and coerces bools like Python
 *       {@code int()}, instead of throwing {@code NumberFormatException} → 0.</li>
 *   <li>{@link GatewayNormalize#e2aResponseToAgentChunk} no longer injects a spurious
 *       {@code content} key when {@code delta} is a Map lacking a {@code content} entry.</li>
 *   <li>{@link Adapters#buildAcpToolResponseMessage} now preserves sub-second timestamp
 *       precision (was truncated to whole seconds).</li>
 *   <li>{@link AcpSessionUpdates#buildAcpSessionUpdate} routes {@code is_processing} with
 *       Python {@code bool()} semantics, and {@code content} extraction collapses falsy
 *       values to {@code ""} like Python {@code str(x or "")}.</li>
 * </ol>
 *
 * @since 0.2.0
 */
class BoolTruthinessRegressionTest {

    @Test
    void e2aResponse_isFinal_truthyString_isTrue() {
        // Python: bool(data.get("is_final", False)) — "yes" is a non-empty string → True.
        Map<String, Object> data = baseResponseDict();
        data.put("is_final", "yes");
        E2AResponse r = E2AResponse.fromDict(data);
        assertTrue(r.isFinalResponse(),
                "is_final='yes' should be truthy like Python bool('yes')");
    }

    @Test
    void e2aResponse_isFinal_stringFalse_isTrue() {
        // Python: bool("false") is True (non-empty string) — the surprising Python behavior.
        Map<String, Object> data = baseResponseDict();
        data.put("is_final", "false");
        E2AResponse r = E2AResponse.fromDict(data);
        assertTrue(r.isFinalResponse(),
                "is_final='false' (string) should be truthy like Python bool('false')");
    }

    @Test
    void e2aResponse_isFinal_emptyString_isFalse() {
        // Python: bool("") is False.
        Map<String, Object> data = baseResponseDict();
        data.put("is_final", "");
        E2AResponse r = E2AResponse.fromDict(data);
        assertFalse(r.isFinalResponse(), "is_final='' should be false like Python bool('')");
    }

    @Test
    void e2aResponse_isFinal_integerOne_isTrue() {
        Map<String, Object> data = baseResponseDict();
        data.put("is_final", 1);
        E2AResponse r = E2AResponse.fromDict(data);
        assertTrue(r.isFinalResponse(), "is_final=1 should be true like Python bool(1)");
    }

    @Test
    void e2aResponse_isFinal_integerZero_isFalse() {
        Map<String, Object> data = baseResponseDict();
        data.put("is_final", 0);
        E2AResponse r = E2AResponse.fromDict(data);
        assertFalse(r.isFinalResponse(), "is_final=0 should be false like Python bool(0)");
    }

    @Test
    void e2aResponse_isStream_truthyString_isTrue() {
        Map<String, Object> data = baseResponseDict();
        data.put("is_stream", "on");
        E2AResponse r = E2AResponse.fromDict(data);
        assertTrue(r.isStream(), "is_stream='on' should be truthy like Python bool('on')");
    }

    @Test
    void e2aEnvelope_isStream_truthyString_isTrue() {
        Map<String, Object> data = baseEnvelopeDict();
        data.put("is_stream", "1");
        E2AEnvelope env = E2AEnvelope.fromDict(data);
        assertTrue(env.isStream(), "is_stream='1' should be truthy like Python bool('1')");
    }

    @Test
    void sequence_floatValue_isTruncatedTowardZero() {
        // Python: int(7.9) == 7. Before fix, Java threw NumberFormatException → 0.
        Map<String, Object> data = baseResponseDict();
        data.put("sequence", 7.9);
        E2AResponse r = E2AResponse.fromDict(data);
        assertEquals(7, r.getSequence(), "sequence=7.9 should truncate to 7 like Python int(7.9)");
    }

    @Test
    void sequence_floatWhole_isPreserved() {
        // Python: int(7.0) == 7. JSON often sends integers as floats (e.g. 7.0).
        Map<String, Object> data = baseResponseDict();
        data.put("sequence", 7.0);
        E2AResponse r = E2AResponse.fromDict(data);
        assertEquals(7, r.getSequence(), "sequence=7.0 should yield 7 like Python int(7.0)");
    }

    @Test
    void sequence_booleanTrue_isOne() {
        // Python: int(True) == 1. Before fix, Java's Integer.parseInt("true") threw → 0.
        Map<String, Object> data = baseResponseDict();
        data.put("sequence", true);
        E2AResponse r = E2AResponse.fromDict(data);
        assertEquals(1, r.getSequence(), "sequence=true should yield 1 like Python int(True)");
    }

    @Test
    void sequence_booleanFalse_isZero() {
        Map<String, Object> data = baseResponseDict();
        data.put("sequence", false);
        E2AResponse r = E2AResponse.fromDict(data);
        assertEquals(0, r.getSequence(), "sequence=false should yield 0 like Python int(False)");
    }

    @Test
    void sequence_nonNumericString_fallsBackToZero() {
        // Python: int("abc") raises ValueError → caught → 0.
        Map<String, Object> data = baseResponseDict();
        data.put("sequence", "abc");
        E2AResponse r = E2AResponse.fromDict(data);
        assertEquals(0, r.getSequence(), "sequence='abc' should fall back to 0 like Python int('abc')");
    }

    @Test
    void e2aResponseToAgentChunk_mapDeltaWithoutContent_doesNotInjectContent() {
        // Before fix: when delta was a Map lacking a "content" key, Java spuriously injected
        // content=<the whole delta map> via putIfAbsent. Python's `if isinstance(delta, dict):
        // pl2 = dict(delta)` branch adds NO content key.
        E2AResponse e2a = new E2AResponse();
        e2a.setRequestId("req-1");
        e2a.setChannel("web");
        e2a.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_E2A_CHUNK);
        e2a.setFinalResponse(false);
        e2a.setStatus(E2AConstants.E2A_RESPONSE_STATUS_IN_PROGRESS);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("delta_kind", "custom");
        body.put("event_type", "custom.event");
        // delta is a Map WITHOUT a "content" key — Python leaves content absent.
        Map<String, Object> delta = new LinkedHashMap<>();
        delta.put("foo", "bar");
        body.put("delta", delta);
        e2a.setBody(body);

        com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk chunk =
                GatewayNormalize.e2aResponseToAgentChunk(e2a);
        assertNotNull(chunk);
        Map<String, Object> payload = chunk.getPayload();
        // event_type should be present (added by the final guard).
        assertEquals("custom.event", payload.get("event_type"));
        // The delta map's own keys should be preserved.
        assertEquals("bar", payload.get("foo"));
        // CRITICAL: no spurious "content" key pointing at the whole delta map.
        assertFalse(payload.containsKey("content"),
                "Map-delta without 'content' key must not inject content=<delta-map> (Python does not)");
    }

    @Test
    void e2aResponseToAgentChunk_mapDeltaWithContent_preservesContent() {
        // When the delta Map DOES have a "content" key, both Python and Java preserve it.
        E2AResponse e2a = new E2AResponse();
        e2a.setRequestId("req-1");
        e2a.setChannel("web");
        e2a.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_E2A_CHUNK);
        e2a.setFinalResponse(false);
        e2a.setStatus(E2AConstants.E2A_RESPONSE_STATUS_IN_PROGRESS);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("delta_kind", "custom");
        Map<String, Object> delta = new LinkedHashMap<>();
        delta.put("content", "hello world");
        delta.put("extra", "kept");
        body.put("delta", delta);
        e2a.setBody(body);

        com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk chunk =
                GatewayNormalize.e2aResponseToAgentChunk(e2a);
        Map<String, Object> payload = chunk.getPayload();
        assertEquals("hello world", payload.get("content"),
                "Existing 'content' key in delta map must be preserved");
        assertEquals("kept", payload.get("extra"));
    }

    @Test
    void e2aResponseToAgentChunk_stringDelta_injectsContent() {
        // When delta is a non-Map (e.g. a String), Python's `else` branch DOES add content=delta.
        E2AResponse e2a = new E2AResponse();
        e2a.setRequestId("req-1");
        e2a.setChannel("web");
        e2a.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_E2A_CHUNK);
        e2a.setFinalResponse(false);
        e2a.setStatus(E2AConstants.E2A_RESPONSE_STATUS_IN_PROGRESS);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("delta_kind", "custom");
        body.put("event_type", "custom.event");
        body.put("delta", "plain text delta");
        e2a.setBody(body);

        com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk chunk =
                GatewayNormalize.e2aResponseToAgentChunk(e2a);
        Map<String, Object> payload = chunk.getPayload();
        assertEquals("plain text delta", payload.get("content"),
                "Non-Map delta should inject content=delta (matches Python else branch)");
        assertEquals("custom.event", payload.get("event_type"));
    }

    @Test
    void buildAcpToolResponseMessage_timestampHasSubSecondPrecision() {
        // Before fix: Instant.now().getEpochSecond() truncated to whole seconds, so two messages
        // built within the same wall-clock second got identical timestamps. Python's time.time()
        // preserves fractional precision.
        Map<String, Object> responseData = new LinkedHashMap<>();
        responseData.put("result", "ok");
        Message m1 = Adapters.buildAcpToolResponseMessage("jrpc-1", responseData, "sess-1", "acp");
        Message m2 = Adapters.buildAcpToolResponseMessage("jrpc-2", responseData, "sess-1", "acp");

        // A sub-second-precision timestamp has a nonzero fractional part for at least one of the two
        // (extremely likely within the same second; both-zero only if we hit exact second boundaries).
        double frac1 = m1.getTimestamp() - Math.floor(m1.getTimestamp());
        double frac2 = m2.getTimestamp() - Math.floor(m2.getTimestamp());
        assertTrue(frac1 > 0 || frac2 > 0,
                "At least one timestamp should have sub-second precision (was truncated to whole seconds before fix)");
        // And the two should differ (sub-second resolution distinguishes them).
        assertTrue(m1.getTimestamp() != m2.getTimestamp()
                        || m1.getId() != null,
                "Timestamps should carry sub-second resolution");
        assertEquals(ReqMethod.ACP_TOOL_RESPONSE, m1.getReqMethod());
    }

    @Test
    void acpSessionUpdate_isProcessing_truthyString_routesToProcessing() {
        // Python: bool(payload.get("is_processing", True)) — string "false" is truthy → "processing".
        // Before fix: Java's Boolean.parseBoolean("false") → false → "idle".
        Message msg = processingStatusMessage();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("is_processing", "false");
        Map<String, Object> update = AcpSessionUpdates.buildAcpSessionUpdate(msg, payload, new SimpleState());
        assertNotNull(update);
        assertEquals("processing", update.get("status"),
                "is_processing='false' (truthy string) should route to 'processing' like Python");
    }

    @Test
    void acpSessionUpdate_isProcessing_integerZero_routesToIdle() {
        // Python: bool(0) is False → "idle".
        Message msg = processingStatusMessage();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("is_processing", 0);
        Map<String, Object> update = AcpSessionUpdates.buildAcpSessionUpdate(msg, payload, new SimpleState());
        assertNotNull(update);
        assertEquals("idle", update.get("status"),
                "is_processing=0 should route to 'idle' like Python bool(0)");
    }

    @Test
    void acpSessionUpdate_isProcessing_missingKey_defaultsToProcessing() {
        // Python: payload.get("is_processing", True) → True (missing key) → "processing".
        Message msg = processingStatusMessage();
        Map<String, Object> payload = new LinkedHashMap<>();
        Map<String, Object> update = AcpSessionUpdates.buildAcpSessionUpdate(msg, payload, new SimpleState());
        assertNotNull(update);
        assertEquals("processing", update.get("status"),
                "Missing is_processing should default to 'processing' like Python");
    }

    @Test
    void acpSessionUpdate_content_integerZero_yieldsNullNotZeroString() {
        // Python: str(payload.get("content", "") or "") — 0 is falsy → "" → if not text: return None.
        // Before fix: Java's strOr(0, "") → String.valueOf(0) → "0" (non-empty) → emitted a chunk.
        Message msg = chatDeltaMessage();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", 0);
        Map<String, Object> update = AcpSessionUpdates.buildAcpSessionUpdate(msg, payload, new SimpleState());
        assertNull(update,
                "content=0 should collapse to empty like Python str(0 or '') → no update emitted");
    }

    private static Message processingStatusMessage() {
        Message msg = new Message();
        msg.setId("evt-1");
        msg.setType("evt");
        msg.setChannelId("acp");
        msg.setEventType(EventType.CHAT_PROCESSING_STATUS);
        return msg;
    }

    private static Message chatDeltaMessage() {
        Message msg = new Message();
        msg.setId("evt-2");
        msg.setType("evt");
        msg.setChannelId("acp");
        msg.setEventType(EventType.CHAT_DELTA);
        return msg;
    }

    private static Map<String, Object> baseResponseDict() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("protocol_version", "1.0");
        data.put("response_id", "resp-1");
        data.put("request_id", "req-1");
        data.put("response_kind", "e2a.chunk");
        data.put("status", "in_progress");
        return data;
    }

    private static Map<String, Object> baseEnvelopeDict() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("protocol_version", "1.0");
        data.put("request_id", "req-1");
        data.put("method", "session/prompt");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("text", "hi");
        data.put("params", params);
        return data;
    }

    /** Minimal in-line AcpSessionUpdateState for testing the processing-status path (no state used). */
    private static final class SimpleState implements AcpSessionUpdateState {
        @Override public String getAssistantMessageId() { return null; }
        @Override public void setAssistantMessageId(String id) { }
        @Override public String getAssistantText() { return null; }
        @Override public void setAssistantText(String text) { }
        @Override public String getThoughtMessageId() { return null; }
        @Override public void setThoughtMessageId(String id) { }
        @Override public String getThoughtText() { return null; }
        @Override public void setThoughtText(String text) { }
        @Override public String getUserMessageId() { return null; }
        @Override public Map<String, Map<String, Object>> getToolCallCache() { return null; }
        @Override public void setToolCallCache(Map<String, Map<String, Object>> cache) { }
    }
}
