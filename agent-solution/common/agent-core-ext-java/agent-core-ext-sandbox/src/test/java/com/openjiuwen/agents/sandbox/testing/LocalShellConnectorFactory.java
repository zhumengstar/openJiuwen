/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.testing;

import com.openjiuwen.agents.sandbox.spi.Capability;
import com.openjiuwen.agents.sandbox.spi.CommandOutput;
import com.openjiuwen.agents.sandbox.spi.CommandSpec;
import com.openjiuwen.agents.sandbox.spi.ConnectSpec;
import com.openjiuwen.agents.sandbox.spi.SandboxConnector;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorException;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorFactory;
import com.openjiuwen.agents.sandbox.support.SandboxExecutors;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Test connector that only implements {@code exec} by running {@code sh -c} on the local machine, so every other
 * capability goes through the shell fallback. Registered through {@code META-INF/services} in test resources.
 *
 * @since 0.1.3
 */
public final class LocalShellConnectorFactory implements SandboxConnectorFactory {
    /** Sandbox type of the local test connector. */
    public static final String SANDBOX_TYPE = "local-sh";

    /** Number of commands run by all local connectors, for assertions on fallback behavior. */
    public static final AtomicInteger EXEC_COUNT = new AtomicInteger();

    private static final int KILL_WAIT_SECONDS = 5;

    @Override
    public String sandboxType() {
        return SANDBOX_TYPE;
    }

    @Override
    public SandboxConnector create(ConnectSpec spec) {
        return new LocalShellConnector();
    }

    /**
     * Connector that runs commands with the local {@code sh}.
     */
    public static final class LocalShellConnector implements SandboxConnector {
        @Override
        public Set<Capability> capabilities() {
            return Set.of();
        }

        @Override
        public CompletableFuture<CommandOutput> exec(CommandSpec spec) {
            EXEC_COUNT.incrementAndGet();
            return CompletableFuture.supplyAsync(() -> run(spec), SandboxExecutors.io());
        }

        private static CommandOutput run(CommandSpec spec) {
            try {
                ProcessBuilder builder = new ProcessBuilder("sh", "-c", spec.command());
                if (spec.cwd() != null) {
                    builder.directory(new File(spec.cwd()));
                }
                builder.environment().putAll(spec.env());
                Process process = builder.start();
                process.getOutputStream().close();
                // Drain both streams while the process runs so it never blocks on a full pipe.
                CompletableFuture<String> stdout = drain(process.getInputStream());
                CompletableFuture<String> stderr = drain(process.getErrorStream());
                boolean isFinished = process.waitFor(spec.timeoutSeconds(), TimeUnit.SECONDS);
                if (!isFinished) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly().waitFor(KILL_WAIT_SECONDS, TimeUnit.SECONDS);
                }
                return new CommandOutput(isFinished ? process.exitValue() : -1, stdout.join(), stderr.join(),
                        !isFinished);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            } catch (InterruptedException ex) {
                throw new SandboxConnectorException(SandboxConnectorException.Kind.UNAVAILABLE, "interrupted", ex);
            }
        }

        private static CompletableFuture<String> drain(InputStream stream) {
            return CompletableFuture.supplyAsync(() -> {
                try (InputStream input = stream) {
                    return new String(input.readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            });
        }
    }
}
