/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Executes only entry points declared in {@link ExecutableCatalog}. */
public final class ExternalScriptRunner {
    private static final Duration SHORT_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration LONG_TIMEOUT = Duration.ofMinutes(30);
    private static final int MAX_CAPTURE_BYTES = 1024 * 1024;

    private final ExecutableCatalog catalog;
    private final ExternalRuntimeProbe runtimes;

    public ExternalScriptRunner() {
        this(new ExecutableCatalog(), new ExternalRuntimeProbe());
    }

    public ExternalScriptRunner(ExecutableCatalog catalog, ExternalRuntimeProbe runtimes) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.runtimes = Objects.requireNonNull(runtimes, "runtimes");
    }

    /** Run an allow-listed script and capture its output. */
    public ScriptResult run(String executableId, String entryPath, List<String> arguments, Path workspaceRoot,
            Duration timeout, Map<String, String> environmentOverrides) throws IOException {
        ExecutableCatalog.EntryPoint entry = catalog.resolve(executableId, entryPath);
        ProcessBuilder builder = processBuilder(entry, arguments, workspaceRoot, environmentOverrides);
        Process process = builder.start();
        CompletableFuture<CapturedOutput> stdout = readAsync(process.getInputStream());
        CompletableFuture<CapturedOutput> stderr = readAsync(process.getErrorStream());
        Duration effectiveTimeout = timeout == null ? defaultTimeout(entry.descriptor()) : timeout;
        boolean completed;
        try {
            completed = process.waitFor(effectiveTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            terminateTree(process);
            throw new IOException("Script execution interrupted", e);
        }
        if (!completed) {
            terminateTree(process);
        }
        CapturedOutput capturedStdout = stdout.join();
        CapturedOutput capturedStderr = stderr.join();
        return new ScriptResult(completed ? process.exitValue() : -1, capturedStdout.text(), capturedStderr.text(),
                !completed, capturedStdout.truncated(), capturedStderr.truncated());
    }

    /** Start an allow-listed long-running script and return lifecycle control to the caller. */
    public ManagedProcess startManaged(String executableId, String entryPath, List<String> arguments,
            Path workspaceRoot, Map<String, String> environmentOverrides) throws IOException {
        ExecutableCatalog.EntryPoint entry = catalog.resolve(executableId, entryPath);
        Process process = processBuilder(entry, arguments, workspaceRoot, environmentOverrides).start();
        return new ManagedProcess(process);
    }

    private ProcessBuilder processBuilder(ExecutableCatalog.EntryPoint entry, List<String> arguments,
            Path workspaceRoot, Map<String, String> environmentOverrides) throws IOException {
        Objects.requireNonNull(arguments, "arguments");
        Objects.requireNonNull(workspaceRoot, "workspaceRoot");
        Objects.requireNonNull(environmentOverrides, "environmentOverrides");
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path script = root.resolve(entry.path()).normalize();
        if (!script.startsWith(root) || !Files.isRegularFile(script, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(script)) {
            throw new IOException("Installed script is missing or unsafe: " + entry.path());
        }
        Path realRoot = root.toRealPath();
        Path realScript = script.toRealPath();
        if (!realScript.startsWith(realRoot)) {
            throw new IOException("Installed script escapes its runtime root: " + entry.path());
        }

        List<String> command = new ArrayList<>();
        command.add(runtimeCommand(entry.descriptor().runtime()));
        command.add(realScript.toString());
        command.addAll(arguments);
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(realScript.getParent().toFile());
        for (Map.Entry<String, String> environment : environmentOverrides.entrySet()) {
            if (environment.getKey() == null || environment.getValue() == null) {
                throw new IllegalArgumentException("Environment overrides must not contain nulls");
            }
            builder.environment().put(environment.getKey(), environment.getValue());
        }
        return builder;
    }

    private String runtimeCommand(ExecutableCatalog.RuntimeKind runtime) {
        return switch (runtime) {
            case PYTHON -> runtimes.resolvePythonExecutable();
            case NODE -> runtimes.resolveNodeExecutable();
            case BASH -> "bash";
        };
    }

    private static Duration defaultTimeout(ExecutableCatalog.Descriptor descriptor) {
        return descriptor.timeout() == ExecutableCatalog.TimeoutKind.LONG ? LONG_TIMEOUT : SHORT_TIMEOUT;
    }

    private static CompletableFuture<CapturedOutput> readAsync(InputStream input) {
        return CompletableFuture.supplyAsync(() -> {
            try (input) {
                ByteArrayOutputStream captured = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int read;
                boolean truncated = false;
                while ((read = input.read(buffer)) >= 0) {
                    int remaining = MAX_CAPTURE_BYTES - captured.size();
                    if (remaining > 0) {
                        captured.write(buffer, 0, Math.min(read, remaining));
                    }
                    truncated |= read > remaining;
                }
                String text = captured.toString(StandardCharsets.UTF_8);
                return new CapturedOutput(truncated ? text + "\n[output truncated]" : text, truncated);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to capture script output", e);
            }
        });
    }

    private static void terminateTree(Process process) {
        List<ProcessHandle> descendants = new java.util.ArrayList<>(process.descendants().toList());
        java.util.Collections.reverse(descendants);
        descendants.forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                descendants.stream().filter(ProcessHandle::isAlive)
                        .forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            descendants.stream().filter(ProcessHandle::isAlive)
                    .forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }

    public record ScriptResult(int exitCode, String stdout, String stderr, boolean timedOut,
            boolean stdoutTruncated, boolean stderrTruncated) {
    }

    private record CapturedOutput(String text, boolean truncated) { }

    /** Lifecycle wrapper for a long-running bridge or watcher. */
    public static final class ManagedProcess implements AutoCloseable {
        private final Process process;

        private ManagedProcess(Process process) {
            this.process = process;
        }

        public ProcessHandle handle() {
            return process.toHandle();
        }

        public InputStream stdout() {
            return process.getInputStream();
        }

        public InputStream stderr() {
            return process.getErrorStream();
        }

        @Override
        public void close() {
            if (!process.isAlive()) {
                return;
            }
            terminateTree(process);
        }
    }
}
