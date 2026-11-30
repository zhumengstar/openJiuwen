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

import org.slf4j.MDC;

import java.io.IOException;

/**
 * Extracts the mandatory {@code X-Tenant-ID} header into a request attribute
 * and threads {@code X-Request-Id} into the MDC as the traceId (FEAT-048 L2
 * §2.4). A missing header answers 400 INVALID_ARGUMENT before the request
 * reaches authentication or the controller.
 *
 * @since 0.1.0 (2026)
 */
public class TenantContextFilter implements Filter {
    /**
     * Request attribute carrying the caller tenant for downstream filters and
     * the controller.
     */
    public static final String ATTR_TENANT_ID = "rdc.unified.tenantId";

    /**
     * Request attribute carrying the caller-supplied trace id.
     */
    public static final String ATTR_TRACE_ID = "rdc.unified.traceId";

    /**
     * Mandatory tenant header of the unified API.
     */
    public static final String TENANT_HEADER = "X-Tenant-ID";

    /**
     * Optional logical caller header bound to a tenant via
     * {@code openjiuwen.registry.auth.caller-tenant-bindings} (FEAT-048 L2
     * §3.4).
     */
    public static final String CALLER_HEADER = "X-Caller-Ref";

    /**
     * Optional caller correlation header, echoed as {@code traceId}.
     */
    public static final String REQUEST_ID_HEADER = "X-Request-Id";

    /**
     * MDC key under which the trace id is visible to the logging pattern.
     */
    public static final String TRACE_MDC_KEY = "rdcTraceId";

    @Override
    public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse, FilterChain chain)
            throws IOException, ServletException {
        if (!(servletRequest instanceof HttpServletRequest request)
                || !(servletResponse instanceof HttpServletResponse response)) {
            chain.doFilter(servletRequest, servletResponse);
            return;
        }
        String tenantId = request.getHeader(TENANT_HEADER);
        if (tenantId == null || tenantId.isBlank()) {
            ApiErrorWriter.write(response, HttpServletResponse.SC_BAD_REQUEST, "INVALID_ARGUMENT",
                    TENANT_HEADER + " header is required");
            return;
        }
        String requestId = request.getHeader(REQUEST_ID_HEADER);
        boolean traced = requestId != null && !requestId.isBlank();
        if (traced) {
            MDC.put(TRACE_MDC_KEY, requestId.trim());
        }
        try {
            request.setAttribute(ATTR_TENANT_ID, tenantId.trim());
            if (traced) {
                request.setAttribute(ATTR_TRACE_ID, requestId.trim());
            }
            chain.doFilter(request, response);
        } finally {
            MDC.remove(TRACE_MDC_KEY);
        }
    }
}
