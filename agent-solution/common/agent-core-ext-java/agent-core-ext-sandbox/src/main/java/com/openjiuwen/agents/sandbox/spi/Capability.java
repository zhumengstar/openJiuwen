/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.spi;

/**
 * Optional connector capabilities. Command execution is always required and therefore not listed.
 *
 * <p>Only declared capabilities take the native path; undeclared ones are emulated through command
 * execution. A declared capability that fails is reported as an error and never falls back.</p>
 *
 * @since 0.1.3
 */
public enum Capability {
    /** Incremental command output. */
    EXEC_STREAM,

    /** Detached command execution. */
    EXEC_BACKGROUND,

    /** Reading a file as raw bytes. */
    READ_FILE,

    /** Writing or appending raw bytes to a file. */
    WRITE_FILE,

    /** Listing a directory tree. */
    LIST_DIR,

    /** Searching files by glob pattern. */
    SEARCH,

    /** Running source code through a native code interpreter. */
    RUN_CODE
}
