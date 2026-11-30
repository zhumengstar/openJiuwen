/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.swarm.common.SensitiveDataFilter;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

class ManagedCommandRuntimeTest {
    @TempDir
    Path project;

    @Test
    void confinesWorkingDirectoryCapsOutputAndRedactsSecrets() throws Exception {
        requireBubblewrap();
        try (ManagedCommandRuntime runtime = runtime()) {
            ManagedCommandRuntime.CommandResult result = runtime.execute("session-a",
                    "pwd; printf 'api_key=sk-12345678901234567890\\n'; yes x | head -c 5000",
                    Duration.ofSeconds(5), 1_024, List.of());

            assertThat(result.exitCode()).isZero();
            assertThat(result.stdout()).startsWith(SensitiveDataFilter.sanitize(project.toRealPath() + "\n"))
                    .contains("api_key=******").doesNotContain("sk-12345678901234567890");
            assertThat(result.outputTruncated()).isTrue();
        }
    }

    @Test
    void timesOutAndStopsOwnedBackgroundProcessTree() {
        requireBubblewrap();
        try (ManagedCommandRuntime runtime = runtime()) {
            ManagedCommandRuntime.CommandResult timeout = runtime.execute("session-a", "sleep 30",
                    Duration.ofMillis(100),
                    4_096, List.of());
            assertThat(timeout.timedOut()).isTrue();
            assertThat(timeout.state()).isEqualTo("timed_out");

            ManagedCommandRuntime.CommandResult started = runtime.start("session-a",
                    "sh -c 'sleep 30 & wait'", 4_096, List.of());
            assertThat(started.state()).isEqualTo("running");
            assertThat(started.toMap()).doesNotContainKey("pid");

            assertThatThrownBy(() -> runtime.status("session-b", started.handleId()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> runtime.stop("session-b", started.handleId()))
                    .isInstanceOf(IllegalArgumentException.class);

            ManagedCommandRuntime.CommandResult stopped = runtime.stop("session-a", started.handleId());
            assertThat(stopped.state()).isEqualTo("cancelled");
            Awaitility.await().atMost(Duration.ofSeconds(2))
                    .untilAsserted(() -> assertThat(runtime.status("session-a", started.handleId()).state())
                            .isEqualTo("cancelled"));
        }
    }

    @Test
    void blocksPrivilegeSystemInstallationAndWorkspaceEscape() throws Exception {
        requireBubblewrap();
        Path outside = Files.createTempDirectory(project.getParent(), "command-outside-");
        try (ManagedCommandRuntime runtime = runtime()) {
            assertThatThrownBy(() -> runtime.execute("session-a", "sudo true", Duration.ofSeconds(1),
                    4_096, List.of()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("privilege escalation");
            assertThatThrownBy(() -> runtime.execute("session-a", "/usr/bin/sudo true",
                    Duration.ofSeconds(1), 4_096, List.of()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("privilege escalation");
            assertThatThrownBy(() -> runtime.execute("session-a", "apt-get install jq",
                    Duration.ofSeconds(1), 4_096,
                    List.of())).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("system-level");
            assertThatThrownBy(() -> runtime.execute("session-a", "/usr/bin/npm install -g eslint",
                    Duration.ofSeconds(1), 4_096, List.of()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("global");

            Files.createSymbolicLink(project.resolve("escape"), outside);
            ManagedCommandRuntime.CommandResult result = runtime.execute("session-a",
                    "printf bad > escape/blocked.txt", Duration.ofSeconds(2), 4_096, List.of());
            assertThat(result.exitCode()).isNotZero();
            assertThat(outside.resolve("blocked.txt")).doesNotExist();
        }
    }

    @Test
    void permitsOnlyExplicitNarrowOutsideWriteMounts() throws Exception {
        requireBubblewrap();
        Path outside = Files.createTempDirectory(project.getParent(), "approved-output-");
        try (ManagedCommandRuntime runtime = runtime()) {
            ManagedCommandRuntime.CommandResult result = runtime.execute("session-a",
                    "printf approved > '" + outside.resolve("result.txt") + "'", Duration.ofSeconds(2),
                    4_096, List.of(outside.toString()));

            assertThat(result.exitCode()).isZero();
            assertThat(Files.readString(outside.resolve("result.txt"))).isEqualTo("approved");
            assertThatThrownBy(() -> runtime.execute("session-a", "true", Duration.ofSeconds(1), 4_096,
                    List.of("/")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("broad host roots");
        }
    }

    @Test
    void exposesOperatorConfiguredToolchainReadOnly() throws Exception {
        requireBubblewrap();
        Path javaHome = Files.createTempDirectory(project.getParent(), "command-java-home-");
        Files.writeString(javaHome.resolve("release"), "JAVA_VERSION=21\n");
        try (ManagedCommandRuntime runtime = new ManagedCommandRuntime(project,
                Map.of("PATH", "/usr/bin:/bin", "JAVA_HOME", javaHome.toString()))) {
            ManagedCommandRuntime.CommandResult result = runtime.execute("session-a",
                    "cat \"$JAVA_HOME/release\"; printf blocked > \"$JAVA_HOME/write-test\"",
                    Duration.ofSeconds(2), 4_096, List.of());

            assertThat(result.stdout()).contains("JAVA_VERSION=21");
            assertThat(result.exitCode()).isNotZero();
            assertThat(javaHome.resolve("write-test")).doesNotExist();
        }
    }

    @Test
    void classifiesIndependentApprovalRisks() {
        assertThat(CommandRiskClassifier.labels(Map.of("command", "npm install && ./build.sh",
                "writable_paths", List.of("/tmp/output"))))
                .containsExactly("dependency_install", "network_access", "script_execution",
                        "outside_workspace_write");
        assertThat(CommandRiskClassifier.labels(Map.of(
                "command", "/usr/bin/ssh example.invalid && npm run build")))
                .containsExactly("network_access", "script_execution");
    }

    private ManagedCommandRuntime runtime() {
        return new ManagedCommandRuntime(project, Map.of("PATH", "/usr/local/bin:/usr/bin:/bin"));
    }

    private static void requireBubblewrap() {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/bwrap")),
                "bubblewrap is required for confined command tests");
    }

    @Test
    void fallsBackToDirectShellWhenBubblewrapIsUnavailable() throws Exception {
        Assumptions.assumeTrue(!Files.isExecutable(Path.of("/usr/bin/bwrap")),
                "only meaningful when the confinement layer is absent");
        try (ManagedCommandRuntime runtime = runtime()) {
            ManagedCommandRuntime.CommandResult result = runtime.execute("session-direct",
                    "printf direct-ok", Duration.ofSeconds(5), 1_024, List.of());

            assertThat(result.exitCode()).isZero();
            assertThat(result.stdout()).contains("direct-ok");
        }
    }
}
