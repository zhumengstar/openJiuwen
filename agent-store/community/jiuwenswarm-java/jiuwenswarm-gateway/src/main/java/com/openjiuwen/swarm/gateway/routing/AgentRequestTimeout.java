/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.routing;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Timeout policy for Gateway → AgentServer unary requests.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.gateway.routing.agent_request_timeout} module. For TUI
 * channel unary requests the gateway caps the wait at 25s (default) or 55s (extended) so a stuck
 * AgentServer does not leave the terminal hanging; streams and other channels use the AgentClient's
 * own default. Client-supplied {@code timeout_ms} is respected but never exceeds the 55s cap.
 *
 * @since 0.2.5
 */
public final class AgentRequestTimeout {

    private static final Logger LOG = LoggerFactory.getLogger(AgentRequestTimeout.class);

    private AgentRequestTimeout() {
    }

    public static final String AGENT_SERVER_TIMEOUT_CODE = "AGENT_SERVER_TIMEOUT";
    public static final String AGENT_SERVER_TIMEOUT_ERROR = "AgentServer request timed out";

    private static final String TUI_CHANNEL_ID = "tui";
    private static final double TUI_DEFAULT_UNARY_TIMEOUT_SECONDS = 25.0;
    private static final double TUI_MAX_UNARY_TIMEOUT_SECONDS = 55.0;
    private static final double TUI_CLIENT_TIMEOUT_GRACE_SECONDS = 5.0;

    private static final Set<String> TUI_EXTENDED_UNARY_METHOD_PREFIXES = Set.of(
            "permissions.tools.",
            "permissions.rules.");

    // Snapshot RPCs that may wait behind a busy TUI outbound writer. Prefer the 55s window when
    // the client does not pass timeout_ms, so Gateway does not cut them at the default 25s.
    private static final Set<String> TUI_EXTENDED_UNARY_METHODS = Set.of(
            "command.workflows");

    // Methods exempt from the TUI unary cap — long-lived by design (human turn, cold start).
    private static final Set<String> TUI_UNARY_TIMEOUT_EXEMPT_METHODS = Set.of(
            "chat.swarmflow_reply",
            "schedule.run",
            "schedule.check_config");

    /**
     * Raised when Gateway stops waiting for a slow AgentServer unary request.
     *
     * <p>Extends {@link RuntimeException} (not {@link TimeoutException}) so it can be thrown
     * from inside {@code CompletableFuture} callbacks without a checked-exception declaration,
     * mirroring Python's {@code TimeoutError} being unchecked.
     */
    public static class AgentRequestTimeoutException extends RuntimeException {

        private final String code;

        public AgentRequestTimeoutException() {
            super(AGENT_SERVER_TIMEOUT_ERROR);
            this.code = AGENT_SERVER_TIMEOUT_CODE;
        }

        public String getCode() {
            return code;
        }
    }

    /**
     * Parse client-provided timeout metadata without accepting invalid values.
     *
     * @param value raw value
     * @return timeout in ms, or {@code null} if invalid
     * @since 0.2.5
     */
    public static Integer coerceClientTimeoutMs(Object value) {
        if (value instanceof Boolean) {
            return null;
        }
        if (value instanceof Integer i) {
            return i > 0 ? i : null;
        }
        if (value instanceof Long l) {
            int v = l.intValue();
            return v > 0 ? v : null;
        }
        if (value instanceof Double d && d == Math.rint(d)) {
            int v = d.intValue();
            return v > 0 ? v : null;
        }
        if (value instanceof String s && s.strip().matches("\\d+")) {
            int v = Integer.parseInt(s.strip());
            return v > 0 ? v : null;
        }
        return null;
    }

    /**
     * Return a Gateway-side wait limit (seconds), or {@code null} to keep AgentClient's default.
     *
     * @param channelId         channel id
     * @param method            method name
     * @param isStream          whether the request is a stream
     * @param clientTimeoutMs   client-provided timeout metadata (nullable)
     * @return timeout in seconds, or {@code null}
     * @since 0.2.5
     */
    public static Double resolveAgentRequestTimeoutSeconds(
            String channelId, String method, boolean isStream, Object clientTimeoutMs) {
        if (isStream || !TUI_CHANNEL_ID.equals(channelId)) {
            return null;
        }

        String methodValue = method != null ? method : "";

        // Exempt long-lived methods from the TUI unary cap.
        if (TUI_UNARY_TIMEOUT_EXEMPT_METHODS.contains(methodValue)) {
            return null;
        }

        Integer parsed = coerceClientTimeoutMs(clientTimeoutMs);
        if (parsed != null) {
            double clientTimeoutSeconds = parsed / 1000.0;
            double grace = TUI_EXTENDED_UNARY_METHODS.contains(methodValue)
                    ? 2.0
                    : TUI_CLIENT_TIMEOUT_GRACE_SECONDS;
            double timeoutSeconds = Math.max(1.0, clientTimeoutSeconds - grace);
            return Math.min(timeoutSeconds, TUI_MAX_UNARY_TIMEOUT_SECONDS);
        }

        if (TUI_EXTENDED_UNARY_METHODS.contains(methodValue)
                || TUI_EXTENDED_UNARY_METHOD_PREFIXES.stream().anyMatch(methodValue::startsWith)) {
            return TUI_MAX_UNARY_TIMEOUT_SECONDS;
        }

        return TUI_DEFAULT_UNARY_TIMEOUT_SECONDS;
    }

