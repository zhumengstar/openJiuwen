/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockFilterChain;

import java.io.IOException;
import java.util.Map;

/**
 * Caller → tenant binding enforcement of the unified API authentication gate
 * (FEAT-048 L2 §3.4): a caller bound to another tenant is rejected with 403
 * TENANT_MISMATCH before the chain, a matching binding passes, and a missing
 * caller header or a caller without a binding entry is audited only — never
 * blocked.
 *
 * @since 0.1.3 (2026)
 */
class AuthenticationFilterTenantBindingTest {
    private static final String TENANT_A = "tenant-a";

    private static final String TENANT_B = "tenant-b";

    @Test
    void caller_bound_to_another_tenant_is_rejected_with_403() throws Exception {
        AuthenticationFilter filter = filter(Map.of("test-caller", TENANT_A));

        MockHttpServletResponse response = passThrough(filter, request(TENANT_B));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("TENANT_MISMATCH");
    }

    @Test
    void caller_bound_to_the_request_tenant_passes() throws Exception {
        AuthenticationFilter filter = filter(Map.of("test-caller", TENANT_A));

        MockHttpServletResponse response = passThrough(filter, request(TENANT_A));

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void missing_caller_header_is_audited_only() throws Exception {
        AuthenticationFilter filter = filter(Map.of("test-caller", TENANT_A));

        MockHttpServletRequest request = request(TENANT_B);
        request.removeHeader(TenantContextFilter.CALLER_HEADER);
        MockHttpServletResponse response = passThrough(filter, request);

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void caller_without_a_binding_entry_is_audited_only() throws Exception {
        AuthenticationFilter filter = filter(Map.of("other-caller", TENANT_A));

        MockHttpServletResponse response = passThrough(filter, request(TENANT_B));

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void legacy_constructor_carries_no_bindings() throws Exception {
        AuthenticationFilter filter = new AuthenticationFilter(new StaticTokenAuthAdapter("t", null));

        MockHttpServletResponse response = passThrough(filter, request(TENANT_B));

        assertThat(response.getStatus()).isEqualTo(200);
    }

    private AuthenticationFilter filter(Map<String, String> bindings) {
        return new AuthenticationFilter(new StaticTokenAuthAdapter("t", null), () -> bindings);
    }

    private MockHttpServletRequest request(String tenant) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer t");
        request.addHeader(TenantContextFilter.TENANT_HEADER, tenant);
        request.addHeader(TenantContextFilter.CALLER_HEADER, "test-caller");
        request.setAttribute(TenantContextFilter.ATTR_TENANT_ID, tenant);
        return request;
    }

    private MockHttpServletResponse passThrough(AuthenticationFilter filter, MockHttpServletRequest request)
            throws IOException, ServletException {
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        return response;
    }
}
