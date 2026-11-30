/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link WsOrigin}, mirroring the Python
 * {@code ws_origin.py} allowlist behavior.
 *
 * @since 0.2.0
 */
class WsOriginTest {

    @Test
    void isOriginCheckEnabled_trueOnlyForLiteralOne() {
        assertTrue(WsOrigin.isOriginCheckEnabled(Map.of(WsOrigin.ENABLE_ORIGIN_CHECK_ENV, "1")));
        assertFalse(WsOrigin.isOriginCheckEnabled(Map.of(WsOrigin.ENABLE_ORIGIN_CHECK_ENV, "0")));
        assertFalse(WsOrigin.isOriginCheckEnabled(Map.of(WsOrigin.ENABLE_ORIGIN_CHECK_ENV, "true")));
        assertFalse(WsOrigin.isOriginCheckEnabled(Map.of()));
        assertFalse(WsOrigin.isOriginCheckEnabled(null));
    }

    @Test
    void getAllowedOriginHosts_splitsAndLowercases() {
        Map<String, String> env = Map.of(WsOrigin.ALLOWED_ORIGIN_HOSTS_ENV,
                "Example.COM, localhost, 127.0.0.1");
        var hosts = WsOrigin.getAllowedOriginHosts(env);
        assertTrue(hosts.contains("example.com"));
        assertTrue(hosts.contains("localhost"));
        assertTrue(hosts.contains("127.0.0.1"));
        assertEquals(3, hosts.size());
    }

    @Test
    void getAllowedOriginHosts_emptyWhenUnset() {
        assertTrue(WsOrigin.getAllowedOriginHosts(Map.of()).isEmpty());
        assertTrue(WsOrigin.getAllowedOriginHosts(null).isEmpty());
    }

    @Test
    void isAllowedBrowserOrigin_allowsListedHost() {
        Map<String, String> env = Map.of(WsOrigin.ALLOWED_ORIGIN_HOSTS_ENV, "example.com,localhost");
        assertTrue(WsOrigin.isAllowedBrowserOrigin("https://example.com", env));
        assertTrue(WsOrigin.isAllowedBrowserOrigin("http://localhost:8080", env));
    }

    @Test
    void isAllowedBrowserOrigin_rejectsUnlistedHost() {
        Map<String, String> env = Map.of(WsOrigin.ALLOWED_ORIGIN_HOSTS_ENV, "example.com");
        assertFalse(WsOrigin.isAllowedBrowserOrigin("https://evil.com", env));
    }

    @Test
    void isAllowedBrowserOrigin_nullOriginOnlyAllowedWhenNoneInList() {
        Map<String, String> env = Map.of(WsOrigin.ALLOWED_ORIGIN_HOSTS_ENV, "none");
        assertTrue(WsOrigin.isAllowedBrowserOrigin(null, env));
        Map<String, String> env2 = Map.of(WsOrigin.ALLOWED_ORIGIN_HOSTS_ENV, "example.com");
        assertFalse(WsOrigin.isAllowedBrowserOrigin(null, env2));
    }

    @Test
    void isAllowedBrowserOrigin_invalidUriRejected() {
        Map<String, String> env = Map.of(WsOrigin.ALLOWED_ORIGIN_HOSTS_ENV, "example.com");
        assertFalse(WsOrigin.isAllowedBrowserOrigin("not a url", env));
    }

    @Test
    void isAllowedBrowserOrigin_schemeLessOriginAllowed() {
        // Python's urlsplit resolves "//example.com" to hostname "example.com".
        // Java's URI returns null host for scheme-less URIs; the fix should
        // still match the hostname against the allowlist.
        Map<String, String> env = Map.of(WsOrigin.ALLOWED_ORIGIN_HOSTS_ENV, "example.com");
        assertTrue(WsOrigin.isAllowedBrowserOrigin("//example.com", env));
        assertFalse(WsOrigin.isAllowedBrowserOrigin("//evil.com", env));
    }

    @Test
    void forbiddenOriginResponse_carries403StatusAndExactBody() {
        WsOrigin.ForbiddenResponse r = WsOrigin.forbiddenOriginResponse();
        assertEquals(403, r.status());
        assertEquals("text/plain; charset=utf-8", r.headers().get("Content-Type"));
        // Assert exact body bytes
        byte[] expected = "Forbidden: Origin not allowed\n".getBytes(StandardCharsets.UTF_8);
        assertEquals(expected.length, r.body().length);
        assertEquals("Forbidden: Origin not allowed\n", new String(r.body(), StandardCharsets.UTF_8));
        // Assert Content-Length header matches body length
        assertEquals(String.valueOf(expected.length), r.headers().get("Content-Length"));
    }

    @Test
    void getHeaderValue_returnsNullForAbsentHeader() {
        WsOrigin.HandshakeContext ctx = new WsOrigin.HandshakeContext() {
            @Override
            public String path() {
                return "/ws";
            }

            @Override
            public String header(String key) {
                return null;
            }
        };
        assertEquals(null, WsOrigin.getHeaderValue(ctx, "Origin"));
        assertEquals(null, WsOrigin.getHeaderValue(null, "Origin"));
    }

    @Test
    void getHeaderValue_caseInsensitive() {
        WsOrigin.HandshakeContext ctx = new WsOrigin.HandshakeContext() {
            @Override
            public String path() {
                return "/ws";
            }

            @Override
            public String header(String key) {
                return "Origin".equalsIgnoreCase(key) ? "https://example.com" : null;
            }
        };
        assertEquals("https://example.com", WsOrigin.getHeaderValue(ctx, "ORIGIN"));
        assertEquals("https://example.com", WsOrigin.getHeaderValue(ctx, "origin"));
    }

    @Test
    void handshakeContext_pathReturnsExpectedValue() {
        WsOrigin.HandshakeContext ctx = new WsOrigin.HandshakeContext() {
            @Override
            public String path() {
                return "/ws/agent";
            }

            @Override
            public String header(String key) {
                return null;
            }
        };
        assertEquals("/ws/agent", ctx.path());
    }
}
