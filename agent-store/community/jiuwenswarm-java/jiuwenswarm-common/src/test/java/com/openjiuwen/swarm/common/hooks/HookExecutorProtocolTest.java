/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.hooks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

class HookExecutorProtocolTest {
    @TempDir
    private Path workspace;

    private HookExecutor executor;

    @AfterEach
    void closeExecutor() {
        if (executor != null) {
            executor.close();
        }
    }

    @Test
    void commandArgsAvoidShellAndCaptureStructuredOutput() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"),
                "printf is a POSIX utility; command_args fixtures require a POSIX environment");
        executor = new HookExecutor((prompt, model, timeout) -> "", workspace);
        Map<String, Object> config = Map.of(
                "type", "command",
                "command_args", List.of("printf", "%s", "{\"decision\":\"approve\",\"value\":1}"));

        HookResult result = executor.runAll(List.of(config), Map.of()).get().get(0);

        assertThat(result.getDecision()).isEqualTo(HookResult.DECISION_APPROVE);
        assertThat(result.getStructuredOutput()).containsEntry("value", 1);
        assertThat(result.getExitCode()).isZero();
    }

    @Test
    void concurrentHooksRetainDeclarationOrder() throws Exception {
        CountDownLatch secondStarted = new CountDownLatch(1);
        executor = new HookExecutor((prompt, model, timeout) -> {
            if ("first".equals(prompt)) {
                if (!secondStarted.await(2, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("second hook did not start concurrently");
                }
            } else {
                secondStarted.countDown();
            }
            return "{\"decision\":\"allow\",\"additionalContext\":\"" + prompt + "\"}";
        }, workspace);

        List<HookResult> results = executor.runAll(List.of(
                Map.of("type", "prompt", "prompt", "first"),
                Map.of("type", "prompt", "prompt", "second")), Map.of()).get();

        assertThat(results).extracting(HookResult::getAdditionalContext).containsExactly("first", "second");
    }

    @Test
    void callbackProtocolPreservesAllFieldsAndRedactsSensitiveValues() {
        HookResult result = HookResult.fromDecision(HookResult.DECISION_APPROVE,
                Map.of("path", "safe.txt", "api_key", "sk-sensitive-value"), "model context");
        result.setStructuredOutput(Map.of("decision", "approve", "token", "secret-token"));
        result.setStdout("stdout");
        result.setStderr("stderr");
        result.setUserVisibleText("visible");
        result.setDiagnostic("diagnostic");
        result.setExitCode(0);
        result.setOutputTruncated(true);

        Map<String, Object> protocol = result.toProtocolMap();

        assertThat(protocol).containsKeys("outcome", "decision", "reason", "error", "show_to_model",
                "modified_input", "additional_context", "structured_output", "stdout", "stderr",
                "user_visible_text", "diagnostic", "exit_code", "timed_out", "cancelled", "output_truncated");
        assertThat(protocol.toString()).doesNotContain("sk-sensitive-value", "secret-token");
    }

    @Test
    void requiredMalformedOutputFailsClosedButAdvisoryIsExplicitError() throws Exception {
        executor = new HookExecutor((prompt, model, timeout) -> "", workspace);
        Map<String, Object> base = Map.of("type", "command", "command_args", List.of("printf", "not-json"));
        Map<String, Object> required = Map.of(
                "type", "command", "command_args", List.of("printf", "not-json"), "required", true);

        HookResult advisoryResult = executor.runAll(List.of(base), Map.of()).get().get(0);
        HookResult requiredResult = executor.runAll(List.of(required), Map.of()).get().get(0);

        assertThat(advisoryResult.getOutcome()).isEqualTo(HookResult.NON_BLOCKING_ERROR);
        assertThat(requiredResult.isBlocking()).isTrue();
        assertThat(requiredResult.getDiagnostic()).contains("malformed");
    }

    @Test
    void timeoutIsTypedAndRequiredTimeoutBlocks() throws Exception {
        executor = new HookExecutor((prompt, model, timeout) -> "", workspace);
        Map<String, Object> config = Map.of(
                "type", "command", "command_args", List.of("sh", "-c", "sleep 30"),
                "timeout", 1, "required", true);

        HookResult result = executor.runAll(List.of(config), Map.of()).get().get(0);

        assertThat(result.isBlocking()).isTrue();
        assertThat(result.isTimedOut()).isTrue();
        assertThat(result.getExitCode()).isNull();
    }

    @Test
    void cancellationTerminatesTrackedProcessTree() {
        executor = new HookExecutor((prompt, model, timeout) -> "", workspace);
        Map<String, Object> config = Map.of(
                "type", "command", "command_args", List.of("sh", "-c", "sleep 30"), "timeout", 30);
        CompletableFuture<List<HookResult>> future = executor.runAll(List.of(config), Map.of());
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(executor.activeProcessCount()).isOne());

        future.cancel(true);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(executor.activeProcessCount()).isZero());
        assertThat(future.isCancelled()).isTrue();
    }

    @Test
    void outputIsBoundedAndSensitiveFieldsAreRedacted() throws Exception {
        executor = new HookExecutor((prompt, model, timeout) -> "", workspace);
        Map<String, Object> config = Map.of(
                "type", "command",
                "command_args", List.of("sh", "-c", "printf 'api_key=sk-12345678901234567890'; yes x | head -c 2000"),
                "output_limit_bytes", 128);

        HookResult result = executor.runAll(List.of(config), Map.of()).get().get(0);

        assertThat(result.isOutputTruncated()).isTrue();
        assertThat(result.getStdout()).hasSizeLessThanOrEqualTo(128).doesNotContain("sk-12345678901234567890");
    }

    @Test
    void workingDirectoryCannotEscapeWorkspace() throws Exception {
        executor = new HookExecutor((prompt, model, timeout) -> "", workspace);
        Map<String, Object> config = Map.of(
                "type", "command", "command_args", List.of("pwd"), "cwd", "../outside", "required", true);

        HookResult result = executor.runAll(List.of(config), Map.of()).get().get(0);

        assertThat(result.isBlocking()).isTrue();
        assertThat(result.getError()).contains("outside the workspace");
    }

    @Test
    void workingDirectoryCannotCreateThroughSymbolicLink() throws Exception {
        Path outside = Files.createTempDirectory(workspace.getParent(), "hook-outside-");
        try {
            Files.createSymbolicLink(workspace.resolve("escape"), outside);
        } catch (UnsupportedOperationException | FileSystemException e) {
            Assumptions.abort("Symbolic link creation is unavailable in this environment: " + e);
        }
        executor = new HookExecutor((prompt, model, timeout) -> "", workspace);
        Map<String, Object> config = Map.of(
                "type", "command", "command_args", List.of("pwd"), "cwd", "escape/created", "required", true);

        HookResult result = executor.runAll(List.of(config), Map.of()).get().get(0);

        assertThat(result.isBlocking()).isTrue();
        assertThat(result.getError()).contains("symbolic link");
        assertThat(outside.resolve("created")).doesNotExist();
    }
}
