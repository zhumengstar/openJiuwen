/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.e2a;

import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.e2a.E2AConstants;
import com.openjiuwen.swarm.common.e2a.E2AResponse;
import com.openjiuwen.swarm.common.e2a.GatewayNormalize;
import com.openjiuwen.swarm.common.e2a.WireCodec;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Translates between the gateway's E2A wire protocol and the runtime's
 * {@link ServeRequest} / {@link QueryResponse} / {@link QueryChunk} model.
 *
 * <p>The gateway sends {@link E2AEnvelope} frames over WebSocket; this bridge
 * converts them into the protocol-neutral {@link ServeRequest} that the
 * runtime's {@link com.openjiuwen.service.spec.spi.ServeOrchestrator} consumes,
 * and converts the runtime's responses back into E2A wire dicts that the
 * gateway's {@link WireCodec} can parse.
 *
 * <p>Field mapping (E2A envelope to ServeRequest):
 * <ul>
 *   <li>{@code session_id} to {@code conversationId}</li>
 *   <li>{@code user_id} to {@code userId}</li>
 *   <li>{@code params.messages} / {@code params.query} / {@code params.content}
 *       to {@code messages}</li>
 *   <li>{@code is_stream} to {@code stream}</li>
 * </ul>
 *
 * <p>Response mapping (runtime to E2A wire):
 * <ul>
 *   <li>{@link QueryResponse} to {@code e2a.complete} wire dict (unary)</li>
 *   <li>{@link QueryChunk} to {@code e2a.chunk} wire dicts, with a final
 *       {@code e2a.complete} marker when the stream ends</li>
 * </ul>
 *
 * @since 0.2.0
 */
public final class E2AServeBridge {

    private E2AServeBridge() {
    }

    /**
     * Convert an E2A envelope into a serve request for the orchestrator.
     *
     * @param envelope the inbound E2A envelope
     * @return the serve request
     * @since 0.2.0
     */
    public static ServeRequest toServeRequest(E2AEnvelope envelope) {
        ServeRequest serve = new ServeRequest();
        serve.setConversationId(envelope.getSessionId());
        serve.setUserId(envelope.getUserId() != null ? envelope.getUserId() : "anonymous");
        serve.setTenantId(serve.getUserId());
        serve.setStream(envelope.isStream());

        Map<String, Object> params = envelope.getParams();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("request_id", envelope.getRequestId());
        metadata.put("channel_id", envelope.getChannel() == null ? "default" : envelope.getChannel());
        if (params != null) {
            copyMetadata(params, metadata, "mode", "work_mode", "sub_mode", "project_id", "project_dir", "workspace_dir",
                    "model_name", "model_revision", "channel_policy_revision", "model_tool_revision",
                    "skill_revision", "runtime_revision");
            Object messages = params.get("messages");
            if (messages instanceof List<?> list) {
                serve.setMessages(toMessageList(list));
            } else {
                Object query = params.get("query");
                if (query == null) {
                    query = params.get("content");
                }
                if (query instanceof String s && !s.isBlank()) {
                    Map<String, Object> userMsg = new LinkedHashMap<>();
                    userMsg.put("role", "user");
                    userMsg.put("content", s);
                    serve.setMessages(List.of(userMsg));
                }
            }
        }
        serve.setMetadata(metadata);
        if (serve.getMessages().isEmpty()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("role", "user");
            empty.put("content", "");
            serve.setMessages(List.of(empty));
        }
        return serve;
    }

    private static void copyMetadata(Map<String, Object> source, Map<String, Object> target, String... keys) {
        for (String key : keys) {
            Object value = source.get(key);
            if (value != null) {
                target.put(key, value);
            }
        }
    }

    /**
     * Convert a non-streaming query response into an E2A wire dict.
     *
     * @param response      the runtime query response
     * @param envelope      the original inbound envelope (for request_id / channel routing)
     * @param responseId    the response id to assign
     * @return the E2A wire dict ready for JSON serialization
     * @since 0.2.0
     */
    public static Map<String, Object> toWireUnary(QueryResponse response, E2AEnvelope envelope, String responseId) {
        AgentResponse agent = new AgentResponse(envelope.getRequestId(), envelope.getChannel());
        agent.setOk(true);
        agent.setPayload(toPayloadMap(response.getResult()));
        return WireCodec.encodeAgentResponseForWire(agent, responseId, 0);
    }

    /**
     * Convert a streaming query chunk into an E2A wire dict.
     *
     * @param chunk         the runtime chunk
     * @param envelope      the original inbound envelope
     * @param responseId    the response id to assign
     * @param sequence      the sequence counter (incremented per chunk)
     * @param isFinal       whether this is the final frame in the stream
     * @return the E2A wire dict ready for JSON serialization
     * @since 0.2.0
     */
    public static Map<String, Object> toWireChunk(QueryChunk chunk, E2AEnvelope envelope, String responseId,
        int sequence, boolean isFinal) {
        AgentResponseChunk agentChunk = new AgentResponseChunk(envelope.getRequestId(), envelope.getChannel());
        agentChunk.setPayload(toPayloadMap(chunk.getData()));
        agentChunk.setComplete(isFinal);
        return WireCodec.encodeAgentChunkForWire(agentChunk, responseId, sequence, envelope.isStream());
    }

    /**
     * Build an E2A error wire dict for a request that failed.
     *
     * @param envelope   the original inbound envelope
     * @param responseId the response id
     * @param code       the error code
     * @param message    the error message
     * @return the E2A wire dict
     * @since 0.2.0
     */
    public static Map<String, Object> toWireError(E2AEnvelope envelope, String responseId, String code,
        String message) {
        AgentResponse agent = new AgentResponse(envelope.getRequestId(), envelope.getChannel());
        agent.setOk(false);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("code", code);
        payload.put("error", message);
        agent.setPayload(payload);
        return WireCodec.encodeAgentResponseForWire(agent, responseId, 0);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> toMessageList(List<?> raw) {
        java.util.List<Map<String, Object>> result = new java.util.ArrayList<>();
        for (Object item : raw) {
            if (item instanceof Map<?, ?> m) {
                Map<String, Object> msg = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    msg.put(String.valueOf(e.getKey()), e.getValue());
                }
                result.add(msg);
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toPayloadMap(Object data) {
        if (data == null) {
            return new LinkedHashMap<>();
        }
        if (data instanceof Map<?, ?> m) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                result.put(String.valueOf(e.getKey()), e.getValue());
            }
            return result;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", data);
        return result;
    }
}
