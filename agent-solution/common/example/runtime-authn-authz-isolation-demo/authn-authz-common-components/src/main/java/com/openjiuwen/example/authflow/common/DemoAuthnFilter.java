/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Ingress authentication: verifies the bearer token and injects the identity headers
 * ({@code X-User-ID}, {@code X-Space-ID}, {@code X-Tenant-ID}) the runtime reads for
 * authorization and identity mapping.
 *
 * <p>Two accepted regimes, one per deployment: agent-a verifies user tokens; agent-b
 * verifies the agent-a service token and lets the identity headers propagated over A2A
 * pass through. Anything unverified is a 401 before any handler runs.</p>
 *
 * <p>Current-state note (documented in the README): the propagated identity headers are
 * plain headers on an authenticated service channel, not signed identity material.</p>
 *
 * @since 2026-10-21
 */
public final class DemoAuthnFilter extends OncePerRequestFilter {
    private static final String BEARER_PREFIX = "Bearer ";

    private final DemoTokenService tokens;
    private final String acceptedType;
    private final Set<String> trustedServices;
    private final Set<String> skipPaths;

    /**
     * Creates the filter.
     *
     * @param tokens token service doing signature and expiry verification
     * @param acceptedType {@link DemoTokenService#TYPE_USER} or {@link DemoTokenService#TYPE_SERVICE}
     * @param trustedServices service subjects allowed when {@code acceptedType} is service
     * @param skipPaths request paths that bypass authentication (token issuer, health, cards)
     */
    public DemoAuthnFilter(DemoTokenService tokens, String acceptedType, Set<String> trustedServices,
            Set<String> skipPaths) {
        this.tokens = tokens;
        this.acceptedType = acceptedType;
        this.trustedServices = Set.copyOf(trustedServices);
        this.skipPaths = Set.copyOf(skipPaths);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return skipPaths.stream().anyMatch(path::startsWith);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String authorization = request.getHeader("Authorization");
        if (authorization == null || !authorization.startsWith(BEARER_PREFIX)) {
            reject(response, "Missing bearer token");
            return;
        }
        Optional<DemoTokenService.Claims> claims = tokens.verify(authorization.substring(BEARER_PREFIX.length()));
        if (claims.isEmpty()) {
            reject(response, "Invalid, expired or revoked token");
            return;
        }
        DemoTokenService.Claims verified = claims.get();
        if (!acceptedType.equals(verified.type())) {
            reject(response, "Token type " + verified.type() + " is not accepted here");
            return;
        }
        if (DemoTokenService.TYPE_SERVICE.equals(verified.type()) && !trustedServices.contains(verified.sub())) {
            reject(response, "Service " + verified.sub() + " is not trusted here");
            return;
        }
        if (DemoTokenService.TYPE_USER.equals(verified.type())) {
            Map<String, String> identity = new LinkedHashMap<>();
            identity.put("X-User-ID", verified.sub());
            if (!verified.spaceId().isBlank()) {
                identity.put("X-Space-ID", verified.spaceId());
            }
            if (!verified.tenantId().isBlank()) {
                identity.put("X-Tenant-ID", verified.tenantId());
            }
            chain.doFilter(new HeaderOverridingRequest(request, identity), response);
            return;
        }
        // Service regime: the identity headers were propagated by the caller over the
        // authenticated service channel; verify the channel, keep the headers.
        chain.doFilter(request, response);
    }

    private static void reject(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"code\":\"UNAUTHENTICATED\",\"message\":\"" + message + "\"}");
    }

    /**
     * Overlays the verified identity headers on the incoming request. The runtime's
     * authorization aspect and A2A protocol adapter read the identity through
     * {@code HttpServletRequest.getHeader}, so the overlay is what they see.
     */
    private static final class HeaderOverridingRequest extends HttpServletRequestWrapper {
        private final Map<String, String> overrides;

        HeaderOverridingRequest(HttpServletRequest request, Map<String, String> overrides) {
            super(request);
            this.overrides = Map.copyOf(overrides);
        }

        @Override
        public String getHeader(String name) {
            for (Map.Entry<String, String> entry : overrides.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(name)) {
                    return entry.getValue();
                }
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            for (Map.Entry<String, String> entry : overrides.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(name)) {
                    return Collections.enumeration(List.of(entry.getValue()));
                }
            }
            return super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            Map<String, String> names = new LinkedHashMap<>();
            Enumeration<String> original = super.getHeaderNames();
            while (original.hasMoreElements()) {
                String name = original.nextElement();
                if (overrides.keySet().stream().noneMatch(name::equalsIgnoreCase)) {
                    names.put(name, name);
                }
            }
            overrides.keySet().forEach(name -> names.put(name, name));
            return Collections.enumeration(names.values());
        }
    }
}
