/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.controller.handoff.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for the A2A gateway routing mode.
 *
 * <p>Bound to {@code openjiuwen.service.a2a-gateway.*}. When
 * {@link #isEnabled} is {@code true}, the handoff adapter injects
 * {@code A2AGatewayRemoteAgentCaller} / {@code A2AGatewayCardResolver} as the
 * active {@code RemoteAgentCaller} / {@code RemoteAgentCardResolver} beans,
 * overriding the runtime core module's {@code Default*} implementations —
 * outbound handoff calls route through {@code baseUrl + json-rpc-path}
 * ({@code POST http://{gateway-host}:8080/a2a/{agentName}}) instead of the
 * per-agent direct URLs registered via
 * {@code openjiuwen.service.a2a.remote-agents}.
 *
 * <p>{@link #callTimeoutSeconds} bounds the wait for each outbound gateway
 * call. It must not exceed the per-hop budget remaining from the original
 * chain deadline; deployments lower it as needed.
 *
 * <p>{@link #token} is the service-level credential sent as the {@code token}
 * header on every gateway request (required). Per-request {@code userid}
 * header (lowercase — the gateway is case-sensitive) is
 * resolved at call time from the ingress-captured upstream headers map
 * ({@code RemoteCall#metadata()} under key {@code headers}, names
 * lowercased by the query ingress) via {@link #useridSourceHeader} —
 * strictly no fallback to {@code ServeRequest#getUserId()}. Outbound calls
 * always use A2A streaming (SSE); the gateway is required to support
 * streaming responses.
 *
 * @since 0.1.0
 */
@ConfigurationProperties(prefix = "openjiuwen.service.a2a-gateway")
public class A2AGatewayProperties {
    /**
     * Default JSON-RPC path template matching the gateway's
     * {@code {a2a-gateway}/a2a/{agentName}} URL convention.
     */
    public static final String DEFAULT_JSONRPC_PATH = "/a2a/{agentCard}";

    /**
     * Default source field name for the outbound {@code userid} header: the
     * ingress-captured upstream headers map stores header names lowercased.
     */
    public static final String DEFAULT_USERID_SOURCE_HEADER = "userid";

    private boolean enabled = false;
    private String baseUrl;
    private String jsonRpcPath = DEFAULT_JSONRPC_PATH;
    private long callTimeoutSeconds = 300L;

    /**
     * Service-level authentication token forwarded as the {@code token}
     * header. Required when {@link #isEnabled} is {@code true}; the caller
     * refuses to send requests without it.
     */
    private String token;

    /**
     * Source field name in the ingress-captured upstream headers map
     * ({@code RemoteCall#metadata()} under key {@code headers}) from which
     * the outbound {@code userid} header value is resolved. Lookup is
     * case-insensitive; default {@code userid}. No fallback to
     * {@code ServeRequest#getUserId()} — blank means no {@code userid}
     * header is sent.
     */
    private String useridSourceHeader = DEFAULT_USERID_SOURCE_HEADER;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getJsonRpcPath() {
        return jsonRpcPath;
    }

    public void setJsonRpcPath(String jsonRpcPath) {
        this.jsonRpcPath = jsonRpcPath;
    }

    public long getCallTimeoutSeconds() {
        return callTimeoutSeconds;
    }

    public void setCallTimeoutSeconds(long callTimeoutSeconds) {
        this.callTimeoutSeconds = callTimeoutSeconds;
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }

    public String getUseridSourceHeader() {
        return useridSourceHeader;
    }

    public void setUseridSourceHeader(String useridSourceHeader) {
        this.useridSourceHeader = useridSourceHeader;
    }
}
