/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.utils;

/**
 * Raised when a session's change-set index still points at a turn
 * that the current file_ops stream can no longer reconstruct.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/utils/diff_service.py:DiffHistoryExpiredError}.
 */
public class DiffHistoryExpiredError extends RuntimeException {

    public DiffHistoryExpiredError(String message) {
        super(message);
    }

    public DiffHistoryExpiredError(String message, Throwable cause) {
        super(message, cause);
    }
}
