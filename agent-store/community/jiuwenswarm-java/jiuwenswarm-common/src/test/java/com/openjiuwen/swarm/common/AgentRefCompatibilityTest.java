/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.common.e2a.AgentCompat;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.e2a.E2AResponse;
import com.openjiuwen.swarm.common.e2a.GatewayNormalize;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.agent.AgentRequest;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;

/**
 * End-to-end compatibility test for {@code agent_ref} propagation.
 *
 * <p>Verifies acceptance criterion #3: {@code agent_ref} propagates through
 * the full chain:
 * <pre>
 * Message → E2AEnvelope → AgentRequest → AgentResponse/Chunk → E2AResponse
 * </pre>
 */
@DisplayName("agent_ref E2E Compatibility")
class AgentRefCompatibilityTest {

    private static final String TEST_AGENT_REF = "agent-ref-abc-123";

    // ════════════════════ Message → JSON wire key ════════════════════

    @Test
    @DisplayName("Message with agent_ref serializes to wire JSON with agent_ref key")
    void message_agentRefInWireJson() throws Exception {
        Message msg = new Message("req-1", "req", "web", "sess-1", new LinkedHashMap<>(), 0.0, true);
        msg.setAgentRef(TEST_AGENT_REF);
        String json = Json.stringify(msg);
        assertTrue(json.contains("\"agent_ref\""), "JSON should contain agent_ref key");
        assertTrue(json.contains(TEST_AGENT_REF), "JSON should contain the agent_ref value");
    }

    @Test
    @DisplayName("Message without agent_ref serializes without agent_ref key")
    void message_noAgentRefInWireJson() throws Exception {
        Message msg = new Message("req-1", "req", "web", "sess-1", new LinkedHashMap<>(), 0.0, true);
        String json = Json.stringify(msg);
        // agent_ref should not be present in the JSON (null Object serialized as null or omitted)
        assertFalse(json.contains("\"agent_ref\":\"" + TEST_AGENT_REF + "\""));
    }

    @Test
    @DisplayName("agent_ref survives JSON round-trip on Message")
    void message_agentRefRoundTrip() throws Exception {
        Message msg = new Message("req-1", "req", "web", "sess-1", new LinkedHashMap<>(), 0.0, true);
        msg.setAgentRef(TEST_AGENT_REF);
        String json = Json.stringify(msg);
        Message restored = Json.MAPPER.readValue(json, Message.class);
        assertEquals(TEST_AGENT_REF, restored.getAgentRef());
    }

    // ════════════════════ Message → E2AEnvelope ════════════════════

    @Test
    @DisplayName("Message.agent_ref propagates to E2AEnvelope via messageToE2a")
    void messageToE2a_propagatesAgentRef() {
        Message msg = new Message("req-1", "req", "web", "sess-1", new LinkedHashMap<>(), 0.0, true);
        msg.setAgentRef(TEST_AGENT_REF);
        E2AEnvelope env = GatewayNormalize.messageToE2a(msg);
        assertEquals(TEST_AGENT_REF, env.getAgentRef());
    }

    @Test
    @DisplayName("Message without agent_ref produces E2AEnvelope with null agent_ref")
    void messageToE2a_nullAgentRef() {
        Message msg = new Message("req-1", "req", "web", "sess-1", new LinkedHashMap<>(), 0.0, true);
        E2AEnvelope env = GatewayNormalize.messageToE2a(msg);
        assertNull(env.getAgentRef());
    }

    // ════════════════════ E2AEnvelope → AgentRequest ════════════════════

    @Test
    @DisplayName("E2AEnvelope.agent_ref propagates to AgentRequest via e2aToAgentRequest")
    void e2aToAgentRequest_propagatesAgentRef() {
        Message msg = new Message("req-1", "req", "web", "sess-1", new LinkedHashMap<>(), 0.0, true);
        msg.setAgentRef(TEST_AGENT_REF);
        msg.setReqMethod(com.openjiuwen.swarm.common.schema.ReqMethod.CHAT_SEND);
        E2AEnvelope env = GatewayNormalize.messageToE2a(msg);
        AgentRequest req = AgentCompat.e2aToAgentRequest(env);
        assertEquals(TEST_AGENT_REF, req.getAgentRef());
    }

    @Test
    @DisplayName("AgentRequest.agent_ref survives JSON round-trip")
    void agentRequest_agentRefRoundTrip() throws Exception {
        AgentRequest req = new AgentRequest("req-1");
        req.setAgentRef(TEST_AGENT_REF);
        String json = Json.stringify(req);
        AgentRequest restored = Json.MAPPER.readValue(json, AgentRequest.class);
        assertEquals(TEST_AGENT_REF, restored.getAgentRef());
    }

    // ════════════════════ AgentResponse → E2AResponse ════════════════════

