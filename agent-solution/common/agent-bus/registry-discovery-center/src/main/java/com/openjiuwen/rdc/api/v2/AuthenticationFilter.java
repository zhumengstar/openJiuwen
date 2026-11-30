/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Authentication gate of the unified API (FEAT-048 L2 §2.4/§3.4): delegates
 * the verdict to the configured {@link RegistryAuthAdapter}, then enforces the
 * caller → tenant binding table — a caller presenting {@code X-Caller-Ref}
 * bound to a different tenant than the request one is rejected with 403
 * TENANT_MISMATCH before any write; a missing caller header or a caller
 * without a binding entry is audited only, not blocked.
 *
 * @since 0.1.0 (2026)
 */
public class AuthenticationFilter implements Filter {
    private static final Logger log = LoggerFactory.getLogger(AuthenticationFilter.class);

    private final RegistryAuthAdapter authAdapter;

    private final Supplier<Map<String, String>> callerTenantBindings;

    /**
     * Builds the filter over one auth adapter with no caller bindings.
     *
     * @param authAdapter the configured authentication adapter
     */
    public AuthenticationFilter(RegistryAuthAdapter authAdapter) {
        this(authAdapter, Map::of);
    }

    /**
     * Builds the filter over one auth adapter and the caller → tenant binding
     * supplier (read per request so a refreshed binding table takes effect
     * without recreating the filter).
     *
     * @param authAdapter the configured authentication adapter
     * @param callerTenantBindings the binding table supplier
     */
    public AuthenticationFilter(RegistryAuthAdapter authAdapter,
            Supplier<Map<String, String>> callerTenantBindings) {
        this.authAdapter = authAdapter;
        this.callerTenantBindings = callerTenantBindings;
    }

    @Override
    public void doFilter(ServletRequest rawRequest, ServletResponse rawResponse, FilterChain next)
            throws IOException, ServletException {
        HttpServletRequest request = asHttpRequest(rawRequest).orElse(null);
        HttpServletResponse response = asHttpResponse(rawResponse).orElse(null);
        if (request == null || response == null) {
            next.doFilter(rawRequest, rawResponse);
            return;
        }
        RegistryAuthAdapter.AuthResult verdict = authAdapter.authenticate(request);
        if (!verdict.authenticated()) {
            ApiErrorWriter.write(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHENTICATED",
                    verdict.message());
            return;
        }
        if (tenantBindingMismatch(request)) {
            ApiErrorWriter.write(response, HttpServletResponse.SC_FORBIDDEN, "TENANT_MISMATCH",
                    "Caller is not bound to the requested tenant");
            return;
        }
        next.doFilter(request, response);
    }

    /**
     * Audits and judges the caller → tenant binding of one authenticated
     * request: a caller bound to another tenant is a mismatch (rejection); a
     * caller without a header or without a binding entry is audited only.
     *
     * @param request the authenticated request carrying the tenant attribute
     * @return {@code true} when the caller is bound to a different tenant
     */
    private boolean tenantBindingMismatch(HttpServletRequest request) {
        String caller = request.getHeader(TenantContextFilter.CALLER_HEADER);
        if (caller == null || caller.isBlank()) {
            return false;
        }
        Object tenantAttribute = request.getAttribute(TenantContextFilter.ATTR_TENANT_ID);
        String tenant = tenantAttribute instanceof String value ? value : "";
        String bound = callerTenantBindings.get().get(caller.trim());
        if (bound == null) {
            log.debug("Unified API caller '{}' carries no tenant binding; audited only", caller.trim());
            return false;
        }
        if (bound.equals(tenant)) {
            return false;
        }
        log.warn("Unified API caller '{}' is bound to tenant '{}' but requested tenant '{}'; rejected",
                caller.trim(), bound, tenant);
        return true;
    }

    /**
     * Narrows a dispatched request to its HTTP view.
     *
     * @param candidate inbound request as the generic servlet view
     * @return HTTP view, or empty when the container dispatched a non-HTTP request
     */
    private static Optional<HttpServletRequest> asHttpRequest(ServletRequest candidate) {
        return candidate instanceof HttpServletRequest request ? Optional.of(request) : Optional.empty();
    }

    /**
     * Narrows a dispatched response to its HTTP view.
     *
     * @param candidate inbound response as the generic servlet view
     * @return HTTP view, or empty when the container dispatched a non-HTTP response
     */
    private static Optional<HttpServletResponse> asHttpResponse(ServletResponse candidate) {
        return candidate instanceof HttpServletResponse response ? Optional.of(response) : Optional.empty();
    }
}
