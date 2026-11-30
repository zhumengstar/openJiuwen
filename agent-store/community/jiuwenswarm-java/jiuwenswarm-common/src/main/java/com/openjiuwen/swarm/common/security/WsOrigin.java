/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.security;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Shared WebSocket Origin validation helpers.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.security.ws_origin}. The Python module returns tuples and
 * {@code websockets} library types ({@code Headers}/{@code Response}); the Java side abstracts the handshake behind
 * the {@link HandshakeContext} interface and returns a simple {@link ForbiddenResponse} value object, so the specific
 * WS server (spring-websocket / Java-WebSocket / Tyrus) can bind its own types.
 *
 * <p><b>Intentionally omitted:</b> Python's {@code extract_handshake_request(args)} parses legacy vs modern
 * {@code websockets} {@code process_request} argument tuples (string path + {@code Headers} dict, or a
 * {@code Request} object) to extract {@code (path, headers)}. This has no Java counterpart because the
 * {@link HandshakeContext} interface replaces the concept — concrete WS server bindings read path/headers directly
 * from their own request objects (e.g. Jetty's {@code ServerUpgradeRequest}) without a generic extractor.
 *
 * @since 0.2.0
 */
public final class WsOrigin {

    /** Env: when set to {@code "1"} the Origin check is enabled. */
    public static final String ENABLE_ORIGIN_CHECK_ENV = "JIUWENSWARM_ENABLE_ORIGIN_CHECK";

    /** Env: comma-separated allowed origin hostnames. */
    public static final String ALLOWED_ORIGIN_HOSTS_ENV = "JIUWENSWARM_WS_ALLOWED_ORIGIN_HOSTS";

    private static final byte[] FORBIDDEN_BODY = "Forbidden: Origin not allowed\n".getBytes(StandardCharsets.UTF_8);

    private WsOrigin() {
    }

    /**
     * Whether WebSocket Origin validation is enabled.
     *
     * <p>Reads {@link #ENABLE_ORIGIN_CHECK_ENV}; enabled iff the (stripped) value equals {@code "1"}.
     *
     * @param env environment accessor (kept explicit so callers control env source)
     * @return true if enabled
     * @since 0.2.0
     */
    public static boolean isOriginCheckEnabled(Map<String, String> env) {
        String raw = env == null ? null : env.get(ENABLE_ORIGIN_CHECK_ENV);
        return raw != null && raw.strip().equals("1");
    }

    /**
     * Global WebSocket Origin hostname allowlist from environment.
     *
     * @param env environment accessor
     * @return a lower-cased set of hostnames (empty if unset)
     * @since 0.2.0
     */
    public static Set<String> getAllowedOriginHosts(Map<String, String> env) {
        Set<String> result = new HashSet<>();
        if (env == null) {
            return result;
        }
        String raw = env.get(ALLOWED_ORIGIN_HOSTS_ENV);
        if (raw == null) {
            return result;
        }
        for (String item : raw.split(",")) {
            String trimmed = item.strip();
            if (!trimmed.isEmpty()) {
                result.add(trimmed.toLowerCase(Locale.ROOT));
            }
        }
        return result;
    }

    /**
     * Validate a browser {@code Origin} header against the allowlist.
     *
     * <p>Mirrors Python {@code is_allowed_browser_origin}: a {@code null} origin passes iff {@code "none"} is in the
     * allowlist; otherwise the origin's hostname (lower-cased) must be in the allowlist.
     *
     * @param origin raw Origin header value (nullable)
     * @param env environment accessor
     * @return true if allowed
     * @since 0.2.0
     */
    public static boolean isAllowedBrowserOrigin(String origin, Map<String, String> env) {
        Set<String> allowed = getAllowedOriginHosts(env);
        if (origin == null) {
            return allowed.contains("none");
        }
        try {
            URI parsed = new URI(origin);
            String host = parsed.getHost();
            // Python's urlsplit is more permissive than java.net.URI: scheme-less
            // origins like "//example.com" resolve to hostname "example.com" in
            // Python but return null host in Java. Mimic the permissive behavior.
            if (host == null) {
                host = extractHostFromSchemeLess(origin);
            }
            String hostLower = host == null ? "" : host.toLowerCase(Locale.ROOT);
            return allowed.contains(hostLower);
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /**
     * Extract a hostname from a scheme-less origin like {@code //host[:port]}
     * by prepending a dummy scheme so {@code URI} can parse it.
     */
    private static String extractHostFromSchemeLess(String origin) {
        if (!origin.startsWith("//")) {
            return null;
        }
        try {
            URI schemeLess = new URI("dummy:" + origin);
            return schemeLess.getHost();
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /**
     * Read a header value from a {@link HandshakeContext} (case-insensitive).
     *
     * @param ctx handshake context
     * @param key header key
     * @return the header value, or {@code null} if absent
     * @since 0.2.0
     */
    public static String getHeaderValue(HandshakeContext ctx, String key) {
        if (ctx == null) {
            return null;
        }
        String value = ctx.header(key);
        if (value == null) {
            value = ctx.header(key.toLowerCase(Locale.ROOT));
        }
        return value;
    }

    /**
     * Build a 403 {@link ForbiddenResponse} for a rejected Origin.
     *
     * @return a value object carrying status 403, headers and body
     * @since 0.2.0
     */
    public static ForbiddenResponse forbiddenOriginResponse() {
        return new ForbiddenResponse(403, Map.of(
                "Content-Type", "text/plain; charset=utf-8",
                "Content-Length", String.valueOf(FORBIDDEN_BODY.length)), FORBIDDEN_BODY);
    }

    /**
     * Minimal abstraction over a WS handshake request (path + headers).
     *
     * <p>Concrete WS server bindings implement this; the {@code common} layer stays free of any WS library.
     *
     * @since 0.2.0
     */
    public interface HandshakeContext {
        /**
         * @return the request path (e.g. {@code "/ws"})
         */
        String path();

        /**
         * Read a header value (case-sensitive lookup is the caller's concern via {@link #getHeaderValue}).
         *
         * @param key header key
         * @return value or {@code null}
         */
        String header(String key);
    }

    /**
     * Immutable value object for a 403 response (status + headers + body).
     *
     * @param status HTTP status (always 403 here)
     * @param headers response headers
     * @param body response body bytes
     * @since 0.2.0
     */
    public record ForbiddenResponse(int status, Map<String, String> headers, byte[] body) {
    }
}
