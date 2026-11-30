/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.support;

import com.openjiuwen.agents.sandbox.spi.CommandOutput;
import com.openjiuwen.agents.sandbox.spi.OutputChunk;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorException;

import java.util.ArrayList;
import java.util.List;

/**
 * Conversions between whole command outputs and output chunk sequences.
 *
 * @since 0.1.3
 */
public final class Outputs {
    private Outputs() {
    }

    /**
     * Folds a chunk sequence into one output.
     *
     * <p>{@link OutputChunk.Kind#RESULT} text joins standard output. An {@link OutputChunk.Kind#ERROR} chunk with
     * an exit code is a business failure; without an exit code the process could not run and the method throws.</p>
     *
     * @param chunks chunks in arrival order
     * @param timedOut whether the producer detected a timeout
     * @return folded output
     * @throws SandboxConnectorException with {@link SandboxConnectorException.Kind#UNAVAILABLE} when the process
     *     could not run
     */
    public static CommandOutput aggregate(List<OutputChunk> chunks, boolean timedOut) {
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Integer exitCode = null;
        for (OutputChunk chunk : chunks) {
            switch (chunk.kind()) {
                case STDOUT, RESULT -> stdout.append(chunk.text());
                case STDERR -> stderr.append(chunk.text());
                case ERROR -> {
                    if (chunk.exitCode() == null && !timedOut) {
                        throw new SandboxConnectorException(SandboxConnectorException.Kind.UNAVAILABLE,
                                "execution could not start: " + chunk.text());
                    }
                    exitCode = chunk.exitCode() == null ? -1 : chunk.exitCode();
                }
                case COMPLETE -> exitCode = exitCode == null && chunk.exitCode() != null ? chunk.exitCode() : exitCode;
                default -> {
                    // INIT carries no output.
                    continue;
                }
            }
        }
        return new CommandOutput(exitCode == null ? 0 : exitCode, stdout.toString(), stderr.toString(), timedOut);
    }

    /**
     * Splits a whole output into line chunks: standard output lines, then standard error lines, then the
     * completion chunk.
     *
     * @param output finished command output
     * @return chunks
     */
    public static List<OutputChunk> splitLines(CommandOutput output) {
        List<OutputChunk> chunks = new ArrayList<>();
        addLines(chunks, output.stdout(), OutputChunk.Kind.STDOUT);
        addLines(chunks, output.stderr(), OutputChunk.Kind.STDERR);
        chunks.add(OutputChunk.complete(output.exitCode()));
        return chunks;
    }

    private static void addLines(List<OutputChunk> chunks, String text, OutputChunk.Kind kind) {
        int start = 0;
        while (start < text.length()) {
            int end = text.indexOf('\n', start);
            int next = end < 0 ? text.length() : end + 1;
            chunks.add(new OutputChunk(kind, text.substring(start, next), null));
            start = next;
        }
    }
}
