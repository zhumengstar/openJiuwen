/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.rail;

/**
 * Stores the persisted lifecycle state of one legacy business tool call.
 *
 * @since 2026-09-08
 */
record LegacyToolCallState(String attemptId, int retryAttempt, long revision, Stage stage, String operationId,
        String resumeClaimId, String toolName, String queryIntent, String queryDescription) {
    enum Stage {
        OPEN, WAIT_DELEGATE, RESUMING, CLOSED
    }
}
