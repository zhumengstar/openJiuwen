/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.sysop.config.ContainerScope;
import com.openjiuwen.core.sysop.result.ExecuteCodeData;
import com.openjiuwen.core.sysop.result.ExecuteCodeResult;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Tests for {@link SandboxPythonCodeExecutor} execution flow and error mapping.
 *
 * @since 2026-10-30
 */
class SandboxPythonCodeExecutorTest {
    private static final SandboxSettings SETTINGS = SandboxSettings.builder()
            .server("http://sandbox:8321")
            .build();

    @Test
    void successMapsOutputsAndPassesWrappedCode() {
        StubClient stub = new StubClient(
                ignored -> CompletableFuture.completedFuture(result(0, "ok", 0, "{\"answer\": 42}\n", "printed")));

        PythonExecResult result = executor(stub).execute(request(5_000L, "tenant-a", List.of("PATH"), false));

        assertThat(result.outputs()).containsEntry("answer", 42L);
        assertThat(result.stdout()).isEqualTo("{\"answer\": 42}\n");
        assertThat(result.stderr()).isEqualTo("printed");
        assertThat(result.exitCode()).isZero();
        assertThat(stub.code).contains("def main(args):").contains("args = {'x': 41}");
        assertThat(stub.code).contains("print(json.dumps(result");
        assertThat(stub.timeoutSeconds).isEqualTo(5);
        assertThat(stub.environment).containsKey("PATH");
    }

    @Test
    void environmentUsesWhitelistOnlyAndIgnoresInheritEnv() {
        Map<String, String> host = Map.of(
                "PATH", "/bin",
                "AWS_SECRET_ACCESS_KEY", "secret",
                "TOKEN", "token");

        Map<String, String> environment = SandboxPythonCodeExecutor.sandboxEnvironment(
                request(1_000L, "t", List.of("PATH", "AWS_SECRET_ACCESS_KEY", "TOKEN"), true), host::get);

        assertThat(environment).containsEntry("PATH", "/bin");
        assertThat(environment).doesNotContainKeys("AWS_SECRET_ACCESS_KEY", "TOKEN");
    }

    @Test
    void nonZeroExitCodeMapsToPythonNonZero() {
        StubClient stub = new StubClient(
                ignored -> CompletableFuture.completedFuture(result(0, "ok", 2, "", "boom")));

        assertThatThrownBy(() -> executor(stub).execute(request(1_000L, "t", List.of("PATH"), false)))
                .isInstanceOfSatisfying(NodeExecutionException.class,
                        exception -> assertThat(exception.causeCode()).isEqualTo(NodeCauseCode.PYTHON_NON_ZERO))
                .hasMessageContaining("exitCode=2");
    }

    @Test
    void gatewayFailureMapsToPythonIo() {
        StubClient stub = new StubClient(
                ignored -> CompletableFuture.completedFuture(result(199005, "gateway failed", null, "", "")));

        assertThatThrownBy(() -> executor(stub).execute(request(1_000L, "t", List.of("PATH"), false)))
                .isInstanceOfSatisfying(NodeExecutionException.class,
                        exception -> assertThat(exception.causeCode()).isEqualTo(NodeCauseCode.PYTHON_IO))
                .hasMessageContaining("gateway failed");
    }

    @Test
    void timeoutMessageMapsToPythonTimeout() {
        StubClient stub = new StubClient(ignored -> CompletableFuture.completedFuture(
                result(199005, "execution timeout after 3 seconds", 124, "", "")));

        assertThatThrownBy(() -> executor(stub).execute(request(1_000L, "t", List.of("PATH"), false)))
                .isInstanceOfSatisfying(NodeExecutionException.class,
                        exception -> assertThat(exception.causeCode()).isEqualTo(NodeCauseCode.PYTHON_TIMEOUT));
    }

    @Test
    void exitCode124MapsToPythonTimeout() {
        StubClient stub = new StubClient(
                ignored -> CompletableFuture.completedFuture(result(0, "ok", 124, "", "")));

        assertThatThrownBy(() -> executor(stub).execute(request(1_000L, "t", List.of("PATH"), false)))
                .isInstanceOfSatisfying(NodeExecutionException.class,
                        exception -> assertThat(exception.causeCode()).isEqualTo(NodeCauseCode.PYTHON_TIMEOUT));
    }

    @Test
    void clientWaitTimeoutMapsToPythonTimeout() {
        StubClient stub = new StubClient(ignored -> new CompletableFuture<>());
        SandboxPythonCodeExecutor executor = new SandboxPythonCodeExecutor(
                SETTINGS, identity -> stub, 20L);

        assertThatThrownBy(() -> executor.execute(request(10L, "t", List.of("PATH"), false)))
                .isInstanceOfSatisfying(NodeExecutionException.class,
                        exception -> assertThat(exception.causeCode()).isEqualTo(NodeCauseCode.PYTHON_TIMEOUT));
    }

