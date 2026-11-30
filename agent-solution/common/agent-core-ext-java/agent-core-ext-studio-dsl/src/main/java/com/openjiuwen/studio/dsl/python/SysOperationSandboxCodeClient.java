/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import com.openjiuwen.core.sysop.BaseCodeOperation;
import com.openjiuwen.core.sysop.result.ExecuteCodeResult;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * {@link SandboxCodeClient} backed by a core sandbox {@link BaseCodeOperation}.
 *
 * @since 2026-10-30
 */
final class SysOperationSandboxCodeClient implements SandboxCodeClient {
    private final BaseCodeOperation codeOperation;

    SysOperationSandboxCodeClient(BaseCodeOperation codeOperation) {
        this.codeOperation = Objects.requireNonNull(codeOperation, "codeOperation");
    }

    @Override
    public CompletableFuture<ExecuteCodeResult> executeCode(
            String code, int timeoutSeconds, Map<String, String> environment) {
        return codeOperation.executeCode(
                code, BaseCodeOperation.CodeLanguage.PYTHON, timeoutSeconds, environment, null, null);
    }
}
