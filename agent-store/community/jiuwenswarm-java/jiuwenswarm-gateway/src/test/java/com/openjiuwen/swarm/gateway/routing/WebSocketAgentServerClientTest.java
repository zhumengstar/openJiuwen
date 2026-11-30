/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.routing;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * 单元测试：{@link WebSocketAgentServerClient} 的包级静态方法。
 *
 * <p>对齐 Python {@code websocket_agent_server_client.py} 中 {@code _build_ws_origin} 的行为预期。
 *
 * @since 0.2.0
 */
class WebSocketAgentServerClientTest {

    // ── buildWsOrigin ──────────────────────────────────

    @Test
    void buildWsOrigin_wsScheme_returnsHttpOrigin() {
        assertEquals("http://example.com",
                WebSocketAgentServerClient.buildWsOrigin("ws://example.com/path"));
    }

    @Test
    void buildWsOrigin_wssScheme_returnsHttpsOrigin() {
        assertEquals("https://example.com",
                WebSocketAgentServerClient.buildWsOrigin("wss://example.com/path"));
    }

    @Test
    void buildWsOrigin_wsWithPort_returnsOriginWithoutPort() {
        // 实现中遇到 ':' 即停止 host 提取，端口不在 Origin 中
        assertEquals("http://example.com",
                WebSocketAgentServerClient.buildWsOrigin("ws://example.com:8080/ws"));
    }

    @Test
    void buildWsOrigin_wssWithPort_returnsHttpsOriginWithoutPort() {
        assertEquals("https://localhost",
                WebSocketAgentServerClient.buildWsOrigin("wss://localhost:9000/agent"));
    }

    @Test
    void buildWsOrigin_wsHostWithQuery_returnsOriginOnly() {
        assertEquals("http://example.com",
                WebSocketAgentServerClient.buildWsOrigin("ws://example.com?token=abc"));
    }

    @Test
    void buildWsOrigin_wsHostWithPathAndQuery_returnsOriginOnly() {
        assertEquals("http://example.com",
                WebSocketAgentServerClient.buildWsOrigin("ws://example.com/ws/path?token=abc"));
    }

    @Test
    void buildWsOrigin_wsHostWithPortAndPath_returnsOriginWithoutPort() {
        assertEquals("http://example.com",
                WebSocketAgentServerClient.buildWsOrigin("ws://example.com:3000/ws/channel"));
    }

    @Test
    void buildWsOrigin_null_returnsNull() {
        assertNull(WebSocketAgentServerClient.buildWsOrigin(null));
    }

    @Test
    void buildWsOrigin_httpScheme_returnsNull() {
        // 非 ws/wss 协议返回 null
        assertNull(WebSocketAgentServerClient.buildWsOrigin("http://example.com"));
    }

    @Test
    void buildWsOrigin_httpsScheme_returnsNull() {
        assertNull(WebSocketAgentServerClient.buildWsOrigin("https://example.com"));
    }

    @Test
    void buildWsOrigin_emptyString_returnsNull() {
        assertNull(WebSocketAgentServerClient.buildWsOrigin(""));
    }

    @Test
    void buildWsOrigin_wsUppercase_returnsHttpOrigin() {
        // toLowerCase 后匹配
        assertEquals("http://example.com",
                WebSocketAgentServerClient.buildWsOrigin("WS://example.com/path"));
    }

    @Test
    void buildWsOrigin_wssUppercase_returnsHttpsOrigin() {
        assertEquals("https://example.com",
                WebSocketAgentServerClient.buildWsOrigin("WSS://example.com/path"));
    }

    @Test
    void buildWsOrigin_wsNoHost_returnsNull() {
        // ws:// 后面紧跟 / 或 ? → host 为空
        assertNull(WebSocketAgentServerClient.buildWsOrigin("ws:///path"));
    }

    @Test
    void buildWsOrigin_localhost_returnsHttpLocalhost() {
        assertEquals("http://localhost",
                WebSocketAgentServerClient.buildWsOrigin("ws://localhost:8080/ws"));
    }

    @Test
    void debugPayloadMasksCreateTokensAndApiKeys() {
        String logged = WebSocketAgentServerClient.toLogJson(Map.of(
                "create_token", "browser-create-secret",
                "nested", Map.of("api_key", "model-api-secret")));

        assertFalse(logged.contains("browser-create-secret"));
        assertFalse(logged.contains("model-api-secret"));
        assertTrue(logged.contains("create_token"));
        assertTrue(logged.contains("api_key"));
    }
}