    @Test
    void cancellationRestoresInterruptFlag() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        StubClient stub = new StubClient(ignored -> {
            started.countDown();
            return new CompletableFuture<>();
        });
        SandboxPythonCodeExecutor executor = new SandboxPythonCodeExecutor(
                SETTINGS, identity -> stub, 20L);
        AtomicBoolean restored = new AtomicBoolean();
        CountDownLatch finished = new CountDownLatch(1);
        ExecutorService pool = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        try {
            Future<?> task = pool.submit(() -> {
                try {
                    executor.execute(request(10_000L, "t", List.of("PATH"), false));
                } catch (NodeExecutionException exception) {
                    restored.set(Thread.currentThread().isInterrupted());
                } finally {
                    finished.countDown();
                }
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            task.cancel(true);
            assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(restored).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void nonJsonStdoutMapsToPythonIo() {
        StubClient stub = new StubClient(
                ignored -> CompletableFuture.completedFuture(result(0, "ok", 0, "not-json", "")));

        assertThatThrownBy(() -> executor(stub).execute(request(1_000L, "t", List.of("PATH"), false)))
                .isInstanceOfSatisfying(NodeExecutionException.class,
                        exception -> assertThat(exception.causeCode()).isEqualTo(NodeCauseCode.PYTHON_IO));
    }

    @Test
    void tenantRoutingSeparatesClients() {
        Map<String, StubClient> clients = new ConcurrentHashMap<>();
        SandboxPythonCodeExecutor executor = new SandboxPythonCodeExecutor(
                SETTINGS,
                identity -> clients.computeIfAbsent(identity, key -> new StubClient(
                        ignored -> CompletableFuture.completedFuture(result(0, "ok", 0, "{}", "")))),
                20L);

        executor.execute(request(1_000L, "tenant-a", List.of("PATH"), false));
        executor.execute(request(1_000L, "tenant-b", List.of("PATH"), false));
        executor.execute(request(1_000L, " ", List.of("PATH"), false));

        assertThat(clients).containsKeys("tenant-a", "tenant-b", "");
    }

    @Test
    void systemScopeSharesClientAcrossTenants() {
        SandboxSettings systemSettings = SandboxSettings.builder()
                .server("http://sandbox:8321")
                .containerScope(ContainerScope.SYSTEM)
                .build();
        Map<String, StubClient> clients = new ConcurrentHashMap<>();
        SandboxPythonCodeExecutor executor = new SandboxPythonCodeExecutor(
                systemSettings,
                identity -> clients.computeIfAbsent(identity, key -> new StubClient(
                        ignored -> CompletableFuture.completedFuture(result(0, "ok", 0, "{}", "")))),
                20L);

        executor.execute(request(1_000L, "tenant-a", List.of("PATH"), false));
        executor.execute(request(1_000L, "tenant-b", List.of("PATH"), false));

        assertThat(clients).containsOnlyKeys("");
    }

    @Test
    void unconfiguredExecutorFailsClosed() {
        assertThatThrownBy(() -> new SandboxPythonCodeExecutor()
                .execute(request(1_000L, "t", List.of("PATH"), false)))
                .isInstanceOfSatisfying(NodeExecutionException.class,
                        exception -> assertThat(exception.causeCode()).isEqualTo(NodeCauseCode.NODE_CONFIG_INVALID))
                .hasMessageContaining("SECURITY_SANDBOX_SERVER");
    }

    @Test
    void timeoutSecondsRoundUp() {
        assertThat(SandboxPythonCodeExecutor.toTimeoutSeconds(1L)).isEqualTo(1);
        assertThat(SandboxPythonCodeExecutor.toTimeoutSeconds(1_001L)).isEqualTo(2);
        assertThat(SandboxPythonCodeExecutor.toTimeoutSeconds(300_000L)).isEqualTo(300);
    }

    private static SandboxPythonCodeExecutor executor(StubClient stub) {
        return new SandboxPythonCodeExecutor(SETTINGS, identity -> stub, 20L);
    }

    private static PythonExecRequest request(
            long timeoutMillis, String tenantId, List<String> whitelist, boolean inheritEnv) {
        return new PythonExecRequest(
                "node-1",
                "def main(args):\n    return {'answer': args['x'] + 1}",
                Map.of("x", 41),
                timeoutMillis,
                "python3",
                tenantId,
                "wf-1",
                null,
                inheritEnv,
                whitelist);
    }

    private static ExecuteCodeResult result(
            int code, String message, Integer exitCode, String stdout, String stderr) {
        ExecuteCodeData data = ExecuteCodeData.builder()
                .codeContent("wrapped")
                .language("python")
                .exitCode(exitCode)
                .stdout(stdout == null ? "" : stdout)
                .stderr(stderr == null ? "" : stderr)
                .build();
        return new ExecuteCodeResult(code, message, data);
    }

    private static final class StubClient implements SandboxCodeClient {
        private final Function<Map<String, String>, CompletableFuture<ExecuteCodeResult>> responder;
        private String code;
        private int timeoutSeconds;
        private Map<String, String> environment;

        private StubClient(Function<Map<String, String>, CompletableFuture<ExecuteCodeResult>> responder) {
            this.responder = responder;
        }

        @Override
        public CompletableFuture<ExecuteCodeResult> executeCode(
                String code, int timeoutSeconds, Map<String, String> environment) {
            this.code = code;
            this.timeoutSeconds = timeoutSeconds;
            this.environment = environment;
            return responder.apply(environment);
        }
    }
}
