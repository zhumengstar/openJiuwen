/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.custom.rest;

/**
 * Internal failure carrying the stable HTTP status and error code exposed by Custom REST.
 * The optional business code surfaces the runtime's overload classification
 * (for example {@code CONCURRENCY_LIMIT_REACHED}) so hosts can distinguish
 * retryable overload from other failures of the same HTTP status.
 *
 * @since 0.1.0
 */
final class CustomRestFailure extends RuntimeException {
    private final int httpStatus;
    private final String code;
    private final String businessCode;

    CustomRestFailure(int httpStatus, String code, String message) {
        this(httpStatus, code, message, null, null);
    }

    CustomRestFailure(int httpStatus, String code, String message, Throwable cause) {
        this(httpStatus, code, message, null, cause);
    }

    CustomRestFailure(int httpStatus, String code, String message, String businessCode) {
        this(httpStatus, code, message, businessCode, null);
    }

    private CustomRestFailure(int httpStatus, String code, String message, String businessCode, Throwable cause) {
        super(message, cause);
        this.httpStatus = httpStatus;
        this.code = code;
        this.businessCode = businessCode;
    }

    int getHttpStatus() {
        return httpStatus;
    }

    String getCode() {
        return code;
    }

    String getBusinessCode() {
        return businessCode;
    }

    CustomRestProtocolAdapter.CustomRestError toError() {
        return new CustomRestProtocolAdapter.CustomRestError(httpStatus, code, getMessage(), businessCode);
    }
}
