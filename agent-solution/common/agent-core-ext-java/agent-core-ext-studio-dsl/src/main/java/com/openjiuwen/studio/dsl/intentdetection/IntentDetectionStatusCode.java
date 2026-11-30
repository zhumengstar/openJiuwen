/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.intentdetection;

/**
 * Python {@code IntentDetectionStatusCode} — IntentDetection component error codes.
 *
 * <p>Only the codes produced by this module are listed; the oracle's
 * {@code WORKFLOW_INTENT_DETECTION_PROMPT_TEMPLATE_ERROR} (101303) has no Java producer yet.
 *
 * @since 2026-09-28
 */
public enum IntentDetectionStatusCode {
    /** {@code intent detection user input error, reason: {error_msg}}. */
    WORKFLOW_INTENT_DETECTION_USER_INPUT_ERROR(101300),

    /** {@code intent detection llm init error, reason: {error_msg}}. */
    WORKFLOW_INTENT_DETECTION_LLM_INIT_ERROR(101301),

    /** {@code intent detection llm invoke error, reason: {error_msg}}. */
    WORKFLOW_INTENT_DETECTION_LLM_INVOKE_ERROR(101302);

    private final int code;

    IntentDetectionStatusCode(int code) {
        this.code = code;
    }

    /**
     * code.
     *
     * @return result
     * @since 0.1.0
     */
    public int code() {
        return code;
    }
}
