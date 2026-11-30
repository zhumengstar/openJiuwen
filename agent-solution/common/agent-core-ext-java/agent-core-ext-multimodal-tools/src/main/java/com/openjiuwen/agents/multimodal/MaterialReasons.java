/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal;

/**
 * Structured failure reasons surfaced by the multimodal observation tools.
 *
 * <p>The constants refine tool errors without allocating new numeric error codes;
 * they travel in the tool output data and as a prefix of the error message.</p>
 *
 * @since 0.1.3
 */
public final class MaterialReasons {
    /** Request content violates the tool contract, for example an out-of-bounds region. */
    public static final String CONTENT_INVALID = "CONTENT_INVALID";

    /** A size, byte or pixel budget was exceeded. */
    public static final String CONTENT_LIMIT_EXCEEDED = "CONTENT_LIMIT_EXCEEDED";

    /** The image source could not be loaded, downloaded or decoded. */
    public static final String IMAGE_LOAD_FAILED = "IMAGE_LOAD_FAILED";

    /** Loading succeeded but a processing step failed. */
    public static final String IMAGE_PROCESS_FAILED = "IMAGE_PROCESS_FAILED";

    /** The referenced asset or attachment could not be resolved. */
    public static final String SOURCE_UNRESOLVED = "SOURCE_UNRESOLVED";

    /** The desktop or browser backend is unavailable, for example a headless environment. */
    public static final String ENVIRONMENT_UNAVAILABLE = "ENVIRONMENT_UNAVAILABLE";

    /** The connection or session was closed while the operation was pending. */
    public static final String SESSION_CLOSED = "SESSION_CLOSED";

    /** The file is corrupted or not a supported document container. */
    public static final String FILE_INVALID = "FILE_INVALID";

    /** The file is encrypted or password protected; decryption is out of scope. */
    public static final String FILE_ENCRYPTED = "FILE_ENCRYPTED";

    /** The document format is not supported by this tool track. */
    public static final String FORMAT_UNSUPPORTED = "FORMAT_UNSUPPORTED";

    /** The operation is not provided in this delivery phase; the required track is named. */
    public static final String OPERATION_UNSUPPORTED = "OPERATION_UNSUPPORTED";

    /** Optimistic version check failed; expected and actual digests are reported. */
    public static final String VERSION_CONFLICT = "VERSION_CONFLICT";

    /** A full-scope calculation could not cover every relevant record. */
    public static final String CALCULATION_INCOMPLETE = "CALCULATION_INCOMPLETE";

    /** A formula function or external link cannot be evaluated by the built-in engine. */
    public static final String FORMULA_UNSUPPORTED = "FORMULA_UNSUPPORTED";

    /**
     * Reason constant holder; instantiation is not meaningful.
     */
    private MaterialReasons() {
    }
}
