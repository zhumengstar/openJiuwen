/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.api.interceptor;

import com.fasterxml.jackson.databind.JsonNode;
import com.wealthpilot.common.config.WealthpilotProperties;
import com.wealthpilot.common.json.JsonUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AuthInterceptor 单测：401 体固定 {"detail":"未授权"}、放行 /api/health 与非 /api 路径、Bearer 校验。
 * 行为基线：Python backend/app/api/auth.py auth_middleware。
 * 使用测试假值（非真实凭据）。
 */
class AuthInterceptorTest {
    private static final String AUTH_HEADER_VALUE = "itest-fixed-header-value";

    private AuthInterceptor interceptor;

    @BeforeEach
    void setUp() {
        WealthpilotProperties properties = new WealthpilotProperties();
        properties.setApiToken(AUTH_HEADER_VALUE);
        interceptor = new AuthInterceptor(properties);
    }

    private MockHttpServletRequest request(String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setRequestURI(uri);
        return request;
    }

    private void assertUnauthorized(MockHttpServletResponse response) throws Exception {
        assertEquals(401, response.getStatus());
        assertTrue(response.getContentType() != null
                        && response.getContentType().startsWith(MediaType.APPLICATION_JSON_VALUE),
                "401 Content-Type 必须是 application/json（可带 charset），实际: " + response.getContentType());
        JsonNode body = JsonUtils.readTree(response.getContentAsString(StandardCharsets.UTF_8));
        assertEquals("未授权", body.get("detail").asText());
        assertEquals(1, body.size(), "401 体必须只有 detail 一个键");
    }

    @Test
    void apiRequestWithoutTokenIsRejectedWithDetailBody() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request("/api/customers"), response, new Object()));
        assertUnauthorized(response);
    }

    @Test
    void apiRequestWithWrongTokenIsRejected() throws Exception {
        MockHttpServletRequest request = request("/api/customers");
        request.addHeader("Authorization", "Bearer wrong-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertUnauthorized(response);
    }

    @Test
    void apiRequestWithRawTokenWithoutBearerPrefixIsRejected() throws Exception {
        MockHttpServletRequest request = request("/api/sessions/1/messages");
        request.addHeader("Authorization", AUTH_HEADER_VALUE);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertUnauthorized(response);
    }

    @Test
    void apiRequestWithEmptyBearerIsRejected() throws Exception {
        MockHttpServletRequest request = request("/api/customers");
        request.addHeader("Authorization", "Bearer ");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertUnauthorized(response);
    }

    @Test
    void apiRequestWithCorrectBearerTokenPasses() throws Exception {
        MockHttpServletRequest request = request("/api/customers");
        request.addHeader("Authorization", "Bearer " + AUTH_HEADER_VALUE);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(request, response, new Object()));
        assertEquals(200, response.getStatus());
    }

    @Test
    void healthPathPassesWithoutToken() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(request("/api/health"), response, new Object()));
    }

    @Test
    void nonApiPathsPassWithoutToken() throws Exception {
        for (String uri : new String[]{"/", "/login", "/assets/index-abc123.js", "/admin/models"}) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            assertTrue(interceptor.preHandle(request(uri), response, new Object()),
                    "非 /api 路径应放行: " + uri);
        }
    }
}
