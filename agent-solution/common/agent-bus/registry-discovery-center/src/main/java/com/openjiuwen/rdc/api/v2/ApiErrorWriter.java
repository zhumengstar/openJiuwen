/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.MDC;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Writes the unified error body {@code {"code","message","traceId"}} for
 * filter-rejected requests (FEAT-048 L2 §2.5) — the servlet-filter chain has
 * no exception-mapper, so the body is written directly.
 *
 * @since 0.1.0 (2026)
 */
public final class ApiErrorWriter {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ApiErrorWriter() {
        throw new IllegalStateException("utility class");
    }

    /**
     * Writes one unified error response.
     *
     * @param response the outbound response
     * @param status the HTTP status
     * @param code the unified error code name
     * @param message the human-readable failure detail
     * @throws IOException when the body cannot be written
     */
    public static void write(HttpServletResponse response, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        MAPPER.writeValue(response.getWriter(), new ApiErrorBody(code, message,
                MDC.get(TenantContextFilter.TRACE_MDC_KEY)));
    }

    /**
     * Unified error body, identical in shape to the advice-mapped bodies.
     *
     * @param code the unified error code name
     * @param message the human-readable failure detail
     * @param traceId the caller correlation id, null when not supplied
     */
    public record ApiErrorBody(String code, String message, String traceId) {
    }
}
