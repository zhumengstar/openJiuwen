/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import com.openjiuwen.core.sysop.result.ExecuteCodeResult;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Test seam over one sandbox code operation.
 *
 * @since 2026-10-30
 */
@FunctionalInterface
interface SandboxCodeClient {
    /**
     * executeCode.
     *
     * @param code wrapped Python source
     * @param timeoutSeconds execution timeout
     * @param environment whitelisted environment
     * @return core code result future
     */
    CompletableFuture<ExecuteCodeResult> executeCode(
            String code, int timeoutSeconds, Map<String, String> environment);
}
