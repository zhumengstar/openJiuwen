package com.openjiuwen.swarm.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExternalScriptRunnerTest {
    private static final String PYTHON_ID = "synthetic-python-script";
    private static final String PYTHON_ENTRY = "agent/runtime/jiuwenbox_server.py";
    private static final String NODE_ID = "synthetic-node-script";
    private static final String NODE_ENTRY = "agent/workspace/scripts/validate-evidence-plan.js";

    @TempDir
    Path workspace;

    @Test
    void run_usesAllowListArgumentsEnvironmentAndCapturesBothStreams() throws IOException {
        assumeInterpreterExecutable("/bin/bash");
        writeScript(PYTHON_ENTRY, "printf 'out:%s:%s\\n' \"$1\" \"$TOKEN\"\nprintf 'err\\n' >&2\nexit 7\n");
        ExternalScriptRunner runner = runner(Map.of("JIUWENSWARM_PYTHON", "/bin/bash"));

        ExternalScriptRunner.ScriptResult result = runner.run(
                PYTHON_ID, PYTHON_ENTRY, List.of("hello world"), workspace,
                Duration.ofSeconds(2), Map.of("TOKEN", "test-value"));

        assertThat(result.exitCode()).isEqualTo(7);
        assertThat(result.stdout()).isEqualTo("out:hello world:test-value\n");
        assertThat(result.stderr()).isEqualTo("err\n");
        assertThat(result.timedOut()).isFalse();
    }

    @Test
    void run_whenTimeoutExpires_terminatesProcessAndReportsTimeout() throws IOException {
        assumeInterpreterExecutable("/bin/bash");
        writeScript(PYTHON_ENTRY, "sleep 10\n");
        ExternalScriptRunner.ScriptResult result = runner(Map.of("JIUWENSWARM_PYTHON", "/bin/bash"))
                .run(PYTHON_ID, PYTHON_ENTRY, List.of(), workspace,
                        Duration.ofMillis(50), Map.of());

        assertThat(result.timedOut()).isTrue();
        assertThat(result.exitCode()).isEqualTo(-1);
    }

    @Test
    void defaultTimeouts_coverShortAndLongCatalogTasks() throws IOException {
        assumeInterpreterExecutable("/bin/bash");
        assertThat(new ExternalScriptRunner()).isNotNull();
        writeScript(PYTHON_ENTRY, "exit 0\n");
        writeScript(NODE_ENTRY, "exit 0\n");
        ExternalScriptRunner longTaskRunner = new ExternalScriptRunner(
                syntheticCatalog(PYTHON_ID, "python", PYTHON_ENTRY, "long"),
                new ExternalRuntimeProbe(Map.of("JIUWENSWARM_PYTHON", "/bin/bash")));
        ExternalScriptRunner shortTaskRunner = new ExternalScriptRunner(
                syntheticCatalog(NODE_ID, "node", NODE_ENTRY, "short"),
                new ExternalRuntimeProbe(Map.of("JIUWENSWARM_NODE", "/bin/bash")));

        assertThat(longTaskRunner.run(PYTHON_ID, PYTHON_ENTRY, List.of(), workspace,
                null, Map.of()).exitCode()).isZero();
        assertThat(shortTaskRunner.run(NODE_ID, NODE_ENTRY, List.of(), workspace,
                null, Map.of()).exitCode()).isZero();
    }

    @Test
    void startManaged_exposesLifecycleAndClosesNodeProcess() throws Exception {
        assumeInterpreterExecutable("/bin/bash");
        writeScript(NODE_ENTRY, "printf 'ready\\n'\nsleep 10\n");
        ExternalScriptRunner runner = new ExternalScriptRunner(
                syntheticCatalog(NODE_ID, "node", NODE_ENTRY, "short"),
                new ExternalRuntimeProbe(Map.of("JIUWENSWARM_NODE", "/bin/bash")));

        ExternalScriptRunner.ManagedProcess process = runner.startManaged(
                NODE_ID, NODE_ENTRY, List.of(), workspace, Map.of());
        try {
            assertThat(new String(process.stdout().readNBytes(6))).isEqualTo("ready\n");
            assertThat(process.stderr()).isNotNull();
            assertThat(process.handle().isAlive()).isTrue();
        } finally {
            process.close();
        }
        assertThat(process.handle().isAlive()).isFalse();
        process.close();
    }

    @Test
    void run_rejectsUnknownMissingAndNullInputsBeforeStartingProcess() throws IOException {
        ExternalScriptRunner runner = runner(Map.of("JIUWENSWARM_PYTHON", "/bin/bash"));

        assertThatThrownBy(() -> runner.run("unknown", PYTHON_ENTRY, List.of(), workspace,
                Duration.ofSeconds(1), Map.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> runner.run(PYTHON_ID, PYTHON_ENTRY, List.of(), workspace,
                Duration.ofSeconds(1), Map.of())).isInstanceOf(IOException.class)
                .hasMessageContaining("missing or unsafe");
        writeScript(PYTHON_ENTRY, "exit 0\n");
        assertThatThrownBy(() -> runner.run(PYTHON_ID, PYTHON_ENTRY, null, workspace,
                Duration.ofSeconds(1), Map.of())).isInstanceOf(NullPointerException.class);
        Map<String, String> invalidEnvironment = new HashMap<>();
        invalidEnvironment.put("BAD", null);
        assertThatThrownBy(() -> runner.run(PYTHON_ID, PYTHON_ENTRY, List.of(), workspace,
                Duration.ofSeconds(1), invalidEnvironment)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void run_rejectsCataloguedEntryWhenItIsASymbolicLink() throws IOException {
        Path outside = Files.createTempFile(workspace.getParent(), "outside-script-", ".sh");
        Files.writeString(outside, "exit 0\n");
        Path link = workspace.resolve(PYTHON_ENTRY);
        Files.createDirectories(link.getParent());
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | FileSystemException e) {
            Assumptions.abort("Symbolic link creation is unavailable in this environment: " + e);
        }

        assertThatThrownBy(() -> runner(Map.of("JIUWENSWARM_PYTHON", "/bin/bash"))
                .run(PYTHON_ID, PYTHON_ENTRY, List.of(), workspace,
                        Duration.ofSeconds(1), Map.of()))
                .isInstanceOf(IOException.class).hasMessageContaining("missing or unsafe");
    }

    private ExternalScriptRunner runner(Map<String, String> environment) {
        return new ExternalScriptRunner(syntheticCatalog(PYTHON_ID, "python", PYTHON_ENTRY, "long"),
                new ExternalRuntimeProbe(environment));
    }

    /**
     * Build a catalog declaring one executable so runner mechanics stay covered now that the
     * packaged distribution no longer ships Python or Node scripts.
     */
    private static ExecutableCatalog syntheticCatalog(
            String id, String runtime, String entry, String timeout) {
        String yaml = "version: 1\n"
                + "executables:\n"
                + "  - id: " + id + "\n"
                + "    runtime: " + runtime + "\n"
                + "    dependency_group: test\n"
                + "    timeout: " + timeout + "\n"
                + "    java_priority: high\n"
                + "    entries: [" + entry + "]\n";
        ClassLoader loader = new ClassLoader(null) {
            @Override
            public InputStream getResourceAsStream(String name) {
                if (ExecutableCatalog.CATALOG_RESOURCE.equals(name)) {
                    return new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
                }
                return null;
            }
        };
        return new ExecutableCatalog(loader);
    }

    /** The scripted fixtures spawn a POSIX shell; skip where that interpreter override cannot run. */
    private static void assumeInterpreterExecutable(String interpreter) {
        Assumptions.assumeTrue(Files.isExecutable(Path.of(interpreter)),
                () -> "Interpreter override is not executable in this environment: " + interpreter);
    }

    private void writeScript(String relativePath, String body) throws IOException {
        Path path = workspace.resolve(relativePath);
        Files.createDirectories(path.getParent());
        Files.writeString(path, body);
    }
}
