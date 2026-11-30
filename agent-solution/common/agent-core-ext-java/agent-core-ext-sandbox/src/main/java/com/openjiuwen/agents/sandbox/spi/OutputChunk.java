/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.spi;

/**
 * One piece of streamed command or code output.
 *
 * @param kind chunk kind
 * @param text textual payload, never {@code null}
 * @param exitCode exit code carried by {@link Kind#ERROR} and {@link Kind#COMPLETE} chunks, otherwise {@code null}
 * @since 0.1.3
 */
public record OutputChunk(Kind kind, String text, Integer exitCode) {
    /**
     * Normalizes a missing payload to an empty string.
     *
     * @param kind chunk kind
     * @param text textual payload
     * @param exitCode exit code or {@code null}
     */
    public OutputChunk {
        text = text == null ? "" : text;
    }

    /**
     * Creates a standard output chunk.
     *
     * @param text output text
     * @return chunk
     */
    public static OutputChunk stdout(String text) {
        return new OutputChunk(Kind.STDOUT, text, null);
    }

    /**
     * Creates a standard error chunk.
     *
     * @param text output text
     * @return chunk
     */
    public static OutputChunk stderr(String text) {
        return new OutputChunk(Kind.STDERR, text, null);
    }

    /**
     * Creates the terminal chunk of a stream.
     *
     * @param exitCode final exit code
     * @return chunk
     */
    public static OutputChunk complete(int exitCode) {
        return new OutputChunk(Kind.COMPLETE, "", exitCode);
    }

    /**
     * Chunk kinds.
     *
     * @since 0.1.3
     */
    public enum Kind {
        /** The command has started; later failures must not trigger a retry. */
        INIT,

        /** Standard output text. */
        STDOUT,

        /** Standard error text. */
        STDERR,

        /** Rich result of a code cell, rendered as plain text. */
        RESULT,

        /** Execution error; carries the exit code when the process ran. */
        ERROR,

        /** End of the stream; carries the final exit code. */
        COMPLETE
    }
}
