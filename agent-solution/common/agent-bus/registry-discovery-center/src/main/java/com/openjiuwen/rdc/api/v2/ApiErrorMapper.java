/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

import com.openjiuwen.rdc.core.RegistryApiException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps domain failures of the unified API v2 controllers to the
 * {@code {"code","message","traceId"}} body (FEAT-048 L2 §2.5). Scoped to the
 * v2 controller package so the v1 exception handlers stay untouched.
 *
 * @since 0.1.0 (2026)
 */
@RestControllerAdvice(basePackageClasses = UnifiedRegistryV2Controller.class)
public class ApiErrorMapper {
    private static final Logger log = LoggerFactory.getLogger(ApiErrorMapper.class);

    /**
     * Maps one {@link RegistryApiException} to its documented HTTP status.
     *
     * @param e the domain failure
     * @return the error response
     */
    @ExceptionHandler(RegistryApiException.class)
    public ResponseEntity<ApiErrorWriter.ApiErrorBody> handleRegistryApi(RegistryApiException e) {
        return ResponseEntity.status(httpStatus(e.code()))
                .body(new ApiErrorWriter.ApiErrorBody(e.code().name(), e.getMessage(), MDC.get(
                        TenantContextFilter.TRACE_MDC_KEY)));
    }

    /**
     * Guards against unmapped {@link IllegalArgumentException} leaking a
     * stack trace; the unified surface answers 400.
     *
     * @param e the unexpected argument failure
     * @return the error response
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiErrorWriter.ApiErrorBody> handleIllegalArgument(IllegalArgumentException e) {
        return ResponseEntity.badRequest()
                .body(new ApiErrorWriter.ApiErrorBody("INVALID_ARGUMENT", e.getMessage(), MDC.get(
                        TenantContextFilter.TRACE_MDC_KEY)));
    }

    /**
     * Last-resort mapping: unexpected failures answer 500 INTERNAL with the
     * traceId correlated into the server log.
     *
     * @param e the unexpected failure
     * @return the error response
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorWriter.ApiErrorBody> handleUnexpected(Exception e) {
        log.error("Unified API v2 unexpected failure, traceId={}", MDC.get(TenantContextFilter.TRACE_MDC_KEY), e);
        return ResponseEntity.internalServerError()
                .body(new ApiErrorWriter.ApiErrorBody("INTERNAL", "unexpected server failure", MDC.get(
                        TenantContextFilter.TRACE_MDC_KEY)));
    }

    private static int httpStatus(RegistryApiException.Code code) {
        return switch (code) {
            case INVALID_ARGUMENT, CAPABILITY_NOT_SUPPORTED -> 400;
            case UNAUTHENTICATED -> 401;
            case TENANT_MISMATCH -> 403;
            case AGENT_NOT_FOUND, INSTANCE_NOT_FOUND -> 404;
            case REGISTRATION_DISABLED -> 410;
            case RATE_LIMITED -> 429;
            case BACKEND_UNAVAILABLE -> 503;
            case INTERNAL -> 500;
        };
    }
}
