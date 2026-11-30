/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import com.openjiuwen.studio.dsl.contract.PythonCodeExecutor;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;

/**
 * Selection stand-in for Python {@code InprocessCodeRunner} ({@code localExecMode=inprocess}).
 *
 * <p>JVM cannot {@code exec()} CPython; FEAT-031 §3.5.2 / L2 §3.8 still require per-node cwd
 * isolation, so this delegates to {@link SubprocessPythonCodeExecutor}.
 *
 * @since 2026-08-25
 */
public final class InprocessPythonCodeExecutor implements PythonCodeExecutor {
    private final SubprocessPythonCodeExecutor delegate = new SubprocessPythonCodeExecutor();

    /**
     * execute.
     *
     * @param request request
     * @return result
     * @throws NodeExecutionException when execution fails
     */
    @Override
    public PythonExecResult execute(PythonExecRequest request) throws NodeExecutionException {
        return delegate.execute(request);
    }
}
