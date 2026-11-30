/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.fast;

/**
 * Trusted entry classification, never inferred from user wording or conversation id.
 *
 * @since 0.1.1
 */
public enum FastIntentInvocationKind {
    NEW_REQUEST,
    TASK_RESUME,
    REMOTE_RESULT_RESUME,
    TRUSTED_RECLASSIFICATION
}
