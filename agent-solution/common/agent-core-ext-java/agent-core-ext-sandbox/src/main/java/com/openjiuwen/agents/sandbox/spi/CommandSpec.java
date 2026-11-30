/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.spi;

import java.util.Map;

/**
 * One shell command to run inside the sandbox with POSIX {@code sh} semantics.
 *
 * @param command shell text, never blank
 * @param cwd working directory, or {@code null} for the sandbox default
 * @param timeoutSeconds maximum runtime in seconds, always positive
 * @param env extra environment variables, never {@code null}
 * @since 0.1.3
 */
public record CommandSpec(String command, String cwd, int timeoutSeconds, Map<String, String> env) {
    /**
     * Normalizes the environment to an immutable map and a blank or {@code "."} working directory to
     * {@code null}.
     *
     * @param command shell text
     * @param cwd working directory or {@code null} for the sandbox default
     * @param timeoutSeconds maximum runtime in seconds
     * @param env extra environment variables or {@code null}
     */
    public CommandSpec {
        cwd = cwd == null || cwd.isBlank() || ".".equals(cwd) ? null : cwd;
        env = env == null ? Map.of() : Map.copyOf(env);
    }

    /**
     * Creates a command that runs in the default directory without extra environment.
     *
     * @param command shell text
     * @param timeoutSeconds maximum runtime in seconds
     * @return command specification
     */
    public static CommandSpec of(String command, int timeoutSeconds) {
        return new CommandSpec(command, null, timeoutSeconds, Map.of());
    }
}
