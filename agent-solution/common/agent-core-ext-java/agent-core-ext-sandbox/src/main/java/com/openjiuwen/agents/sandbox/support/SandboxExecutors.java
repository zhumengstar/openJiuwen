/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.support;

import com.openjiuwen.core.common.concurrent.OpenJiuwenExecutors;

import java.util.concurrent.ExecutorService;

/**
 * Module executor for blocking connector work such as reading server-sent event streams.
 *
 * @since 0.1.3
 */
public final class SandboxExecutors {
    private static final ExecutorService IO_EXECUTOR = OpenJiuwenExecutors.newBoundedModulePool(
            "ojw-sandbox-ext", true);

    private SandboxExecutors() {
    }

    /**
     * Returns the shared bounded executor of this module.
     *
     * @return executor for blocking I/O work
     */
    public static ExecutorService io() {
        return IO_EXECUTOR;
    }
}
