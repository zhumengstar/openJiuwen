/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.toolscripts.agent;

/**
 * Probe-only failure used by the FEAT-038/039 fixtures to force one specific runtime failure mode.
 *
 * @since 2026-09-28
 */
public final class UnexpectedProbeException extends RuntimeException {
    public UnexpectedProbeException(String message) {
        super(message);
    }
}
