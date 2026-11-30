/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.ServletException;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;

/**
 * Unit tests for the per-tenant fixed-window rate limit (FEAT-048 L2 §3.4).
 *
 * @since 0.1.0 (2026)
 */
class RateLimitGuardTest {
    @Test
    void requests_within_limit_pass_through() throws ServletException, IOException {
        RateLimitGuard guard = new RateLimitGuard(true, 3);

        for (int i = 0; i < 3; i++) {
            MockHttpServletResponse response = filter(guard, "tenant-A");
            assertThat(response.getStatus()).isEqualTo(200);
        }
    }

    @Test
    void request_beyond_limit_answers_429_rate_limited() throws ServletException, IOException {
        RateLimitGuard guard = new RateLimitGuard(true, 2);

        assertThat(filter(guard, "tenant-A").getStatus()).isEqualTo(200);
        assertThat(filter(guard, "tenant-A").getStatus()).isEqualTo(200);

        MockHttpServletResponse third = filter(guard, "tenant-A");
        assertThat(third.getStatus()).isEqualTo(429);
        assertThat(third.getContentAsString()).contains("RATE_LIMITED");
        assertThat(guard.rejectedTotal()).isEqualTo(1);
    }

    @Test
    void tenants_are_counted_independently() throws ServletException, IOException {
        RateLimitGuard guard = new RateLimitGuard(true, 1);

        assertThat(filter(guard, "tenant-A").getStatus()).isEqualTo(200);
        assertThat(filter(guard, "tenant-B").getStatus()).isEqualTo(200);
        assertThat(filter(guard, "tenant-A").getStatus()).isEqualTo(429);
        assertThat(filter(guard, "tenant-B").getStatus()).isEqualTo(429);
    }

    @Test
    void disabled_guard_passes_everything() throws ServletException, IOException {
        RateLimitGuard guard = new RateLimitGuard(false, 1);

        assertThat(filter(guard, "tenant-A").getStatus()).isEqualTo(200);
        assertThat(filter(guard, "tenant-A").getStatus()).isEqualTo(200);
    }

    private static MockHttpServletResponse filter(RateLimitGuard guard, String tenantId)
            throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v2/agents");
        request.setAttribute(TenantContextFilter.ATTR_TENANT_ID, tenantId);
        MockHttpServletResponse response = new MockHttpServletResponse();
        guard.doFilter(request, response, new MockFilterChain());
        return response;
    }
}