    /**
     * Extract the timeout from an E2A envelope-like object.
     *
     * <p>The envelope is expected to expose {@code getChannel()}, {@code getMethod()},
     * {@code isStream()}, {@code getChannelContext()} (map), and {@code getMetadata()} (map).
     *
     * @param env envelope (duck-typed via reflection)
     * @return timeout in seconds, or {@code null}
     * @since 0.2.5
     */
    public static Double requestTimeoutFromEnvelope(Object env) {
        if (env == null) {
            return null;
        }
        String channel = reflectiveGet(env, "channel", String.class);
        String method = reflectiveGet(env, "method", String.class);
        Boolean isStream = reflectiveGet(env, "is_stream", Boolean.class);
        if (isStream == null) {
            isStream = reflectiveGet(env, "isStream", Boolean.class);
        }

        Map<String, Object> channelContext = reflectiveGet(env, "channelContext", Map.class);
        if (channelContext == null) {
            channelContext = reflectiveGet(env, "channel_context", Map.class);
        }
        if (channelContext == null) {
            channelContext = Map.of();
        }
        Map<String, Object> metadata = reflectiveGet(env, "metadata", Map.class);
        if (metadata == null) {
            metadata = Map.of();
        }

        Object clientTimeoutMs = channelContext.getOrDefault(
                "client_timeout_ms", metadata.get("client_timeout_ms"));
        return resolveAgentRequestTimeoutSeconds(
                channel, method, isStream != null && isStream, clientTimeoutMs);
    }

    @SuppressWarnings("unchecked")
    private static <T> T reflectiveGet(Object obj, String fieldName, Class<T> expected) {
        try {
            // Try getter first
            String getterName = "get" + Character.toUpperCase(fieldName.charAt(0))
                    + (fieldName.length() > 1 ? fieldName.substring(1) : "");
            try {
                Object v = obj.getClass().getMethod(getterName).invoke(obj);
                return expected.isInstance(v) ? (T) v : null;
            } catch (NoSuchMethodException e) {
                // fall through to field access
            }
            try {
                var field = obj.getClass().getDeclaredField(fieldName);
                field.setAccessible(true);
                Object v = field.get(obj);
                return expected.isInstance(v) ? (T) v : null;
            } catch (NoSuchFieldException e) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Send an agent request with the resolved timeout, raising {@link AgentRequestTimeoutException} on expiry.
     *
     * @param agentClient    agent client (must expose {@code sendRequest(env)})
     * @param env            request envelope
     * @param label          label for logging
     * @param timeoutSeconds explicit timeout override (nullable → resolve from envelope)
     * @return a future that completes with the response
     * @since 0.2.5
     */
    @SuppressWarnings("unchecked")
    public static CompletableFuture<Object> sendAgentRequestWithTimeout(
            Object agentClient, Object env, String label, Double timeoutSeconds) {
        Double timeout = timeoutSeconds != null
                ? timeoutSeconds
                : requestTimeoutFromEnvelope(env);
        if (timeout == null) {
            try {
                return (CompletableFuture<Object>) agentClient.getClass()
                        .getMethod("sendRequest", Object.class)
                        .invoke(agentClient, env);
            } catch (Exception e) {
                return CompletableFuture.failedFuture(e);
            }
        }
        long timeoutMs = (long) (timeout * 1000);
        CompletableFuture<Object> inner;
        try {
            inner = (CompletableFuture<Object>) agentClient.getClass()
                    .getMethod("sendRequest", Object.class)
                    .invoke(agentClient, env);
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
        return inner.orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .exceptionally(t -> {
                    if (t instanceof java.util.concurrent.TimeoutException
                            || (t.getCause() instanceof java.util.concurrent.TimeoutException)) {
                        String reqId = reflectiveGet(env, "requestId", String.class);
                        if (reqId == null) {
                            reqId = reflectiveGet(env, "request_id", String.class);
                        }
                        String method = reflectiveGet(env, "method", String.class);
                        String channel = reflectiveGet(env, "channel", String.class);
                        LOG.warn("[{}] AgentServer unary request timed out: request_id={} method={} "
                                        + "channel={} timeout={}s",
                                label, reqId, method, channel, timeout);
                        throw new AgentRequestTimeoutException();
                    }
                    if (t instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new RuntimeException(t);
                });
    }
}