    @Test
    @DisplayName("AgentResponse.agent_ref propagates to E2AResponse via e2aResponseFromAgentResponse")
    void agentResponse_propagatesAgentRef() {
        AgentResponse resp = new AgentResponse("req-1", "web");
        resp.setAgentRef(TEST_AGENT_REF);
        resp.setOk(true);
        resp.setPayload(new LinkedHashMap<>(Map.of("result", "done")));
        E2AResponse e2a = GatewayNormalize.e2aResponseFromAgentResponse(resp, "resp-1", 1, null);
        assertEquals(TEST_AGENT_REF, e2a.getAgentRef());
    }

    @Test
    @DisplayName("AgentResponse without agent_ref produces E2AResponse with null agent_ref")
    void agentResponse_nullAgentRef() {
        AgentResponse resp = new AgentResponse("req-1", "web");
        resp.setOk(true);
        resp.setPayload(new LinkedHashMap<>(Map.of("result", "done")));
        E2AResponse e2a = GatewayNormalize.e2aResponseFromAgentResponse(resp, "resp-1", 1, null);
        assertNull(e2a.getAgentRef());
    }

    @Test
    @DisplayName("E2AResponse.agent_ref survives JSON round-trip")
    void e2aResponse_agentRefRoundTrip() throws Exception {
        AgentResponse resp = new AgentResponse("req-1", "web");
        resp.setAgentRef(TEST_AGENT_REF);
        resp.setOk(true);
        resp.setPayload(new LinkedHashMap<>(Map.of("result", "done")));
        E2AResponse e2a = GatewayNormalize.e2aResponseFromAgentResponse(resp, "resp-1", 1, null);
        String json = Json.stringify(e2a);
        E2AResponse restored = Json.MAPPER.readValue(json, E2AResponse.class);
        assertEquals(TEST_AGENT_REF, restored.getAgentRef());
    }

    // ════════════════════ AgentResponseChunk → E2AResponse ════════════════════

    @Test
    @DisplayName("AgentResponseChunk.agent_ref propagates to E2AResponse via e2aResponseFromAgentChunk")
    void agentChunk_propagatesAgentRef() {
        AgentResponseChunk chunk = new AgentResponseChunk("req-1", "web");
        chunk.setAgentRef(TEST_AGENT_REF);
        chunk.setComplete(false);
        chunk.setPayload(new LinkedHashMap<>(Map.of("delta", "hello")));
        E2AResponse e2a = GatewayNormalize.e2aResponseFromAgentChunk(chunk, "resp-1", 1, true, null);
        assertEquals(TEST_AGENT_REF, e2a.getAgentRef());
    }

    @Test
    @DisplayName("AgentResponseChunk without agent_ref produces E2AResponse with null agent_ref")
    void agentChunk_nullAgentRef() {
        AgentResponseChunk chunk = new AgentResponseChunk("req-1", "web");
        chunk.setComplete(false);
        chunk.setPayload(new LinkedHashMap<>(Map.of("delta", "hello")));
        E2AResponse e2a = GatewayNormalize.e2aResponseFromAgentChunk(chunk, "resp-1", 1, true, null);
        assertNull(e2a.getAgentRef());
    }

    // ════════════════════ Full chain ════════════════════

    @Test
    @DisplayName("Full chain: Message → E2AEnvelope → AgentRequest → AgentResponse → E2AResponse")
    void fullChain_agentRefPropagation() {
        // 1. Message with agent_ref
        Message msg = new Message("req-1", "req", "web", "sess-1", new LinkedHashMap<>(), 0.0, true);
        msg.setAgentRef(TEST_AGENT_REF);
        msg.setReqMethod(com.openjiuwen.swarm.common.schema.ReqMethod.CHAT_SEND);

        // 2. Message → E2AEnvelope
        E2AEnvelope env = GatewayNormalize.messageToE2a(msg);
        assertEquals(TEST_AGENT_REF, env.getAgentRef());

        // 3. E2AEnvelope → AgentRequest
        AgentRequest req = AgentCompat.e2aToAgentRequest(env);
        assertEquals(TEST_AGENT_REF, req.getAgentRef());

        // 4. AgentRequest → AgentResponse (simulated agent response)
        AgentResponse resp = new AgentResponse(req.getRequestId(), req.getChannelId());
        resp.setAgentRef(req.getAgentRef());
        resp.setOk(true);
        resp.setPayload(new LinkedHashMap<>(Map.of("result", "completed")));

        // 5. AgentResponse → E2AResponse
        E2AResponse e2aResp = GatewayNormalize.e2aResponseFromAgentResponse(resp, "resp-1", 1, null);
        assertEquals(TEST_AGENT_REF, e2aResp.getAgentRef());
    }
}
