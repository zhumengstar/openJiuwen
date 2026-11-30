/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.provider;

import com.openjiuwen.agents.sandbox.spi.CommandOutput;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorException;
import com.openjiuwen.agents.sandbox.support.Publishers;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.result.BaseResult;
import com.openjiuwen.core.sysop.result.ExecuteCmdData;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Maps connector outputs and failures to core result objects.
 *
 * <p>Framework failures use the per-category codes 199003 (fs), 199004 (shell) and 199005 (code); the message
 * carries the connector failure kind. A command timeout maps to 199004 with exit code 124, matching core
 * providers.</p>
 *
 * @since 0.1.3
 */
public final class ResultMapper {
    /** Exit code reported for commands terminated by their timeout. */
    public static final int TIMEOUT_EXIT_CODE = 124;

    private ResultMapper() {
    }

    /**
     * Describes a failure for result messages.
     *
     * @param error failure, possibly wrapped in completion exceptions
     * @return message prefixed with the connector failure kind when known
     */
    public static String describe(Throwable error) {
        Throwable cause = Publishers.unwrap(error);
        String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        if (cause instanceof SandboxConnectorException connectorError) {
            return connectorError.getKind() + ": " + message;
        }
        return message;
    }

    /**
     * Builds a successful result.
     *
     * @param constructor result constructor
     * @param data result data
     * @param <R> result type
     * @param <D> data type
     * @return result with code {@code SUCCESS}
     */
    public static <R extends BaseResult<D>, D> R success(Supplier<R> constructor, D data) {
        R result = constructor.get();
        result.setCode(StatusCode.SUCCESS.getCode());
        result.setMessage(StatusCode.SUCCESS.getErrmsg());
        result.setData(data);
        return result;
    }

    /**
     * Builds a file system error result.
     *
     * @param execution operation name such as {@code read_file}
     * @param reason failure reason
     * @param resultClass result type
     * @param <R> result type
     * @return error result with code 199003
     */
    public static <R> R fsError(String execution, String reason, Class<R> resultClass) {
        return error(StatusCode.SYS_OPERATION_FS_EXECUTION_ERROR, execution, reason, resultClass, null);
    }

    /**
     * Builds a shell error result.
     *
     * @param execution operation name such as {@code execute_cmd}
     * @param reason failure reason
     * @param resultClass result type
     * @param data optional result data
     * @param <R> result type
     * @return error result with code 199004
     */
    public static <R> R shellError(String execution, String reason, Class<R> resultClass, Object data) {
        return error(StatusCode.SYS_OPERATION_SHELL_EXECUTION_ERROR, execution, reason, resultClass, data);
    }

    /**
     * Builds a code execution error result.
     *
     * @param execution operation name such as {@code execute_code}
     * @param reason failure reason
     * @param resultClass result type
     * @param data optional result data
     * @param <R> result type
     * @return error result with code 199005
     */
    public static <R> R codeError(String execution, String reason, Class<R> resultClass, Object data) {
        return error(StatusCode.SYS_OPERATION_CODE_EXECUTION_ERROR, execution, reason, resultClass, data);
    }

    /**
     * Maps a finished command to a shell result. A non-zero exit code stays a success.
     *
     * @param command original command
     * @param cwd original working directory, may be {@code null}
     * @param output command output
     * @param timeoutSeconds effective timeout, used in the timeout message
     * @return shell result
     */
    public static ExecuteCmdResult commandResult(String command, String cwd, CommandOutput output,
            int timeoutSeconds) {
        ExecuteCmdData data = ExecuteCmdData.builder()
                .command(command)
                .cwd(cwd == null ? "." : cwd)
                .stdout(output.stdout())
                .stderr(output.stderr())
                .exitCode(output.timedOut() ? TIMEOUT_EXIT_CODE : output.exitCode())
                .build();
        if (output.timedOut()) {
            return shellError("execute_cmd", timeoutMessage(timeoutSeconds), ExecuteCmdResult.class, data);
        }
        return success(ExecuteCmdResult::new, data);
    }

    /**
     * Returns the standard timeout message.
     *
     * @param timeoutSeconds effective timeout
     * @return message
     */
    public static String timeoutMessage(int timeoutSeconds) {
        return "execution timeout after " + timeoutSeconds + " seconds";
    }

    private static <R> R error(StatusCode status, String execution, String reason, Class<R> resultClass,
            Object data) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("execution", execution);
        args.put("error_msg", reason == null ? "" : reason);
        return BaseResult.buildOperationErrorResult(status, args, resultClass, data);
    }
}
