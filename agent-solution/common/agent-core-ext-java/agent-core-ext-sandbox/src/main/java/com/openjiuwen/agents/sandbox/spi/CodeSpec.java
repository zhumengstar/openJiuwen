/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.spi;

import java.util.Map;

/**
 * Source code to run inside the sandbox.
 *
 * @param code source text, never blank
 * @param language language name such as {@code python} or {@code javascript}
 * @param timeoutSeconds maximum runtime in seconds, always positive
 * @param env extra environment variables, never {@code null}
 * @param cwd working directory, or {@code null} for the sandbox default
 * @since 0.1.3
 */
public record CodeSpec(String code, String language, int timeoutSeconds, Map<String, String> env, String cwd) {
    /**
     * Normalizes the environment to an immutable map and a blank or {@code "."} working directory to
     * {@code null}.
     *
     * @param code source text
     * @param language language name
     * @param timeoutSeconds maximum runtime in seconds
     * @param env extra environment variables or {@code null}
     * @param cwd working directory or {@code null} for the sandbox default
     */
    public CodeSpec {
        env = env == null ? Map.of() : Map.copyOf(env);
        cwd = cwd == null || cwd.isBlank() || ".".equals(cwd) ? null : cwd;
    }
}
