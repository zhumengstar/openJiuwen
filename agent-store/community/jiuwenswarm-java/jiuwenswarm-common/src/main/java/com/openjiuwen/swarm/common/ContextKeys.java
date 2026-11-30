/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.common;

/**
 * Shared keys for runtime callback/context dictionaries, mirroring
 * {@code jiuwenswarm/common/context_keys.py}.
 *
 * <p>The agent callback context uses this key to preserve the original request
 * channel when downstream model-call inputs no longer carry channel metadata.
 *
 * @since 0.3.0
 */
public final class ContextKeys {
    private ContextKeys() {
    }

    /** Agent callback context extra key for the original request channel. */
    public static final String JIUWENSWARM_CHANNEL_CONTEXT_KEY = "__jiuwenswarm_channel__";
}
