/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.agents.sandbox.registry.ExternalSandboxes;
import com.openjiuwen.agents.sandbox.spi.Capability;
import com.openjiuwen.agents.sandbox.spi.CommandOutput;
import com.openjiuwen.agents.sandbox.spi.CommandSpec;
import com.openjiuwen.agents.sandbox.spi.ConnectSpec;
import com.openjiuwen.agents.sandbox.spi.SandboxConnector;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorFactory;
import com.openjiuwen.core.sysop.config.ContainerScope;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * End-to-end test for {@link SandboxPythonCodeExecutor} through the core sandbox chain.
 *
 * @since 2026-10-30
 */
class SandboxPythonCodeExecutorCoreChainTest {
    private static final String SANDBOX_TYPE = "studio-dsl-local-test";
    private static final AtomicInteger EXEC_COUNT = new AtomicInteger();
    private static boolean pythonAvailable;

    @BeforeAll
    static void setUp() throws Exception {
        ExternalSandboxes.register(new LocalShellConnectorFactory());
        pythonAvailable = probePython();
    }

    @Test
    void executesWrappedCodeThroughCoreSandboxChain() {
        assumeTrue(pythonAvailable, "python3 not available");
        SandboxSettings settings = SandboxSettings.builder()
                .server("http://local-sandbox:1")
                .sandboxType(SANDBOX_TYPE)
                .launcherType("connect")
                .containerScope(ContainerScope.SYSTEM)
                .extraParams(Map.of(ConnectSpec.SANDBOX_ID, "local-test-1"))
                .timeoutSeconds(30)
                .build();
        PythonExecRequest request = new PythonExecRequest(
                "node-core-chain",
                "def main(args):\n    return {'sum': args['a'] + args['b']}",
                Map.of("a", 20, "b", 22),
                10_000L,
                "python3",
                "tenant-chain",
                "wf-chain",
                null,
                false,
                List.of("PATH"));

        PythonExecResult result = new SandboxPythonCodeExecutor(settings).execute(request);

        assertThat(result.outputs()).containsEntry("sum", 42L);
        assertThat(result.exitCode()).isZero();
        assertThat(EXEC_COUNT).hasPositiveValue();
    }

    private static boolean probePython() {
        try {
            Process process = new ProcessBuilder("python3", "-c", "print(1)").start();
            try (InputStream out = process.getInputStream(); InputStream err = process.getErrorStream()) {
                out.transferTo(java.io.OutputStream.nullOutputStream());
                err.transferTo(java.io.OutputStream.nullOutputStream());
                return process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0;
            }
        } catch (IOException exception) {
            return false;
        } catch (InterruptedException exception) {
            // Test probe: report unavailable without restoring the interrupt flag (G.CON.10).
            return false;
        }
    }

    private static final class LocalShellConnectorFactory implements SandboxConnectorFactory {
        @Override
        public String sandboxType() {
            return SANDBOX_TYPE;
        }

        @Override
        public void validate(ConnectSpec spec) {
            spec.requireString(ConnectSpec.SANDBOX_ID);
        }

        @Override
        public SandboxConnector create(ConnectSpec spec) {
            return new LocalShellConnector();
        }
    }

    private static final class LocalShellConnector implements SandboxConnector {
        private static final int KILL_WAIT_SECONDS = 5;

        @Override
        public Set<Capability> capabilities() {
            return Set.of();
        }

        @Override
        public CompletableFuture<CommandOutput> exec(CommandSpec spec) {
            EXEC_COUNT.incrementAndGet();
            return CompletableFuture.supplyAsync(() -> run(spec));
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
                CompletableFuture<String> stdout = drain(process.getInputStream());
                CompletableFuture<String> stderr = drain(process.getErrorStream());
                boolean finished = process.waitFor(spec.timeoutSeconds(), TimeUnit.SECONDS);
                if (!finished) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly().waitFor(KILL_WAIT_SECONDS, TimeUnit.SECONDS);
                }
                return new CommandOutput(
                        finished ? process.exitValue() : -1,
                        stdout.join(),
                        stderr.join(),
                        !finished);
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            } catch (InterruptedException exception) {
                throw new IllegalStateException("interrupted", exception);
            }
        }

        private static CompletableFuture<String> drain(InputStream stream) {
            return CompletableFuture.supplyAsync(() -> {
                try (InputStream input = stream) {
                    return new String(input.readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException exception) {
                    throw new UncheckedIOException(exception);
                }
            });
        }
    }
}
