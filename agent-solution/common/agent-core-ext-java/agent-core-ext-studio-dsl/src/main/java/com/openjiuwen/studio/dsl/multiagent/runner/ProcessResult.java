/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.runner;

/**
 * Result of one pump iteration (Python
 * {@code core/runner/standalone_runner.py:ProcessResult} dataclass:
 * {@code status, result, error_message}).
 *
 * @param status processing outcome
 * @param result optional payload
 * @param errorMessage optional failure description
 * @since 0.1.1
 */
public record ProcessResult(ProcessStatus status, Object result, String errorMessage) {

    /**
     * completed.
     *
     * @param result optional payload
     * @return completed result
     * @since 0.1.1
     */
    public static ProcessResult completed(Object result) {
        return new ProcessResult(ProcessStatus.COMPLETED, result, null);
    }

    /**
     * noMessages.
     *
     * @return no-messages result (shutdown sentinel)
     * @since 0.1.1
     */
    public static ProcessResult noMessages() {
        return new ProcessResult(ProcessStatus.NO_MESSAGES, null, null);
    }

    /**
     * error.
     *
     * @param message failure description
     * @return error result
     * @since 0.1.1
     */
    public static ProcessResult error(String message) {
        return new ProcessResult(ProcessStatus.ERROR, null, message);
    }

    /**
     * interrupted.
     *
     * @param message description
     * @return interrupted result
     * @since 0.1.1
     */
    public static ProcessResult interrupted(String message) {
        return new ProcessResult(ProcessStatus.INTERRUPTED, null, message);
    }
}
