/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Gateway-side normalization between Channel {@link Message}/{@link AgentRequest} fields and the E2A envelope/response.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.gateway_normalize}. Converts inbound {@code Message} (with the
 * digital-avatar memory-disable logic), builds a fallback envelope when normalization fails (512 KB JSON cap), and
 * maps between legacy agent wire objects and {@link E2AResponse} (including {@code chat.delta} reasoning/text delta
 * kinds and {@code cron}/{@code acp.output_request} kinds).
 *
 * @since 0.2.0
 */
public final class GatewayNormalize {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayNormalize.class);

    /** Internal channel_context key (channel business must not use this prefix). */
    public static final String E2A_INTERNAL_CONTEXT_KEY = "_jiuwenswarm";

    public static final String E2A_FALLBACK_FAILED_KEY = "normalize_failed";
    public static final String E2A_LEGACY_AGENT_REQUEST_KEY = "legacy_agent_request";

    /** Max JSON bytes for a stashed legacy agent request. */
    public static final int MAX_LEGACY_AGENT_REQUEST_JSON_BYTES = 512_000;

    private GatewayNormalize() {
    }

    /**
     * Build a dict from a {@link Message} consistent with the historical WebSocket shape (for fallback
     * {@code legacy_agent_request}).
     *
     * @param msg source message
     * @return legacy dict
     * @since 0.2.0
     */
    public static Map<String, Object> messageToLegacyAgentDict(Message msg) {
        ReqMethod rm = msg.getReqMethod();
        String rmVal = rm == null ? metadataMethod(msg) : rm.value();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("request_id", msg.getId());
        out.put("channel_id", msg.getChannelId());
        out.put("session_id", msg.getSessionId());
        out.put("user_id", msg.getUserId());
        out.put("req_method", rmVal);
        out.put("params", msg.getParams() != null ? new LinkedHashMap<>(msg.getParams()) : new LinkedHashMap<>());
        out.put("is_stream", msg.isStream());
        out.put("timestamp", msg.getTimestamp());
        if (msg.getMetadata() != null && !msg.getMetadata().isEmpty()) {
            out.put("metadata", new LinkedHashMap<>(msg.getMetadata()));
        }
        return out;
    }

    /**
     * Build a fallback E2A envelope when normalization fails; carries the legacy snapshot in {@code channel_context}.
     *
     * @param legacy legacy agent dict
     * @return a fallback envelope
     * @since 0.2.0
     */
    public static E2AEnvelope buildFallbackE2A(Map<String, Object> legacy) {
        Map<String, Object> within = legacyPayloadWithinLimit(new LinkedHashMap<>(legacy));
        String rid = String.valueOf(within.getOrDefault("request_id", ""));
        Map<String, Object> internal = new LinkedHashMap<>();
        internal.put(E2A_FALLBACK_FAILED_KEY, true);
        internal.put(E2A_LEGACY_AGENT_REQUEST_KEY, within);
        Map<String, Object> cc = new LinkedHashMap<>();
        cc.put(E2A_INTERNAL_CONTEXT_KEY, internal);

        E2AEnvelope env = new E2AEnvelope();
        env.setProtocolVersion(E2AEnvelope.E2A_PROTOCOL_VERSION);
        env.setRequestId(rid.isEmpty() ? null : rid);
        Object channel = within.get("channel_id");
        env.setChannel(channel == null || String.valueOf(channel).isEmpty() ? null : String.valueOf(channel));
        env.setSessionId(within.get("session_id") == null ? null : String.valueOf(within.get("session_id")));
        Object uid = within.get("user_id");
        env.setUserId(uid == null || String.valueOf(uid).isEmpty() ? null : String.valueOf(uid));
        env.setMethod(null);
        env.setParams(new LinkedHashMap<>());
        env.setStream(boolOr(within.get("is_stream"), false));
        env.setChannelContext(cc);
        return env;
    }

    /**
     * Convert a {@link Message} to an {@link E2AEnvelope} (no fallback).
     *
     * @param msg source message
     * @return the normalized envelope
     * @since 0.2.0
     */
    public static E2AEnvelope messageToE2a(Message msg) {        Map<String, Object> d = new LinkedHashMap<>();
        d.put("request_id", msg.getId());
        d.put("channel_id", msg.getChannelId());
        d.put("session_id", msg.getSessionId());
        d.put("user_id", msg.getUserId());
        d.put("chat_id", msg.getChatId());
        d.put("params", msg.getParams() != null ? new LinkedHashMap<>(msg.getParams()) : new LinkedHashMap<>());
        d.put("is_stream", msg.isStream());
        d.put("timestamp", msg.getTimestamp());
        if (msg.getReqMethod() != null) {
            d.put("method", msg.getReqMethod().value());
        } else {
            String rawMethod = metadataMethod(msg);
            if (rawMethod != null) {
                d.put("method", rawMethod);
            }
        }
        Map<String, Object> metadata = new LinkedHashMap<>(
                msg.getMetadata() != null ? msg.getMetadata() : Map.of());

        Object avatarMode = metadata.get("avatar_mode");
        boolean isGroupChat = boolOr(avatarMode, false);
        boolean shouldDisableMemory = msg.getEnableMemory() != null && !msg.getEnableMemory()
                && msg.isGroupDigitalAvatar() && isGroupChat;
        boolean finalEnableMemory = !shouldDisableMemory;
        if (msg.getEnableMemory() != null) {
            metadata.put("enable_memory", finalEnableMemory);
        }
        LOG.info("[E2A][enable_memory] msg.enable_memory={} msg.group_digital_avatar={} is_group_chat={} "
                + "should_disable={} final={}", msg.getEnableMemory(), msg.isGroupDigitalAvatar(),
                isGroupChat, shouldDisableMemory, finalEnableMemory);
        if (msg.isGroupDigitalAvatar()) {
            metadata.put("group_digital_avatar", true);
        }
        if (!metadata.isEmpty()) {
            d.put("metadata", metadata);
        }

        // V2: propagate agent_ref / app_id to the E2A wire protocol.
        if (msg.getAgentRef() != null) {
            d.put("agent_ref", msg.getAgentRef());
        }
        if (msg.getAppId() != null) {
            d.put("app_id", msg.getAppId());
        }

        return E2AEnvelope.fromDict(d);
    }

    /**
     * Convert a {@link Message} to an {@link E2AEnvelope}; on failure or invalid shape, build a fallback envelope.
     *
     * @param msg source message
     * @return normalized or fallback envelope
     * @since 0.2.0
     */
    public static E2AEnvelope messageToE2aOrFallback(Message msg) {
        try {
            E2AEnvelope env = messageToE2a(msg);
            if (env.getRequestId() == null || env.getRequestId().strip().isEmpty()) {
                throw new IllegalArgumentException("empty request_id");
            }
            // Python: `if env.params is not None and not isinstance(env.params, dict): raise`.
            // Java's type system (Map<String,Object>) enforces the dict constraint at compile time,
            // so this check is a no-op here — null params is allowed and falls through to the log.
            LOG.info("[E2A][norm] request_id={} channel={} method={} is_stream={} params_keys={}",
                    env.getRequestId(), env.getChannel(), env.getMethod(), env.isStream(),
                    (env.getParams() == null ? java.util.List.of()
                            : env.getParams().keySet().stream().limit(32).toList()));
            return env;
        } catch (Exception e) {
            Map<String, Object> legacy = messageToLegacyAgentDict(msg);
            LOG.warn("[E2A][fallback] normalize failed request_id={} err={}", msg.getId(), e.getMessage());
            return buildFallbackE2A(legacy);
        }
    }

    /**
     * Build an {@link E2AEnvelope} from AgentRequest-shaped fields (heartbeat / cron / app-management requests).
     *
     * @param requestId request id
     * @param channelId channel id
     * @param sessionId session id (nullable)
     * @param reqMethod req method (enum or wire string, nullable)
     * @param params params (nullable)
     * @param isStream streaming flag
     * @param timestamp epoch-seconds timestamp
     * @param metadata metadata (nullable)
     * @return the envelope
     * @since 0.2.0
     */
    public static E2AEnvelope e2aFromAgentFields(String requestId, String channelId, String sessionId,
            Object reqMethod, Map<String, Object> params, boolean isStream, double timestamp,
            Map<String, Object> metadata) {
        return e2aFromAgentFields(requestId, channelId, sessionId, reqMethod, params, isStream, timestamp,
                metadata, null);
    }

    /**
     * Build an {@link E2AEnvelope} from AgentRequest-shaped fields (heartbeat / cron / app-management requests).
     *
     * @param requestId request id
     * @param channelId channel id
     * @param sessionId session id (nullable)
     * @param reqMethod req method (enum or wire string, nullable)
     * @param params params (nullable)
     * @param isStream streaming flag
     * @param timestamp epoch-seconds timestamp
     * @param metadata metadata (nullable)
     * @param userId user id (nullable, V2 envelope.user_id passthrough)
     * @return the envelope
     * @since 0.2.5
     */
    public static E2AEnvelope e2aFromAgentFields(String requestId, String channelId, String sessionId,
            Object reqMethod, Map<String, Object> params, boolean isStream, double timestamp,
            Map<String, Object> metadata, String userId) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("request_id", requestId);
        d.put("channel_id", channelId == null ? "" : channelId);
        d.put("session_id", sessionId);
        d.put("user_id", userId);
        d.put("params", params != null ? new LinkedHashMap<>(params) : new LinkedHashMap<>());
        d.put("is_stream", isStream);
        d.put("timestamp", timestamp);
        if (reqMethod != null) {
            if (reqMethod instanceof ReqMethod rm) {
                d.put("method", rm.value());
            } else {
                d.put("method", String.valueOf(reqMethod));
            }
        }
        if (metadata != null && !metadata.isEmpty()) {
            d.put("metadata", new LinkedHashMap<>(metadata));
        }
        return E2AEnvelope.fromDict(d);
    }

    /**
     * Channel-context for a channel reply: drops the internal {@code _jiuwenswarm} key, keeps trace and business
     * metadata.
     *
     * @param env the source envelope
     * @return the trimmed context, or {@code null} when empty
     * @since 0.2.0
     */
    public static Map<String, Object> channelContextForChannelReply(E2AEnvelope env) {
        Map<String, Object> ctx = new LinkedHashMap<>(env.getChannelContext() != null ? env.getChannelContext()
                : Map.of());
        ctx.remove(E2A_INTERNAL_CONTEXT_KEY);
        return ctx.isEmpty() ? null : ctx;
    }

    /**
     * Normalize an {@link AgentResponse} to an {@link E2AResponse}. Non-streaming complete responses are always
     * {@code is_final=true}, {@code sequence=0}.
     *
     * @param resp agent response
     * @param responseId response id
     * @param sequence sequence number
     * @param timestamp optional timestamp (null → now)
     * @return the E2A response
     * @since 0.2.0
     */
    public static E2AResponse e2aResponseFromAgentResponse(AgentResponse resp, String responseId, int sequence,
            String timestamp) {
        String ts = timestamp != null ? timestamp : E2AModels.utcNowIso();
        E2AProvenance prov = new E2AProvenance();
        prov.setSourceProtocol(E2AConstants.E2A_SOURCE_PROTOCOL_E2A);
        prov.setConverter("jiuwenswarm.common.e2a.gateway_normalize:e2a_response_from_agent_response");
        prov.setConvertedAt(ts);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", "legacy_agent_response");
        details.put("ok", resp.isOk());
        prov.setDetails(details);
        Map<String, Object> meta = resp.getMetadata() != null ? new LinkedHashMap<>(resp.getMetadata())
                : new LinkedHashMap<>();

        E2AResponse r = new E2AResponse();
        r.setProtocolVersion(E2AEnvelope.E2A_PROTOCOL_VERSION);
        r.setResponseId(responseId);
        r.setRequestId(resp.getRequestId());
        r.setSequence(sequence);
        r.setFinalResponse(true);
        r.setTimestamp(ts);
        r.setProvenance(prov);
        r.setMetadata(meta);
        r.setIdentityOrigin(IdentityOrigin.AGENT);
        r.setStream(false);
        r.setChannel(resp.getChannelId() == null || resp.getChannelId().isEmpty() ? null : resp.getChannelId());
        r.setAgentRef(resp.getAgentRef());

        if (resp.isOk()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("result", resp.getPayload() != null ? new LinkedHashMap<>(resp.getPayload())
                    : new LinkedHashMap<>());
            r.setBody(body);
            r.setStatus(E2AConstants.E2A_RESPONSE_STATUS_SUCCEEDED);
            r.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_E2A_COMPLETE);
        } else {
            Map<String, Object> pl = resp.getPayload() != null ? new LinkedHashMap<>(resp.getPayload())
                    : new LinkedHashMap<>();
            Object err = pl.getOrDefault("error", pl.getOrDefault("message", "Agent error"));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("code", "E2A.AGENT_ERROR");
            body.put("message", String.valueOf(err));
            body.put("details", pl);
            r.setBody(body);
            r.setStatus(E2AConstants.E2A_RESPONSE_STATUS_FAILED);
            r.setResponseKind(E2AConstants.E2A_RESPONSE_KIND_E2A_ERROR);
        }
        return r;
    }

    /**
     * Normalize an {@link AgentResponseChunk} to an {@link E2AResponse}.
     *
     * <p>Terminal frames (e.g. {@code payload == {"is_complete": true}}) → {@code e2a.complete};
     * {@code chat.error} → {@code e2a.error}; {@code chat.delta} maps {@code body.delta_kind}
     * ({@code llm_reasoning} → {@code reasoning}).
     *
     * @param chunk agent chunk
     * @param responseId response id
     * @param sequence sequence number
     * @param isStream streaming flag
     * @param timestamp optional timestamp (null → now)
     * @return the E2A response
     * @since 0.2.0
     */
    public static E2AResponse e2aResponseFromAgentChunk(AgentResponseChunk chunk, String responseId, int sequence,
            boolean isStream, String timestamp) {
        String ts = timestamp != null ? timestamp : E2AModels.utcNowIso();
        E2AProvenance prov = new E2AProvenance();
        prov.setSourceProtocol(E2AConstants.E2A_SOURCE_PROTOCOL_E2A);
        prov.setConverter("jiuwenswarm.common.e2a.gateway_normalize:e2a_response_from_agent_chunk");
        prov.setConvertedAt(ts);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", "legacy_agent_response_chunk");
        details.put("is_complete", chunk.isComplete());
        prov.setDetails(details);

        Map<String, Object> pl = chunk.getPayload() != null ? new LinkedHashMap<>(chunk.getPayload())
                : new LinkedHashMap<>();

        // V2: extract agent_ref / metadata from chunk for response routing.
        Object chunkAgentRef = chunk.getAgentRef();
        Map<String, Object> chunkMetadata = chunk.getMetadata() != null ? new LinkedHashMap<>(chunk.getMetadata())
                : new LinkedHashMap<>();

        String channelId = chunk.getChannelId() == null || chunk.getChannelId().isEmpty() ? null
                : chunk.getChannelId();

        if (chunk.isComplete() && mapEquals(pl, Map.of("is_complete", true))) {
            return buildResponse(responseId, chunk.getRequestId(), sequence, ts, prov,
                    E2AConstants.E2A_RESPONSE_STATUS_SUCCEEDED, E2AConstants.E2A_RESPONSE_KIND_E2A_COMPLETE,
                    Map.of("result", Map.of()), channelId, true, isStream, chunkAgentRef, chunkMetadata);
        }
        if (chunk.isComplete() && "chat.error".equals(pl.get("event_type"))) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("code", "chat.error");
            body.put("message", String.valueOf(pl.getOrDefault("error", "")));
            body.put("details", pl);
            return buildResponse(responseId, chunk.getRequestId(), sequence, ts, prov,
                    E2AConstants.E2A_RESPONSE_STATUS_FAILED, E2AConstants.E2A_RESPONSE_KIND_E2A_ERROR,
                    body, channelId, true, isStream, chunkAgentRef, chunkMetadata);
        }
        if (chunk.isComplete()) {
            return buildResponse(responseId, chunk.getRequestId(), sequence, ts, prov,
                    E2AConstants.E2A_RESPONSE_STATUS_SUCCEEDED, E2AConstants.E2A_RESPONSE_KIND_E2A_COMPLETE,
                    Map.of("result", pl), channelId, true, isStream, chunkAgentRef, chunkMetadata);
        }

        Object eventType = pl.get("event_type");
        Map<String, Object> bodyChunk;
        if ("chat.delta".equals(eventType)) {
            Object sct = pl.get("source_chunk_type");
            String deltaKind = "llm_reasoning".equals(sct) ? "reasoning" : "text";
            bodyChunk = new LinkedHashMap<>();
            bodyChunk.put("delta_kind", deltaKind);
            bodyChunk.put("delta", pl.getOrDefault("content", ""));
            bodyChunk.put("event_type", eventType);
            bodyChunk.put("source_chunk_type", sct);
            // Preserve round identity and team-member attribution fields for frontend display.
            for (String key : new String[]{"rid", "role", "member_name",
                    "session_id", "request_id", "seq", "stream_id"}) {
                Object val = pl.get(key);
                if (val != null) {
                    bodyChunk.put(key, val);
                }
            }
        } else {
            bodyChunk = new LinkedHashMap<>();
            bodyChunk.put("delta_kind", "custom");
            bodyChunk.put("delta", pl);
            bodyChunk.put("event_type", eventType);
        }
        return buildResponse(responseId, chunk.getRequestId(), sequence, ts, prov,
                E2AConstants.E2A_RESPONSE_STATUS_IN_PROGRESS, E2AConstants.E2A_RESPONSE_KIND_E2A_CHUNK,
                bodyChunk, channelId, false, isStream, chunkAgentRef, chunkMetadata);
    }

    /**
     * Convert an {@link E2AResponse} to a non-streaming {@link AgentResponse}.
     *
     * <p>Only handles gateway-unary kinds {@code e2a.complete} / {@code e2a.error}; others throw.
     *
     * @param e2a E2A response
     * @return the agent response
     * @throws IllegalArgumentException on unsupported kind/status
     * @since 0.2.0
     */
    public static AgentResponse e2aResponseToAgentResponse(E2AResponse e2a) {
        String rid = e2a.getRequestId() == null ? "" : e2a.getRequestId();
        String ch = e2a.getChannel() == null ? "" : e2a.getChannel();
        Map<String, Object> meta = e2a.getMetadata() != null && !e2a.getMetadata().isEmpty()
                ? new LinkedHashMap<>(e2a.getMetadata()) : null;
        Object agentRef = e2a.getAgentRef();
        String kind = e2a.getResponseKind();
        Map<String, Object> body = e2a.getBody() != null ? new LinkedHashMap<>(e2a.getBody()) : new LinkedHashMap<>();

        if (E2AConstants.E2A_RESPONSE_KIND_E2A_COMPLETE.equals(kind)
                && E2AConstants.E2A_RESPONSE_STATUS_SUCCEEDED.equals(e2a.getStatus())) {
            Object res = body.get("result");
            Map<String, Object> pl = res instanceof Map<?, ?> m ? new LinkedHashMap<>(mapToObjMap(m))
                    : new LinkedHashMap<>();
            AgentResponse r = new AgentResponse(rid, ch);
            r.setOk(true);
            r.setPayload(pl);
            r.setMetadata(meta);
            r.setAgentRef(agentRef);
            return r;
        }
        if (E2AConstants.E2A_RESPONSE_KIND_E2A_ERROR.equals(kind)
                || E2AConstants.E2A_RESPONSE_STATUS_FAILED.equals(e2a.getStatus())) {
            Object details = body.get("details");
            Map<String, Object> pl;
            if (details instanceof Map<?, ?> d) {
                pl = new LinkedHashMap<>(mapToObjMap(d));
            } else {
                pl = new LinkedHashMap<>();
                pl.put("error", body.getOrDefault("message", "Agent error"));
                pl.put("code", body.get("code"));
            }
            AgentResponse r = new AgentResponse(rid, ch);
            r.setOk(false);
            r.setPayload(pl);
            r.setMetadata(meta);
            r.setAgentRef(agentRef);
            return r;
        }
        throw new IllegalArgumentException(
                "e2a_response_to_agent_response: unsupported response_kind=" + kind + " status=" + e2a.getStatus()
                        + ". Streaming frames (e2a.chunk / in_progress) must use parse_agent_server_wire_chunk"
                        + " / send_request_stream. If unexpected, check outbound envelope is_stream and duplicate"
                        + " in-flight request_id on the WebSocket client.");
    }

    /**
     * Convert an {@link E2AResponse} to an {@link AgentResponseChunk}.
     *
     * <p>Covers streaming {@code e2a.chunk}, terminal {@code e2a.complete}/{@code e2a.error}
     * (incl. {@code chat.error} shaped {@code details}).
     *
     * @param e2a E2A response
     * @return the agent chunk
     * @throws IllegalArgumentException on unsupported kind/is_final
     * @since 0.2.0
     */
    public static AgentResponseChunk e2aResponseToAgentChunk(E2AResponse e2a) {
        String rid = e2a.getRequestId() == null ? "" : e2a.getRequestId();
        String ch = e2a.getChannel() == null ? "" : e2a.getChannel();
        Map<String, Object> body = e2a.getBody() != null ? new LinkedHashMap<>(e2a.getBody()) : new LinkedHashMap<>();
        String kind = e2a.getResponseKind();

        // V2: extract agent_ref / metadata from E2A response.
        Object agentRef = e2a.getAgentRef();
        Map<String, Object> meta = e2a.getMetadata() != null && !e2a.getMetadata().isEmpty()
                ? new LinkedHashMap<>(e2a.getMetadata()) : null;

        if (E2AConstants.E2A_RESPONSE_KIND_E2A_COMPLETE.equals(kind) && e2a.isFinalResponse()) {
            Object res = body.get("result");
            if (emptyCompleteMarker(body, res)) {
                AgentResponseChunk c = new AgentResponseChunk(rid, ch);
                c.setPayload(Map.of("is_complete", true));
                c.setComplete(true);
                c.setAgentRef(agentRef);
                c.setMetadata(meta != null ? meta : new LinkedHashMap<>());
                return c;
            }
            Map<String, Object> pl = res instanceof Map<?, ?> m ? new LinkedHashMap<>(mapToObjMap(m))
                    : new LinkedHashMap<>();
            AgentResponseChunk c = new AgentResponseChunk(rid, ch);
            c.setPayload(pl);
            c.setComplete(true);
            c.setAgentRef(agentRef);
            c.setMetadata(meta != null ? meta : new LinkedHashMap<>());
            return c;
        }
        if (E2AConstants.E2A_RESPONSE_KIND_E2A_ERROR.equals(kind) && e2a.isFinalResponse()) {
            Object det = body.get("details");
            Map<String, Object> pl = det instanceof Map<?, ?> d ? new LinkedHashMap<>(mapToObjMap(d))
                    : new LinkedHashMap<>(body);
            AgentResponseChunk c = new AgentResponseChunk(rid, ch);
            c.setPayload(pl);
            c.setComplete(true);
            c.setAgentRef(agentRef);
            c.setMetadata(meta != null ? meta : new LinkedHashMap<>());
            return c;
        }
        if (E2AConstants.E2A_RESPONSE_KIND_E2A_CHUNK.equals(kind) && !e2a.isFinalResponse()) {
            Object dk = body.get("delta_kind");
            Object et = body.get("event_type");
            Object delta = body.get("delta");
            Object sctIn = body.get("source_chunk_type");

            if ("chat.delta".equals(et) || "text".equals(dk) || "reasoning".equals(dk)) {
                Object sct = "reasoning".equals(dk) ? "llm_reasoning" : sctIn;
                Map<String, Object> pl = new LinkedHashMap<>();
                pl.put("event_type", "chat.delta");
                pl.put("content", delta != null ? delta : "");
                if (sct != null) {
                    pl.put("source_chunk_type", sct);
                }
                // Preserve round identity and team-member attribution fields for frontend display.
                for (String key : new String[]{"rid", "role", "member_name",
                        "session_id", "request_id", "seq", "stream_id"}) {
                    Object val = body.get(key);
                    if (val != null) {
                        pl.put(key, val);
                    }
                }
                AgentResponseChunk c = new AgentResponseChunk(rid, ch);
                c.setPayload(pl);
                c.setComplete(false);
                c.setAgentRef(agentRef);
                c.setMetadata(meta != null ? meta : new LinkedHashMap<>());
                return c;
            }
            Map<String, Object> pl2;
            if (delta instanceof Map<?, ?> dm) {
                // Python: pl2 = dict(delta) — no event_type/content injection in this branch.
                pl2 = new LinkedHashMap<>(mapToObjMap(dm));
            } else {
                pl2 = new LinkedHashMap<>();
                if (et != null) {
                    pl2.put("event_type", et);
                }
                if (delta != null) {
                    pl2.put("content", delta);
                }
            }
            // Final guard mirroring Python: `if et is not None and "event_type" not in pl2`.
            if (et != null && !pl2.containsKey("event_type")) {
                pl2.put("event_type", et);
            }
            AgentResponseChunk c = new AgentResponseChunk(rid, ch);
            c.setPayload(pl2);
            c.setComplete(false);
            c.setAgentRef(agentRef);
            c.setMetadata(meta != null ? meta : new LinkedHashMap<>());
            return c;
        }
        if (E2AConstants.E2A_RESPONSE_KIND_CRON.equals(kind)) {
            Map<String, Object> bodyPayload = new LinkedHashMap<>();
            bodyPayload.put("event_type", "cron.response");
            bodyPayload.put("action", body.get("action"));
            bodyPayload.put("status", body.get("status"));
            bodyPayload.put("data", body.get("data"));
            bodyPayload.put("message", body.get("message"));
            AgentResponseChunk c = new AgentResponseChunk(rid, ch);
            c.setPayload(bodyPayload);
            c.setComplete(true);
            c.setAgentRef(agentRef);
            c.setMetadata(meta != null ? meta : new LinkedHashMap<>());
            return c;
        }
        if (E2AConstants.E2A_RESPONSE_KIND_ACP_OUTPUT_REQUEST.equals(kind)) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event_type", "acp.output_request");
            payload.put("jsonrpc", new LinkedHashMap<>(body));
            AgentResponseChunk c = new AgentResponseChunk(rid, ch);
            c.setPayload(payload);
            c.setComplete(false);
            c.setAgentRef(agentRef);
            c.setMetadata(meta != null ? meta : new LinkedHashMap<>());
            return c;
        }
        if (E2AConstants.E2A_RESPONSE_KIND_PLAN_APPROVAL_REQUIRED.equals(kind)) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event_type", "plan.approval_required");
            payload.put("plan_content", body.getOrDefault("plan_content", ""));
            payload.put("plan_slug", body.getOrDefault("plan_slug", ""));
            payload.put("plan_path", body.getOrDefault("plan_path", ""));
            payload.put("session_id", e2a.getSessionId() == null ? "" : e2a.getSessionId());
            AgentResponseChunk c = new AgentResponseChunk(rid, ch);
            c.setPayload(payload);
            c.setComplete(true);
            c.setAgentRef(agentRef);
            c.setMetadata(meta != null ? meta : new LinkedHashMap<>());
            return c;
        }
        throw new IllegalArgumentException(
                "e2a_response_to_agent_chunk: unsupported response_kind=" + kind + " is_final=" + e2a.isFinalResponse());
    }

    // ==================== private helpers ====================

    private static E2AResponse buildResponse(String responseId, String requestId, int sequence, String ts,
            E2AProvenance prov, String status, String kind, Map<String, Object> body, String channel,
            boolean isFinal, boolean isStream, Object agentRef, Map<String, Object> metadata) {
        E2AResponse r = new E2AResponse();
        r.setProtocolVersion(E2AEnvelope.E2A_PROTOCOL_VERSION);
        r.setResponseId(responseId);
        r.setRequestId(requestId);
        r.setSequence(sequence);
        r.setFinalResponse(isFinal);
        r.setStatus(status);
        r.setResponseKind(kind);
        r.setTimestamp(ts);
        r.setProvenance(prov);
        r.setBody(new LinkedHashMap<>(body));
        r.setChannel(channel);
        r.setIdentityOrigin(IdentityOrigin.AGENT);
        r.setStream(isStream);
        r.setAgentRef(agentRef);
        r.setMetadata(metadata != null ? new LinkedHashMap<>(metadata) : new LinkedHashMap<>());
        return r;
    }

    private static boolean emptyCompleteMarker(Map<String, Object> body, Object result) {
        if (mapEquals(body, Map.of("result", Map.of()))) {
            return true;
        }
        if (!(result instanceof Map<?, ?> r) || !r.isEmpty()) {
            return false;
        }
        Set<String> keys = new java.util.HashSet<>();
        for (Object k : body.keySet()) {
            keys.add(String.valueOf(k));
        }
        return keys.equals(Set.of("result"));
    }

    private static Map<String, Object> legacyPayloadWithinLimit(Map<String, Object> legacy) {
        String raw;
        try {
            raw = Json.stringify(legacy);
        } catch (Exception e) {
            Map<String, Object> slim = new LinkedHashMap<>();
            slim.put("request_id", String.valueOf(legacy.getOrDefault("request_id", "")));
            slim.put("channel_id", String.valueOf(legacy.getOrDefault("channel_id", "")));
            slim.put("session_id", legacy.get("session_id"));
            slim.put("req_method", null);
            slim.put("params", Map.of("_e2a_fallback_error", "legacy not json-serializable"));
            slim.put("is_stream", false);
            slim.put("timestamp", 0.0);
            return slim;
        }
        if (raw.getBytes(StandardCharsets.UTF_8).length <= MAX_LEGACY_AGENT_REQUEST_JSON_BYTES) {
            return legacy;
        }
        LOG.error("[E2A][fallback] legacy_agent_request exceeds {} bytes, stripping params",
                MAX_LEGACY_AGENT_REQUEST_JSON_BYTES);
        Map<String, Object> slim = new LinkedHashMap<>(legacy);
        slim.put("params", Map.of("_e2a_fallback_error", "legacy payload too large"));
        return slim;
    }

    private static boolean boolOr(Object value, boolean fallback) {
        // Mirror Python bool() truthiness so string "yes"/"1"/"false" and numbers/collections
        // behave like the Python source. A null (key absent after Jackson parse) falls back.
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0;
        }
        if (value instanceof CharSequence cs) {
            return cs.length() > 0;
        }
        if (value instanceof Collection<?> c) {
            return !c.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }

    private static boolean mapEquals(Map<String, Object> a, Map<String, Object> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (Map.Entry<String, Object> e : a.entrySet()) {
            if (!b.containsKey(e.getKey())) {
                return false;
            }
            Object bv = b.get(e.getKey());
            if (e.getValue() == null ? bv != null : !e.getValue().equals(bv)) {
                return false;
            }
        }
        return true;
    }

    private static Map<String, Object> mapToObjMap(Map<?, ?> m) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            result.put(String.valueOf(e.getKey()), e.getValue());
        }
        return result;
    }

    private static String metadataMethod(Message msg) {
        Object value = msg.getMetadata() == null ? null : msg.getMetadata().get("method");
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        return String.valueOf(value);
    }
}
