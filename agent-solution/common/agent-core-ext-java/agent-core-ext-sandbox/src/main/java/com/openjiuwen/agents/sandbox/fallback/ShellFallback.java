/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.fallback;

import com.openjiuwen.agents.sandbox.spi.CodeSpec;
import com.openjiuwen.agents.sandbox.spi.CommandOutput;
import com.openjiuwen.agents.sandbox.spi.CommandSpec;
import com.openjiuwen.agents.sandbox.spi.FileEntry;
import com.openjiuwen.agents.sandbox.spi.SandboxConnector;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorException;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorException.Kind;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Emulates optional capabilities through {@link SandboxConnector#exec(CommandSpec)} only.
 *
 * <p>Requires {@code sh}, {@code base64}, {@code mkdir}, {@code dirname} and GNU {@code find} (for
 * {@code -printf}) in the sandbox. A missing command (exit code 127 or an unknown {@code find} option) is
 * reported as {@link Kind#UNSUPPORTED} so the integrator knows which capability to implement natively.
 * Stateless and thread-safe.</p>
 *
 * @since 0.1.3
 */
public final class ShellFallback {
    /** Raw bytes per write command; the base64 text stays well below the single argument limit. */
    public static final int WRITE_CHUNK_BYTES = 48 * 1024;

    private static final int COMMAND_NOT_FOUND = 127;

    private static final String FIND_FORMAT = " -printf '%y\\t%s\\t%T@\\t%p\\n'";

    private static final Map<String, String> DEFAULT_INTERPRETERS = Map.of(
            "python", "python3",
            "javascript", "node",
            "bash", "bash",
            "shell", "bash",
            "sh", "sh");

    private static final Map<String, String> EXTENSIONS = Map.of(
            "python", ".py",
            "javascript", ".js",
            "bash", ".sh",
            "shell", ".sh",
            "sh", ".sh");

    private ShellFallback() {
    }

    /**
     * Reads a whole file through {@code base64}.
     *
     * @param connector connector to run commands on
     * @param path absolute file path
     * @param timeoutSeconds command timeout
     * @return file content
     */
    public static CompletableFuture<byte[]> readFile(SandboxConnector connector, String path, int timeoutSeconds) {
        return run(connector, "base64 < " + ShellQuote.quote(path), timeoutSeconds, "read " + path)
                .thenApply(output -> Base64.getMimeDecoder().decode(output.stdout()));
    }

    /**
     * Writes a file in {@link #WRITE_CHUNK_BYTES} pieces, creating parent directories first. When a later piece
     * fails the file may be partially written; the failure message says so.
     *
     * @param connector connector to run commands on
     * @param path absolute file path
     * @param content bytes to write
     * @param append whether to append instead of replacing
     * @param timeoutSeconds timeout of each command
     * @return completion signal
     */
    public static CompletableFuture<Void> writeFile(SandboxConnector connector, String path, byte[] content,
            boolean append, int timeoutSeconds) {
        byte[] data = content == null ? new byte[0] : content;
        CompletableFuture<Void> chain = makeParentDirs(connector, path, timeoutSeconds);
        if (data.length == 0) {
            String command = append ? ": >> " + ShellQuote.quote(path) : ": > " + ShellQuote.quote(path);
            return chain.thenCompose(ignored -> run(connector, command, timeoutSeconds, "write " + path))
                    .thenApply(ignored -> null);
        }
        for (int offset = 0; offset < data.length; offset += WRITE_CHUNK_BYTES) {
            byte[] piece = Arrays.copyOfRange(data, offset, Math.min(data.length, offset + WRITE_CHUNK_BYTES));
            String redirect = offset == 0 && !append ? " > " : " >> ";
            String command = "printf '%s' " + ShellQuote.quote(Base64.getEncoder().encodeToString(piece))
                    + " | base64 -d" + redirect + ShellQuote.quote(path);
            String operation = offset == 0 ? "write " + path : "write " + path + " (file may be partially written)";
            chain = chain.thenCompose(ignored -> run(connector, command, timeoutSeconds, operation))
                    .thenApply(ignored -> null);
        }
        return chain;
    }

    /**
     * Creates the parent directories of a path.
     *
     * @param connector connector to run commands on
     * @param path absolute file path
     * @param timeoutSeconds command timeout
     * @return completion signal
     */
    public static CompletableFuture<Void> makeParentDirs(SandboxConnector connector, String path,
            int timeoutSeconds) {
        return run(connector, "mkdir -p \"$(dirname -- " + ShellQuote.quote(path) + ")\"", timeoutSeconds,
                "create parent directories of " + path).thenApply(ignored -> null);
    }

    /**
     * Tests whether a path exists.
     *
     * @param connector connector to run commands on
     * @param path absolute path
     * @param timeoutSeconds command timeout
     * @return {@code true} when the path exists
     */
    public static CompletableFuture<Boolean> exists(SandboxConnector connector, String path, int timeoutSeconds) {
        return connector.exec(CommandSpec.of("test -e " + ShellQuote.quote(path), timeoutSeconds))
                .thenApply(output -> output.exitCode() == 0);
    }

    /**
     * Changes the permissions of a path.
     *
     * @param connector connector to run commands on
     * @param path absolute path
     * @param permissions mode accepted by {@code chmod}, for example {@code 644}
     * @param timeoutSeconds command timeout
     * @return completion signal
     */
    public static CompletableFuture<Void> chmod(SandboxConnector connector, String path, String permissions,
            int timeoutSeconds) {
        String command = "chmod " + ShellQuote.quote(permissions) + " " + ShellQuote.quote(path);
        return run(connector, command, timeoutSeconds, "chmod " + path).thenApply(ignored -> null);
    }

    /**
     * Lists the entries below a directory through {@code find}.
     *
     * @param connector connector to run commands on
     * @param path absolute directory path
     * @param depth maximum depth, non-positive for unlimited
     * @param timeoutSeconds command timeout
     * @return entries, excluding the directory itself
     */
    public static CompletableFuture<List<FileEntry>> listDir(SandboxConnector connector, String path, int depth,
            int timeoutSeconds) {
        String maxDepth = depth > 0 ? " -maxdepth " + depth : "";
        String command = "find " + ShellQuote.quote(path) + " -mindepth 1" + maxDepth + FIND_FORMAT;
        return run(connector, command, timeoutSeconds, "list " + path)
                .thenApply(output -> parseFindOutput(output.stdout()));
    }

    /**
     * Lists every regular file below a directory through {@code find}.
     *
     * @param connector connector to run commands on
     * @param root absolute directory path
     * @param timeoutSeconds command timeout
     * @return regular files
     */
    public static CompletableFuture<List<FileEntry>> listFilesRecursively(SandboxConnector connector, String root,
            int timeoutSeconds) {
        String command = "find " + ShellQuote.quote(root) + " -type f" + FIND_FORMAT;
        return run(connector, command, timeoutSeconds, "search " + root)
                .thenApply(output -> parseFindOutput(output.stdout()));
    }

    /**
     * Writes source code to a temporary file and returns the command that runs and then deletes it.
     *
     * @param connector connector to run commands on
     * @param spec code specification
     * @param interpreters language to interpreter overrides, may be empty
     * @return command to run, honoring the code timeout, directory and environment
     */
    public static CompletableFuture<CommandSpec> prepareCode(SandboxConnector connector, CodeSpec spec,
            Map<String, String> interpreters) {
        String language = spec.language() == null ? "python" : spec.language().toLowerCase(Locale.ROOT);
        Optional<String> interpreter = Optional.ofNullable(interpreters.get(language))
                .or(() -> Optional.ofNullable(DEFAULT_INTERPRETERS.get(language)));
        if (interpreter.isEmpty()) {
            return CompletableFuture.failedFuture(new SandboxConnectorException(Kind.BAD_REQUEST,
                    "language '" + language + "' is not supported; configure extra_params.interpreters"));
        }
        String file = "/tmp/ojw-code-" + UUID.randomUUID() + EXTENSIONS.getOrDefault(language, "");
        String quoted = ShellQuote.quote(file);
        String command = interpreter.get() + " " + quoted + "; rc=$?; rm -f " + quoted + "; exit $rc";
        return writeFile(connector, file, spec.code().getBytes(StandardCharsets.UTF_8), false, spec.timeoutSeconds())
                .thenApply(ignored -> new CommandSpec(command, spec.cwd(), spec.timeoutSeconds(), spec.env()));
    }

    /**
     * Runs a command and fails unless it exits with code 0.
     *
     * @param connector connector to run commands on
     * @param command shell command
     * @param timeoutSeconds command timeout
     * @param operation description used in failure messages
     * @return successful output
     */
    public static CompletableFuture<CommandOutput> run(SandboxConnector connector, String command,
            int timeoutSeconds, String operation) {
        return connector.exec(CommandSpec.of(command, timeoutSeconds)).thenApply(output -> check(output, operation));
    }

    static List<FileEntry> parseFindOutput(String stdout) {
        List<FileEntry> entries = new ArrayList<>();
        for (String line : stdout.split("\n")) {
            String[] fields = line.split("\t", 4);
            if (fields.length < 4) {
                continue;
            }
            boolean directory = "d".equals(fields[0]);
            entries.add(new FileEntry(fields[3], FileEntry.nameOf(fields[3]), directory,
                    directory ? 0L : parseLong(fields[1]), epochToInstant(fields[2])));
        }
        return entries;
    }

    private static CommandOutput check(CommandOutput output, String operation) {
        if (output.timedOut()) {
            throw new SandboxConnectorException(Kind.TIMEOUT, operation + " timed out");
        }
        if (output.exitCode() == 0) {
            return output;
        }
        String detail = output.stderr().isBlank() ? output.stdout().trim() : output.stderr().trim();
        if (output.exitCode() == COMMAND_NOT_FOUND || detail.contains("-printf")) {
            throw new SandboxConnectorException(Kind.UNSUPPORTED, operation + " needs a command missing in the "
                    + "sandbox (" + detail + "); declare the matching capability in the connector");
        }
        throw new SandboxConnectorException(Kind.BAD_REQUEST, operation + " failed with exit code "
                + output.exitCode() + ": " + detail);
    }

    private static long parseLong(String text) {
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private static String epochToInstant(String text) {
        try {
            BigDecimal seconds = new BigDecimal(text.trim());
            long whole = seconds.longValue();
            long nanos = seconds.subtract(BigDecimal.valueOf(whole)).movePointRight(9).longValue();
            return Instant.ofEpochSecond(whole, nanos).toString();
        } catch (NumberFormatException | ArithmeticException ex) {
            return "";
        }
    }
}
