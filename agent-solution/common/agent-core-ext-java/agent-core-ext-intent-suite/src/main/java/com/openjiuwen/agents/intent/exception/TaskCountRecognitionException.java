/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.exception;

/**
 * Reports an operational failure while determining the number of tasks in a request.
 *
 * @since 0.1.1
 */
public class TaskCountRecognitionException extends Exception {
    /**
     * Creates a task-count recognition failure.
     *
     * @param message stable failure description
     * @param cause provider failure that prevented a decision
     */
    public TaskCountRecognitionException(String message, Throwable cause) {
        super(message, cause);
    }
}
