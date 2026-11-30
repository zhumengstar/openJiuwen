/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.common.schema.agent.AgentRequest;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Converts a normalized {@link E2AEnvelope} back into the legacy {@link AgentRequest} (phase-1 compatibility).
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.agent_compat}. Raises when called on a fallback envelope.
 *
 * @since 0.2.0
 */
public final class AgentCompat {

    private static final Logger LOG = LoggerFactory.getLogger(AgentCompat.class);

    private AgentCompat() {
    }

    /**
     * Convert a successfully-normalized {@link E2AEnvelope} to an {@link AgentRequest}.
     *
     * <p>If the envelope carries the Gateway fallback marker, the caller must branch to the legacy path first — this
     * method throws.
     *
     * @param env the envelope
     * @return the agent request
     * @throws IllegalStateException when called on a fallback envelope
     * @throws IllegalArgumentException when the E2A method is not a known {@link ReqMethod}
     * @since 0.2.0
     */
    public static AgentRequest e2aToAgentRequest(E2AEnvelope env) {
        Map<String, Object> ctx = new LinkedHashMap<>(env.getChannelContext() != null ? env.getChannelContext()
                : Map.of());
        Object internal = ctx.remove(GatewayNormalize.E2A_INTERNAL_CONTEXT_KEY);
        if (internal instanceof Map<?, ?> im && Boolean.TRUE.equals(im.get("normalize_failed"))) {
            throw new IllegalStateException(
                    "e2a_to_agent_request called on fallback envelope; use legacy path");
        }
        Map<String, Object> metadata = ctx.isEmpty() ? null : ctx;
        String methodStr = env.getMethod();
        ReqMethod reqMethod = null;
        if (methodStr != null) {
            reqMethod = ReqMethod.fromRaw(methodStr);
            if (reqMethod == null) {
                LOG.error("[E2A][compat] unknown E2A method={} request_id={}", methodStr, env.getRequestId());
                throw new IllegalArgumentException("unknown E2A method: " + methodStr);
            }
        }
        AgentRequest req = new AgentRequest(env.getRequestId() == null ? "" : env.getRequestId());
        req.setChannelId(env.getChannel() == null ? "web" : env.getChannel());
        req.setSessionId(env.getSessionId());
        req.setChatId(env.getChatId());
        req.setReqMethod(reqMethod);
        req.setParams(new LinkedHashMap<>(env.getParams() != null ? env.getParams() : Map.of()));
        req.setStream(env.isStream());
        req.setTimestamp(e2aTimestampToFloat(env.getTimestamp()));
        req.setMetadata(metadata);
        req.setAgentRef(env.getAgentRef());
        return req;
    }

    /**
     * Parse an RFC-3339 timestamp to epoch-seconds; returns {@code 0.0} on failure.
     *
     * @param ts timestamp string (nullable)
     * @return epoch-seconds, or {@code 0.0}
     * @since 0.2.0
     */
    public static double e2aTimestampToFloat(String ts) {
        if (ts == null || ts.isEmpty()) {
            return 0.0;
        }
        try {
            String s = ts.endsWith("Z") ? ts.substring(0, ts.length() - 1) + "+00:00" : ts;
            // toEpochMilli/1000.0 preserves sub-second precision (Python's datetime.timestamp() returns a float).
            return OffsetDateTime.parse(s).toInstant().toEpochMilli() / 1000.0;
        } catch (DateTimeParseException e) {
            return 0.0;
        }
    }
}
