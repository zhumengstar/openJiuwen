/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.model;

/**
 * Result state assigned by the suite execution flow.
 *
 * @since 0.1.0
 */
public enum IntentDecisionStatus {
    MATCHED,
    /** Multiple candidates awaiting a choice; no business action has run. */
    AMBIGUOUS,
    FALLBACK,
    UNMATCHED,
    FAILED
}
