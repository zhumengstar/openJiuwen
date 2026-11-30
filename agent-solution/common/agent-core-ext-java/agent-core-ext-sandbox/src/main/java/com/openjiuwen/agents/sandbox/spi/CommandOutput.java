/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.spi;

/**
 * Result of one finished command. A non-zero exit code is a business result, not an error.
 *
 * @param exitCode process exit code
 * @param stdout captured standard output, never {@code null}
 * @param stderr captured standard error, never {@code null}
 * @param timedOut whether the sandbox terminated the command because it exceeded its timeout
 * @since 0.1.3
 */
public record CommandOutput(int exitCode, String stdout, String stderr, boolean timedOut) {
    /**
     * Normalizes missing output to empty strings.
     *
     * @param exitCode process exit code
     * @param stdout captured standard output
     * @param stderr captured standard error
     * @param timedOut whether the command timed out
     */
    public CommandOutput {
        stdout = stdout == null ? "" : stdout;
        stderr = stderr == null ? "" : stderr;
    }
}
