/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.spi;

import com.openjiuwen.agents.sandbox.support.Publishers;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;

/**
 * Adapter to one already-running sandbox. Instances are shared by the shell, fs and code providers of the
 * same sandbox and must be thread-safe.
 *
 * <p>Only {@link #exec(CommandSpec)} is mandatory. Optional methods are invoked only when the matching
 * {@link Capability} is returned by {@link #capabilities()}; undeclared capabilities are emulated by the
 * framework through {@code exec}. Failures are reported as {@link SandboxConnectorException}, either thrown
 * or as an exceptionally completed future.</p>
 *
 * @since 0.1.3
 */
public interface SandboxConnector extends AutoCloseable {
    /**
     * Declares the optional capabilities implemented natively.
     *
     * @return declared capabilities, empty when only {@code exec} is implemented
     */
    Set<Capability> capabilities();

    /**
     * Runs a command to completion.
     *
     * @param spec command specification
     * @return command output; a non-zero exit code completes normally
     */
    CompletableFuture<CommandOutput> exec(CommandSpec spec);

    /**
     * Runs a command and streams its output. Called only when {@link Capability#EXEC_STREAM} is declared.
     * The default implementation emits the output of {@link #exec(CommandSpec)} once it finishes.
     *
     * @param spec command specification
     * @return output chunks terminated by a {@link OutputChunk.Kind#COMPLETE} chunk
     */
    default Flow.Publisher<OutputChunk> execStream(CommandSpec spec) {
        return Publishers.fromFuture(exec(spec).thenApply(output -> {
            List<OutputChunk> chunks = new ArrayList<>();
            if (!output.stdout().isEmpty()) {
                chunks.add(OutputChunk.stdout(output.stdout()));
            }
            if (!output.stderr().isEmpty()) {
                chunks.add(OutputChunk.stderr(output.stderr()));
            }
            chunks.add(OutputChunk.complete(output.exitCode()));
            return chunks;
        }));
    }

    /**
     * Starts a detached command. Called only when {@link Capability#EXEC_BACKGROUND} is declared.
     *
     * @param spec command specification
     * @return identifier of the background task as reported by the sandbox
     */
    default CompletableFuture<String> execBackground(CommandSpec spec) {
        return unsupported(Capability.EXEC_BACKGROUND);
    }

    /**
     * Reads a whole file. Called only when {@link Capability#READ_FILE} is declared.
     *
     * @param path absolute path inside the sandbox
     * @return file content
     */
    default CompletableFuture<byte[]> readFile(String path) {
        return unsupported(Capability.READ_FILE);
    }

    /**
     * Writes or appends a file, creating it when missing. Called only when {@link Capability#WRITE_FILE} is
     * declared.
     *
     * @param path absolute path inside the sandbox
     * @param content bytes to write
     * @param append whether to append instead of replacing the content
     * @return completion signal
     */
    default CompletableFuture<Void> writeFile(String path, byte[] content, boolean append) {
        return unsupported(Capability.WRITE_FILE);
    }

    /**
     * Lists the entries below a directory, excluding the directory itself. Called only when
     * {@link Capability#LIST_DIR} is declared.
     *
     * @param path absolute directory path inside the sandbox
     * @param depth maximum depth, {@code 1} for direct children, non-positive for unlimited
     * @return entries in any order
     */
    default CompletableFuture<List<FileEntry>> listDir(String path, int depth) {
        return unsupported(Capability.LIST_DIR);
    }

    /**
     * Searches regular files below a directory. Called only when {@link Capability#SEARCH} is declared.
     *
     * @param root absolute directory path inside the sandbox
     * @param glob glob pattern matched against the relative path or the file name
     * @return matching files in any order
     */
    default CompletableFuture<List<FileEntry>> search(String root, String glob) {
        return unsupported(Capability.SEARCH);
    }

    /**
     * Runs source code through a native interpreter. Called only when {@link Capability#RUN_CODE} is declared.
     *
     * @param spec code specification
     * @return output chunks terminated by a {@link OutputChunk.Kind#COMPLETE} or {@link OutputChunk.Kind#ERROR}
     *     chunk
     */
    default Flow.Publisher<OutputChunk> runCode(CodeSpec spec) {
        return Publishers.failed(unsupportedError(Capability.RUN_CODE));
    }

    /**
     * Releases connections held by the connector. The default implementation holds nothing.
     */
    @Override
    default void close() {
        // Nothing to release by default.
    }

    /**
     * Builds the failed future returned by default implementations of optional capabilities.
     *
     * @param capability capability that is not implemented
     * @param <T> result type
     * @return future failed with {@link SandboxConnectorException.Kind#UNSUPPORTED}
     */
    private static <T> CompletableFuture<T> unsupported(Capability capability) {
        return CompletableFuture.failedFuture(unsupportedError(capability));
    }

    /**
     * Builds the failure reported for an optional capability that is not implemented.
     *
     * @param capability capability that is not implemented
     * @return exception of kind {@link SandboxConnectorException.Kind#UNSUPPORTED}
     */
    private static SandboxConnectorException unsupportedError(Capability capability) {
        return new SandboxConnectorException(SandboxConnectorException.Kind.UNSUPPORTED,
                "capability " + capability + " is not implemented by this connector");
    }
}
