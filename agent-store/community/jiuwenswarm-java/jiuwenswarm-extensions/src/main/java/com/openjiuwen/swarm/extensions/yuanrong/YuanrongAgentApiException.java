/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.yuanrong;

/** Failure returned by the YuanRong agent or invocation API. */
public class YuanrongAgentApiException extends RuntimeException {
    private final int httpStatus;
    private final String errorCode;

    public YuanrongAgentApiException(String message) {
        this(message, 500, "INTERNAL_ERROR");
    }

    public YuanrongAgentApiException(String message, int httpStatus, String errorCode) {
        super(message);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
    }

    public YuanrongAgentApiException(String message, Throwable cause) {
        super(message, cause);
        this.httpStatus = 500;
        this.errorCode = "INTERNAL_ERROR";
    }

    public int getHttpStatus() { return httpStatus; }
    public String getErrorCode() { return errorCode; }
}
